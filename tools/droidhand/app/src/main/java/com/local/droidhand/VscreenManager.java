package com.local.droidhand;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.DisplayMetrics;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 虚拟屏注册表与 App 侧代理（V1.3 / Wave 1-3）。
 *
 * <p>核心进程由 droidhand.py 通过 priv 以 shell 身份启动；App 不能自己创建
 * PUBLIC 虚拟屏（缺少 CAPTURE_VIDEO_OUTPUT 签名权限）。CLI 启动核心后把
 * port/token/display_id 注册到这里，App 的 /vscreen/* 与 /screen/*?display=N
 * 再通过长连接池与零拷贝流式转发代理到核心。
 */
final class VscreenManager {

    static final String KEY_META = "vscreen_meta";
    static final String KEY_SLOTS = "vscreen_slots";
    static final String HEADER = "X-DroidHand-Vscreen";
    private static final int MAX_RESPONSE = 32 * 1024 * 1024;
    private static final int PROBE_TIMEOUT_MS = 2000;
    private static final long TOUCH_THROTTLE_MS = 2000L;
    private static final int MAX_POOL_SIZE = 4;
    private static final long POOL_IDLE_TTL_MS = 1800L;
    private static final int POOL_MAX_USES = 95;

    private static final Object LOCK = new Object();
    private static final Object POOL_LOCK = new Object();
    private static final Deque<PooledConnection> POOL = new ArrayDeque<>();
    private static final ExecutorService TOUCH_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "droidhand-vscreen-touch");
                t.setDaemon(true);
                return t;
            });
    private static final AtomicLong LAST_TOUCH_AT = new AtomicLong(-TOUCH_THROTTLE_MS);
    private static final AtomicBoolean TOUCH_PENDING = new AtomicBoolean(false);

    private static volatile int cachedBootCount = Integer.MIN_VALUE;
    private static volatile Meta cachedMeta;

    private VscreenManager() {
    }

    interface StreamConsumer {
        /**
         * 收到响应头时回调。返回非空 OutputStream 表示由 VscreenManager 零拷贝流式写入响应体；
         * 返回 null 表示按常规缓冲读取到 CoreResponse.body（如 JSON 错误响应）。
         */
        OutputStream onHeaders(int code, String contentType, long contentLength,
                               Map<String, String> headers) throws IOException;
    }

    private static final class Meta {
        final String rawJson;
        final int port;
        final String token;
        final int displayId;
        final int width;
        final int height;
        final int density;
        final int pid;
        final String coreId;
        final int bootCount;
        final Set<Integer> slotDisplays;

        Meta(String rawJson, int port, String token, int displayId, int width, int height,
             int density, int pid, String coreId, int bootCount, Set<Integer> slotDisplays) {
            this.rawJson = rawJson;
            this.port = port;
            this.token = token;
            this.displayId = displayId;
            this.width = width;
            this.height = height;
            this.density = density;
            this.pid = pid;
            this.coreId = coreId;
            this.bootCount = bootCount;
            this.slotDisplays = Collections.unmodifiableSet(new LinkedHashSet<>(slotDisplays));
        }
    }

    private static final class PooledConnection {
        final int port;
        final Socket socket;
        final BufferedInputStream in;
        final OutputStream out;
        int uses;
        long lastUsedAt;

        PooledConnection(int port, Socket socket) throws IOException {
            this.port = port;
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), 8192);
            this.out = socket.getOutputStream();
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    static final class CoreResponse {
        final int code;
        final String contentType;
        final byte[] body;
        final Map<String, String> headers;

        CoreResponse(int code, String contentType, byte[] body) {
            this(code, contentType, body, Collections.<String, String>emptyMap());
        }

        CoreResponse(int code, String contentType, byte[] body, Map<String, String> headers) {
            this.code = code;
            this.contentType = contentType == null ? "" : contentType;
            this.body = body == null ? new byte[0] : body;
            this.headers = headers == null
                    ? Collections.<String, String>emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        }

        String header(String name) {
            if (name == null) {
                return null;
            }
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    static int currentBootCount(Context context) {
        int cached = cachedBootCount;
        if (cached != Integer.MIN_VALUE) {
            return cached;
        }
        if (context == null) {
            return 0;
        }
        try {
            int val = Settings.Global.getInt(
                    context.getContentResolver(), Settings.Global.BOOT_COUNT, 0);
            cachedBootCount = val;
            return val;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Meta loadMeta(Context context) {
        if (context == null) {
            return null;
        }
        int currentBoot = currentBootCount(context);
        Meta mem = cachedMeta;
        if (mem != null && mem.bootCount == currentBoot) {
            return mem;
        }
        synchronized (LOCK) {
            mem = cachedMeta;
            if (mem != null && mem.bootCount == currentBoot) {
                return mem;
            }
            try {
                SharedPreferences prefs =
                        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_META, "");
                if (raw == null || raw.isEmpty()) {
                    cachedMeta = null;
                    return null;
                }
                JSONObject json = new JSONObject(raw);
                if (!json.has("boot_count") || json.optInt("boot_count", -1) != currentBoot) {
                    prefs.edit().remove(KEY_META).remove(KEY_SLOTS).commit();
                    cachedMeta = null;
                    return null;
                }
                Set<Integer> slots = parseSlotsSet(
                        prefs.getString(KEY_SLOTS, ""), json.optInt("display_id", 0));
                Meta loaded = buildMeta(json, slots);
                cachedMeta = loaded;
                return loaded;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    private static Meta buildMeta(JSONObject json, Set<Integer> slots) {
        Set<Integer> all = new LinkedHashSet<>();
        int primary = json.optInt("display_id", 0);
        if (primary > 0) {
            all.add(primary);
        }
        if (slots != null) {
            for (Integer id : slots) {
                if (id != null && id > 0) {
                    all.add(id);
                }
            }
        }
        return new Meta(
                json.toString(),
                json.optInt("port", 0),
                json.optString("token", ""),
                primary,
                json.optInt("width", 0),
                json.optInt("height", 0),
                json.optInt("density", 0),
                json.optInt("pid", 0),
                json.optString("core_id", ""),
                json.optInt("boot_count", 0),
                all);
    }

    private static Set<Integer> parseSlotsSet(String raw, int fallbackDisplay) {
        Set<Integer> ids = new LinkedHashSet<>();
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    int id = arr.optInt(i, 0);
                    if (id > 0) {
                        ids.add(id);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (fallbackDisplay > 0) {
            ids.add(fallbackDisplay);
        }
        return ids;
    }

    private static void saveSlotsSet(Context context, Set<Integer> slotIds, int newPrimaryDisplay) {
        if (context == null) {
            return;
        }
        synchronized (LOCK) {
            try {
                SharedPreferences prefs =
                        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
                JSONArray arr = new JSONArray();
                for (Integer id : slotIds) {
                    if (id != null && id > 0) {
                        arr.put(id);
                    }
                }
                SharedPreferences.Editor editor = prefs.edit();
                editor.putString(KEY_SLOTS, arr.toString());
                String raw = prefs.getString(KEY_META, "");
                if (raw != null && !raw.isEmpty()) {
                    JSONObject metaJson = new JSONObject(raw);
                    if (newPrimaryDisplay > 0
                            && metaJson.optInt("display_id", 0) != newPrimaryDisplay) {
                        metaJson.put("display_id", newPrimaryDisplay);
                        editor.putString(KEY_META, metaJson.toString());
                    }
                    editor.commit();
                    cachedMeta = buildMeta(metaJson, slotIds);
                } else {
                    editor.commit();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    static JSONObject meta(Context context) {
        Meta m = loadMeta(context);
        if (m == null) {
            return null;
        }
        try {
            return new JSONObject(m.rawJson);
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean isRegisteredDisplay(Context context, int displayId) {
        if (displayId <= 0) {
            return false;
        }
        Meta m = loadMeta(context);
        return m != null && (m.displayId == displayId || m.slotDisplays.contains(displayId));
    }

    static Set<Integer> registeredDisplays(Context context) {
        Meta m = loadMeta(context);
        return m == null ? Collections.<Integer>emptySet() : m.slotDisplays;
    }

    static JSONObject register(Context context, JSONObject input) throws Exception {
        return register(context, input, HttpBridgeService.getPort());
    }

    static JSONObject register(Context context, JSONObject input, int bridgePort)
            throws Exception {
        if (input == null) {
            return Json.error("invalid_json");
        }
        int port = input.optInt("port", 0);
        String token = input.optString("token", "");
        int displayId = input.optInt("display_id", 0);
        int width = input.optInt("width", 0);
        int height = input.optInt("height", 0);
        int density = input.optInt("density", 0);
        int pid = input.optInt("pid", 0);
        String coreId = input.optString("core_id", "").trim();

        if (port < 1 || port > 65535) {
            return Json.error("invalid_port");
        }
        if (bridgePort > 0 && port == bridgePort) {
            JSONObject error = Json.error("self_port_forbidden");
            error.put("port", port);
            error.put("hint", "禁止将本地桥自身端口注册为虚拟屏核心");
            return error;
        }
        if (token.length() < 16 || token.length() > 128) {
            return Json.error("invalid_token");
        }
        if (displayId <= 0 || width < 320 || height < 320
                || width > 2560 || height > 2560
                || (long) width * height > 4_000_000L
                || density < 120 || density > 640) {
            return Json.error("invalid_display");
        }
        if (coreId.isEmpty()) {
            JSONObject error = Json.error("vscreen_core_mismatch");
            error.put("hint", "注册参数缺少 core_id");
            return error;
        }

        // 先握手探活 /status 并核对身份，校验通过后才持久化 vscreen_meta。
        CoreResponse probe = requestDirect(port, token, "GET", "/status", null, null,
                null, PROBE_TIMEOUT_MS);
        if (probe == null || probe.body.length == 0) {
            JSONObject error = Json.error("core_unreachable");
            error.put("port", port);
            error.put("hint", "无法在 127.0.0.1:" + port + " 探活虚拟屏核心");
            return error;
        }
        JSONObject core = parseBody(probe);
        if (probe.code == 401
                || (core != null && "unauthorized".equals(core.optString("error")))) {
            return Json.error("vscreen_token_mismatch");
        }
        if (probe.code != 200 || core == null || !core.optBoolean("ok", false)) {
            JSONObject error = Json.error("core_unreachable");
            error.put("http", probe.code);
            return error;
        }
        if (!"droidhand-vscreen".equals(core.optString("service", ""))) {
            JSONObject error = Json.error("core_unreachable");
            error.put("hint", "目标端口响应非 droidhand-vscreen 服务");
            return error;
        }
        int probedDisplay = core.optInt("display_id", 0);
        if (probedDisplay != displayId) {
            JSONObject error = Json.error("display_mismatch");
            error.put("display_id", displayId);
            error.put("core_display_id", probedDisplay);
            return error;
        }
        String probedCoreId = core.optString("core_id", "").trim();
        if (probedCoreId.isEmpty() || !coreId.equals(probedCoreId)) {
            JSONObject error = Json.error("vscreen_core_mismatch");
            error.put("display_id", displayId);
            return error;
        }

        int bootCount = currentBootCount(context);
        JSONObject meta = new JSONObject();
        meta.put("port", port);
        meta.put("token", token);
        meta.put("display_id", displayId);
        meta.put("width", width);
        meta.put("height", height);
        meta.put("density", density);
        meta.put("pid", pid);
        meta.put("core_id", coreId);
        meta.put("boot_count", bootCount);
        meta.put("started_at", input.optLong("started_at", System.currentTimeMillis()));
        meta.put("registered_at", System.currentTimeMillis());

        Set<Integer> slotIds = new LinkedHashSet<>();
        slotIds.add(displayId);
        JSONArray coreSlots = core.optJSONArray("slots");
        if (coreSlots != null) {
            for (int i = 0; i < coreSlots.length(); i++) {
                JSONObject s = coreSlots.optJSONObject(i);
                int sid = s != null ? s.optInt("display_id", 0) : 0;
                if (sid > 0) {
                    slotIds.add(sid);
                }
            }
        }
        JSONArray slotsArr = new JSONArray();
        for (Integer sid : slotIds) {
            slotsArr.put(sid);
        }

        closeAllPooledConnections();
        synchronized (LOCK) {
            SharedPreferences prefs =
                    context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
            prefs.edit()
                    .putString(KEY_META, meta.toString())
                    .putString(KEY_SLOTS, slotsArr.toString())
                    .commit();
            cachedMeta = buildMeta(meta, slotIds);
        }

        // 注册完成后异步把最新黑白名单策略同步给 VsCore（shell 进程），不阻塞注册响应。
        syncPolicyAsync(context);
        HttpBridgeService.refreshNotification(context);

        JSONObject result = Json.ok();
        result.put("registered", true);
        result.put("display_id", displayId);
        result.put("width", width);
        result.put("height", height);
        result.put("density", density);
        result.put("port", port);
        result.put("pid", pid);
        result.put("slots", slotsArr);
        return result;
    }

    static void clear(Context context) {
        closeAllPooledConnections();
        cachedMeta = null;
        if (context == null) {
            return;
        }
        synchronized (LOCK) {
            try {
                SharedPreferences prefs =
                        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
                prefs.edit().remove(KEY_META).remove(KEY_SLOTS).commit();
            } catch (Throwable ignored) {
            }
        }
        HttpBridgeService.refreshNotification(context);
    }

    /** 核心实况；未注册或核心离线时返回带 registered/active 的说明。 */
    static JSONObject status(Context context, int requestedDisplay) throws Exception {
        return status(context, requestedDisplay, false);
    }

    static JSONObject status(Context context, int requestedDisplay, boolean brief)
            throws Exception {
        Meta meta = loadMeta(context);
        JSONObject result = Json.ok();
        result.put("service", "droidhand");
        if (meta == null) {
            result.put("registered", false);
            result.put("active", false);
            result.put("hint", "运行 ./droidhand.py vscreen create（通过 priv 启动 shell 核心）");
        } else {
            int registeredDisplay = meta.displayId;
            result.put("registered", true);
            result.put("display_id", registeredDisplay);
            result.put("width", meta.width);
            result.put("height", meta.height);
            result.put("density", meta.density);
            result.put("port", meta.port);
            result.put("pid", meta.pid);
            if (requestedDisplay > 0 && !isRegisteredDisplay(context, requestedDisplay)) {
                result.put("active", false);
                result.put("error", "display_mismatch");
                result.put("requested_display", requestedDisplay);
                result.put("hint", "请求 display=" + requestedDisplay
                        + " 与注册 display_id=" + registeredDisplay + " 不一致");
                return result;
            }
            String statusPath = requestedDisplay > 0
                    ? "/status?display_id=" + requestedDisplay
                    : "/status";
            CoreResponse response = request(context, "GET", statusPath, null, 2500);
            if (response == null || response.body.length == 0) {
                result.put("active", false);
                result.put("error", "core_unreachable");
                result.put(
                        "hint",
                        "核心进程不在线；运行 ./droidhand.py vscreen create 重新创建，"
                                + "或 ./droidhand.py vscreen destroy 清理残留");
            } else {
                JSONObject core;
                try {
                    core = new JSONObject(new String(response.body, StandardCharsets.UTF_8));
                } catch (Throwable t) {
                    core = new JSONObject();
                }
                result.put("core", core);
                if (response.code == 401
                        || "unauthorized".equals(core.optString("error"))) {
                    result.put("active", false);
                    result.put("error", "vscreen_token_mismatch");
                    result.put("hint", "虚拟屏核心 Token 不匹配；"
                            + "运行 ./droidhand.py vscreen destroy 后 create --force 重建");
                } else {
                    String expectedCoreId = meta.coreId;
                    String actualCoreId = core.optString("core_id", "");
                    int actualDisplay = core.optInt("display_id", 0);
                    int expectedDisplay = requestedDisplay > 0
                            ? requestedDisplay : registeredDisplay;
                    boolean displayOk = expectedDisplay <= 0 || actualDisplay <= 0
                            || expectedDisplay == actualDisplay
                            || meta.slotDisplays.contains(actualDisplay);
                    if (!expectedCoreId.isEmpty() && !expectedCoreId.equals(actualCoreId)) {
                        result.put("active", false);
                        result.put("error", "vscreen_core_mismatch");
                        result.put("hint", "虚拟屏核心 core_id 不匹配；"
                                + "运行 ./droidhand.py vscreen destroy 后重建");
                    } else if (!displayOk) {
                        result.put("active", false);
                        result.put("error", "display_mismatch");
                        result.put("hint", "虚拟屏核心 display_id 不匹配；"
                                + "运行 ./droidhand.py vscreen destroy 后重建");
                    } else {
                        result.put("active", core.optBoolean("active", false));
                        if (core.has("display_id")) {
                            result.put("display_id", core.optInt("display_id", 0));
                        }
                        if (core.has("width")) {
                            result.put("width", core.optInt("width", 0));
                        }
                        if (core.has("height")) {
                            result.put("height", core.optInt("height", 0));
                        }
                        if (core.has("density")) {
                            result.put("density", core.optInt("density", 0));
                        }
                        result.put("frame_seq", core.optLong("frame_seq", 0));
                        result.put("has_frame", core.optBoolean("has_frame", false));
                        result.put("idle_exit_s", core.optLong("idle_exit_s", -1));
                        result.put("idle_remaining_s", core.optLong("idle_remaining_s", -1));
                        result.put("trusted_display", core.optBoolean("trusted_display", false));
                        result.put("own_focus", core.optBoolean("own_focus", false));
                        result.put("degraded_fallback", core.optBoolean("degraded_fallback", false));
                        result.put("degraded_reason", core.optString("degraded_reason", ""));
                        if (core.has("slots")) {
                            JSONArray coreSlots = core.optJSONArray("slots");
                            result.put("slots", coreSlots);
                            if (coreSlots != null && coreSlots.length() > 0) {
                                Set<Integer> synced = new LinkedHashSet<>();
                                for (int i = 0; i < coreSlots.length(); i++) {
                                    JSONObject s = coreSlots.optJSONObject(i);
                                    int sid = s != null ? s.optInt("display_id", 0) : 0;
                                    if (sid > 0) {
                                        synced.add(sid);
                                    }
                                }
                                if (!synced.isEmpty() && !synced.equals(meta.slotDisplays)) {
                                    int primary = synced.contains(meta.displayId)
                                            ? meta.displayId : synced.iterator().next();
                                    saveSlotsSet(context, synced, primary);
                                }
                            }
                        }
                    }
                }
            }
        }

        int displayId = requestedDisplay > 0
                ? requestedDisplay : result.optInt("display_id", 0);
        if (displayId > 0) {
            JSONObject metrics = displayMetrics(context, displayId);
            if (metrics != null) {
                result.put("display", metrics);
                if (!result.has("width") || result.optInt("width", 0) <= 0) {
                    result.put("width", metrics.optInt("width", 0));
                    result.put("height", metrics.optInt("height", 0));
                    result.put("density", metrics.optInt("density", 0));
                }
            }
        }

        if (!brief && result.optBoolean("active", false)) {
            int activeDisplay = result.optInt("display_id", 0);
            JSONObject window = windowSummary(activeDisplay);
            if (window != null) {
                result.put("package", window.optString("package", ""));
                result.put("window_count", window.optInt("windowCount", 0));
            }
        }
        return result;
    }

    private static JSONObject displayMetrics(Context context, int displayId) {
        try {
            android.hardware.display.DisplayManager manager =
                    (android.hardware.display.DisplayManager)
                            context.getSystemService(Context.DISPLAY_SERVICE);
            Display display = manager == null ? null : manager.getDisplay(displayId);
            if (display == null) {
                return null;
            }
            DisplayMetrics metrics = new DisplayMetrics();
            display.getRealMetrics(metrics);
            JSONObject result = new JSONObject();
            result.put("id", displayId);
            result.put("width", metrics.widthPixels);
            result.put("height", metrics.heightPixels);
            result.put("density", metrics.densityDpi);
            result.put("valid", display.isValid());
            return result;
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject windowSummary(int displayId) {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null || displayId <= 0) {
            return null;
        }
        try {
            JSONObject current = service.currentWindow(displayId);
            return current.optBoolean("ok") ? current : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 核心是否在线（只读 /ping 并校验服务身份与 display_id）。 */
    static boolean isCoreAlive(Context context) {
        Meta meta = loadMeta(context);
        if (meta == null) {
            return false;
        }
        CoreResponse response = request(context, "GET", "/ping", null, 1200);
        if (response == null || response.code != 200) {
            return false;
        }
        JSONObject body = parseBody(response);
        if (body == null || !body.optBoolean("ok", false)) {
            return false;
        }
        if (!"droidhand-vscreen".equals(body.optString("service", ""))) {
            return false;
        }
        int expectedDisplay = meta.displayId;
        int pingDisplay = body.optInt("display_id", 0);
        return expectedDisplay <= 0 || pingDisplay <= 0
                || expectedDisplay == pingDisplay || meta.slotDisplays.contains(pingDisplay);
    }

    /** PID 是否仍存在；无权限（EPERM）也说明进程在，按存活处理。 */
    private static boolean isPidAlive(int pid) {
        if (pid <= 0) {
            return false;
        }
        try {
            Os.kill(pid, 0);
            return true;
        } catch (ErrnoException e) {
            return e.errno == OsConstants.EPERM;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 副屏读屏/操作时异步节流续命（2s 最多 1 次），不阻塞正常调用。 */
    static void touch(Context context) {
        if (context == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - LAST_TOUCH_AT.get() < TOUCH_THROTTLE_MS) {
            return;
        }
        if (!TOUCH_PENDING.compareAndSet(false, true)) {
            return;
        }
        final Context app = context.getApplicationContext();
        try {
            TOUCH_EXECUTOR.execute(() -> {
                try {
                    long ts = SystemClock.elapsedRealtime();
                    if (ts - LAST_TOUCH_AT.get() >= TOUCH_THROTTLE_MS) {
                        LAST_TOUCH_AT.set(ts);
                        request(app, "POST", "/touch", new JSONObject(), 1000);
                    }
                } catch (Throwable ignored) {
                } finally {
                    TOUCH_PENDING.set(false);
                }
            });
        } catch (Throwable ignored) {
            TOUCH_PENDING.set(false);
        }
    }

    static JSONObject input(Context context, JSONObject body) throws Exception {
        Meta meta = loadMeta(context);
        CoreResponse response = request(context, "POST", "/input", body, 10000);
        return parseWithIdentityCheck(meta, response, "core_unreachable");
    }

    static JSONObject input(Context context, int displayId, JSONObject body) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject payload = body == null ? new JSONObject() : new JSONObject(body.toString());
        if (!payload.has("display_id")) {
            payload.put("display_id", displayId);
        }
        if (displayId == 0 && !payload.has("allow_display_zero")) {
            payload.put("allow_display_zero", true);
        }
        CoreResponse response = request(context, "POST", "/input", payload, 10000);
        if (displayId == 0) {
            // display 0 按键注入直接返回 core_id 校验后的结果（跳过虚拟屏 display_id 匹配检查）
            return parseWithCoreIdCheck(meta, response, "core_unreachable");
        }
        return parseWithIdentityCheck(meta, response, "core_unreachable");
    }

    static JSONObject launch(Context context, String component) throws Exception {
        return launch(context, 0, component, false, false, false);
    }

    static JSONObject launch(Context context, int displayId, String component) throws Exception {
        return launch(context, displayId, component, false, false, false);
    }

    static JSONObject launch(Context context, int displayId, String component,
                             boolean multipleTask, boolean forceRelaunch,
                             boolean allowMainConflict) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject body = new JSONObject();
        body.put("component", component);
        if (displayId > 0) {
            body.put("display_id", displayId);
        }
        if (multipleTask) {
            body.put("multiple_task", true);
        }
        if (forceRelaunch) {
            body.put("force_relaunch", true);
        }
        if (allowMainConflict) {
            body.put("allow_main_conflict", true);
        }
        CoreResponse response = request(context, "POST", "/launch", body, 12000);
        return parseWithIdentityCheck(meta, response, "core_unreachable");
    }

    /** 将本机 SharedPreferences 中的应用白名单/黑名单策略同步至 VsCore。 */
    static JSONObject syncPolicy(Context context) {
        if (context == null) {
            return Json.error("missing_context");
        }
        Meta meta = loadMeta(context);
        if (meta == null) {
            return Json.error("vscreen_not_registered");
        }
        try {
            JSONObject policy = ProtectedPackages.exportPolicyJson(context);
            CoreResponse response = request(context, "POST", "/policy/sync", policy, 3000);
            return parseWithCoreIdCheck(meta, response, "core_unreachable");
        } catch (Throwable t) {
            JSONObject err = Json.error("policy_sync_failed");
            Json.put(err, "detail", t.getClass().getSimpleName() + ": " + t.getMessage());
            return err;
        }
    }

    static void syncPolicyAsync(Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        try {
            TOUCH_EXECUTOR.execute(() -> {
                try {
                    syncPolicy(app);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    static JSONObject waitSettle(Context context, int displayId, int quietMs,
                                  int timeoutMs, long afterSeq) throws Exception {
        Meta meta = loadMeta(context);
        StringBuilder path = new StringBuilder("/wait_settle?quiet_ms=").append(quietMs)
                .append("&timeout_ms=").append(timeoutMs)
                .append("&after_seq=").append(afterSeq);
        if (displayId > 0) {
            path.append("&display_id=").append(displayId);
        }
        CoreResponse response = request(context, "GET", path.toString(), null,
                Math.max(2500, timeoutMs + 1000));
        return parseWithIdentityCheck(meta, response, "core_unreachable");
    }

    /** 轻量查询虚拟屏当前 frame_seq（复用长连接池），失败或离线时返回 0。 */
    static long currentFrameSeq(Context context, int displayId) {
        if (context == null || displayId <= 0) {
            return 0L;
        }
        try {
            CoreResponse response = request(
                    context, "GET", "/status?display_id=" + displayId, null, 1200);
            if (response == null || response.code != 200 || response.body.length == 0) {
                return 0L;
            }
            JSONObject body = parseBody(response);
            if (body == null || !body.optBoolean("ok", false)) {
                return 0L;
            }
            return Math.max(0L, body.optLong("frame_seq", 0L));
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    static JSONObject clipboardGet(Context context) throws Exception {
        Meta meta = loadMeta(context);
        CoreResponse response = request(context, "GET", "/clipboard", null, 4000);
        return parseWithCoreIdCheck(meta, response, "core_unreachable");
    }

    static JSONObject clipboardSet(Context context, String text, boolean sensitive)
            throws Exception {
        Meta meta = loadMeta(context);
        JSONObject body = new JSONObject();
        body.put("text", text == null ? "" : text);
        body.put("sensitive", sensitive);
        CoreResponse response = request(context, "POST", "/clipboard", body, 4000);
        return parseWithCoreIdCheck(meta, response, "core_unreachable");
    }

    static JSONObject shortcuts(Context context, String pkg) throws Exception {
        Meta meta = loadMeta(context);
        String encoded = URLEncoder.encode(pkg == null ? "" : pkg, "UTF-8");
        CoreResponse response = request(
                context, "GET", "/shortcuts?package=" + encoded, null, 6000);
        return parseWithCoreIdCheck(meta, response, "core_unreachable");
    }

    static JSONObject startActivity(Context context, JSONObject spec) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject payload = spec == null ? new JSONObject() : spec;
        CoreResponse response = request(context, "POST", "/start_activity", payload, 12000);
        return parseWithCoreIdCheck(meta, response, "core_unreachable");
    }

    static JSONObject imeSwitch(Context context, long leaseMs) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject body = new JSONObject();
        body.put("lease_ms", leaseMs);
        CoreResponse response = request(context, "POST", "/ime/switch", body, 5000);
        return parseWithCoreIdCheck(meta, response, "core_unreachable");
    }

    static JSONObject imeRestore(Context context) throws Exception {
        Meta meta = loadMeta(context);
        CoreResponse response = request(context, "POST", "/ime/restore", new JSONObject(), 5000);
        return parseWithCoreIdCheck(meta, response, "core_unreachable");
    }

    static JSONObject imeStatus(Context context) throws Exception {
        Meta meta = loadMeta(context);
        CoreResponse response = request(context, "GET", "/ime/status", null, 4000);
        return parseWithCoreIdCheck(meta, response, "core_unreachable");
    }

    static JSONObject slots(Context context) throws Exception {
        Meta meta = loadMeta(context);
        CoreResponse response = request(context, "GET", "/slots", null, 4000);
        JSONObject parsed = parseWithCoreIdCheck(meta, response, "core_unreachable");
        if (parsed != null && parsed.optBoolean("ok", false)) {
            JSONArray arr = parsed.optJSONArray("slots");
            if (arr != null) {
                Set<Integer> synced = new LinkedHashSet<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject s = arr.optJSONObject(i);
                    int sid = s != null ? s.optInt("display_id", 0) : 0;
                    if (sid > 0) {
                        synced.add(sid);
                    }
                }
                int primary = parsed.optInt("primary_display_id",
                        synced.isEmpty() ? 0 : synced.iterator().next());
                saveSlotsSet(context, synced, primary);
            }
        }
        return parsed;
    }

    static JSONObject createSlot(Context context, JSONObject params) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject body = params == null ? new JSONObject() : params;
        CoreResponse response = request(context, "POST", "/slot/create", body, 8000);
        JSONObject parsed = parseWithCoreIdCheck(meta, response, "core_unreachable");
        if (parsed != null && parsed.optBoolean("ok", false)) {
            int newId = parsed.optInt("display_id", 0);
            if (newId > 0 && meta != null) {
                Set<Integer> updated = new LinkedHashSet<>(meta.slotDisplays);
                updated.add(newId);
                saveSlotsSet(context, updated, meta.displayId);
            }
        }
        return parsed;
    }

    static JSONObject destroySlot(Context context, int displayId) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject body = new JSONObject();
        if (displayId > 0) {
            body.put("display_id", displayId);
        }
        CoreResponse response = request(context, "POST", "/slot/destroy", body, 5000);
        JSONObject parsed = parseWithCoreIdCheck(meta, response, "core_unreachable");
        if (parsed != null && parsed.optBoolean("ok", false)) {
            int remaining = parsed.optInt("remaining_slots", -1);
            if (remaining == 0) {
                clear(context);
            } else if (meta != null) {
                int removedId = parsed.optInt("display_id", displayId);
                Set<Integer> updated = new LinkedHashSet<>(meta.slotDisplays);
                updated.remove(removedId);
                int newPrimary = parsed.optInt("primary_display_id",
                        updated.isEmpty() ? 0 : updated.iterator().next());
                saveSlotsSet(context, updated, newPrimary);
            }
        }
        return parsed;
    }

    static JSONObject setSlotIdle(Context context, int displayId, boolean idle) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject body = new JSONObject();
        if (displayId > 0) {
            body.put("display_id", displayId);
        }
        body.put("idle", idle);
        CoreResponse response = request(context, "POST", "/slot/idle", body, 4000);
        return parseWithIdentityCheck(meta, response, "core_unreachable");
    }

    static JSONObject destroy(Context context) throws Exception {
        Meta meta = loadMeta(context);
        JSONObject result = Json.ok();
        result.put("destroyed", false);
        if (meta == null) {
            result.put("registered", false);
            result.put("hint", "没有已注册的虚拟屏");
            return result;
        }
        result.put("display_id", meta.displayId);
        CoreResponse response = request(context, "POST", "/destroy", new JSONObject(), 3000);
        boolean shouldClear = false;
        if (response != null && response.code == 200) {
            JSONObject core = parseBody(response);
            String expectedCoreId = meta.coreId;
            String actualCoreId = core == null ? "" : core.optString("core_id", "");
            if (!expectedCoreId.isEmpty() && !actualCoreId.isEmpty()
                    && !expectedCoreId.equals(actualCoreId)) {
                result.put("ok", false);
                result.put("error", "vscreen_core_mismatch");
                result.put("hint", "核心 core_id 不匹配，已停止清理，请用 CLI 检查");
                return result;
            }
            result.put("destroyed", true);
            result.put("core", core != null ? core : new JSONObject());
            shouldClear = true;
        } else {
            result.put("core_unreachable", true);
            boolean alive = isCoreAlive(context);
            boolean pidAlive = isPidAlive(meta.pid);
            result.put("core_alive", alive);
            result.put("pid_alive", pidAlive);
            if (alive || pidAlive) {
                result.put("kept_registered", true);
                result.put("hint", "核心可能仍存活，已保留注册线索；请用 ./droidhand.py vscreen destroy 校验 pid 后清理");
            } else {
                result.put("hint", "核心未响应且进程已退出；已清除注册");
                shouldClear = true;
            }
        }
        if (shouldClear) {
            clear(context);
        }
        result.put("registered", !shouldClear);
        return result;
    }

    static CoreResponse request(Context context, String method, String path, JSONObject body,
                                int timeoutMs) {
        Meta meta = loadMeta(context);
        if (meta == null || meta.port <= 0 || meta.token.isEmpty()) {
            return null;
        }
        return requestDirect(meta.port, meta.token, method, path, null, body, null, timeoutMs);
    }

    static CoreResponse request(Context context, int displayId, String method, String path,
                                JSONObject body, int timeoutMs) {
        Meta meta = loadMeta(context);
        if (meta == null || meta.port <= 0 || meta.token.isEmpty()) {
            return null;
        }
        String effectivePath = appendDisplayParamIfNeeded(method, path, displayId);
        JSONObject effectiveBody = attachDisplayToBody(method, body, displayId);
        return requestDirect(meta.port, meta.token, method, effectivePath, null,
                effectiveBody, null, timeoutMs);
    }

    static CoreResponse streamRequest(Context context, String method, String path,
                                      Map<String, String> extraHeaders,
                                      StreamConsumer consumer, int timeoutMs) throws IOException {
        return streamRequest(context, 0, method, path, extraHeaders, consumer, timeoutMs);
    }

    static CoreResponse streamRequest(Context context, int displayId, String method, String path,
                                      Map<String, String> extraHeaders,
                                      StreamConsumer consumer, int timeoutMs) throws IOException {
        Meta meta = loadMeta(context);
        if (meta == null || meta.port <= 0 || meta.token.isEmpty()) {
            return null;
        }
        String effectivePath = appendDisplayParamIfNeeded(method, path, displayId);
        return requestDirectInternal(meta.port, meta.token, method, effectivePath, extraHeaders,
                null, consumer, timeoutMs);
    }

    private static String appendDisplayParamIfNeeded(String method, String path, int displayId) {
        if (displayId <= 0 || path == null || path.contains("display_id=")) {
            return path;
        }
        if ("GET".equalsIgnoreCase(method)) {
            return path + (path.contains("?") ? "&" : "?") + "display_id=" + displayId;
        }
        return path;
    }

    private static JSONObject attachDisplayToBody(String method, JSONObject body, int displayId) {
        if ("GET".equalsIgnoreCase(method) || displayId < 0) {
            return body;
        }
        if (body == null) {
            if (displayId == 0) {
                return null;
            }
            JSONObject obj = new JSONObject();
            try {
                obj.put("display_id", displayId);
            } catch (Throwable ignored) {
            }
            return obj;
        }
        if (body.has("display_id")) {
            return body;
        }
        try {
            JSONObject copy = new JSONObject(body.toString());
            copy.put("display_id", displayId);
            return copy;
        } catch (Throwable ignored) {
            return body;
        }
    }

    private static PooledConnection checkoutConnection(int port, int timeoutMs, boolean[] reusedOut)
            throws IOException {
        long now = SystemClock.elapsedRealtime();
        synchronized (POOL_LOCK) {
            while (!POOL.isEmpty()) {
                PooledConnection candidate = POOL.removeFirst();
                if (candidate.port != port
                        || candidate.socket.isClosed()
                        || !candidate.socket.isConnected()
                        || candidate.uses >= POOL_MAX_USES
                        || (now - candidate.lastUsedAt) > POOL_IDLE_TTL_MS) {
                    candidate.closeQuietly();
                    continue;
                }
                try {
                    candidate.socket.setSoTimeout(timeoutMs);
                    reusedOut[0] = true;
                    return candidate;
                } catch (Throwable t) {
                    candidate.closeQuietly();
                }
            }
        }
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress("127.0.0.1", port), Math.min(timeoutMs, 3000));
            socket.setSoTimeout(timeoutMs);
            reusedOut[0] = false;
            return new PooledConnection(port, socket);
        } catch (IOException e) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
            throw e;
        }
    }

    private static void returnConnection(PooledConnection conn) {
        if (conn == null) {
            return;
        }
        synchronized (POOL_LOCK) {
            if (!conn.socket.isClosed() && conn.uses < POOL_MAX_USES && POOL.size() < MAX_POOL_SIZE) {
                conn.lastUsedAt = SystemClock.elapsedRealtime();
                POOL.addFirst(conn);
                return;
            }
        }
        conn.closeQuietly();
    }

    private static void closeAllPooledConnections() {
        synchronized (POOL_LOCK) {
            while (!POOL.isEmpty()) {
                POOL.removeFirst().closeQuietly();
            }
        }
    }

    private static CoreResponse requestDirect(int port, String token, String method, String path,
                                              Map<String, String> extraHeaders, JSONObject body,
                                              StreamConsumer consumer, int timeoutMs) {
        try {
            return requestDirectInternal(port, token, method, path, extraHeaders,
                    body, consumer, timeoutMs);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static CoreResponse requestDirectInternal(int port, String token, String method,
                                                      String path, Map<String, String> extraHeaders,
                                                      JSONObject body, StreamConsumer consumer,
                                                      int timeoutMs) throws IOException {
        byte[] payload = body != null ? body.toString().getBytes(StandardCharsets.UTF_8) : null;
        StringBuilder reqHead = new StringBuilder(256);
        reqHead.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        reqHead.append("Host: 127.0.0.1:").append(port).append("\r\n");
        reqHead.append(HEADER).append(": ").append(token).append("\r\n");
        reqHead.append("Connection: keep-alive\r\n");
        reqHead.append("Accept: application/json, image/*\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    reqHead.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
        }
        if (payload != null) {
            reqHead.append("Content-Type: application/json; charset=utf-8\r\n");
            reqHead.append("Content-Length: ").append(payload.length).append("\r\n");
        }
        reqHead.append("\r\n");
        byte[] headBytes = reqHead.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] fullRequest;
        if (payload != null) {
            fullRequest = new byte[headBytes.length + payload.length];
            System.arraycopy(headBytes, 0, fullRequest, 0, headBytes.length);
            System.arraycopy(payload, 0, fullRequest, headBytes.length, payload.length);
        } else {
            fullRequest = headBytes;
        }

        for (int attempt = 0; attempt < 2; attempt++) {
            PooledConnection conn = null;
            boolean[] reused = new boolean[]{false};
            boolean keepConn = false;
            boolean streamCommitted = false;
            try {
                conn = checkoutConnection(port, timeoutMs, reused);
                conn.out.write(fullRequest);
                conn.out.flush();

                String statusLine = readAsciiLine(conn.in);
                if (statusLine == null) {
                    conn.closeQuietly();
                    conn = null;
                    if (reused[0] && attempt == 0) {
                        continue;
                    }
                    return null;
                }
                int code = parseStatusCode(statusLine);
                if (code <= 0) {
                    conn.closeQuietly();
                    conn = null;
                    return null;
                }

                Map<String, String> respHeaders = new LinkedHashMap<>();
                while (true) {
                    String line = readAsciiLine(conn.in);
                    if (line == null || line.isEmpty()) {
                        break;
                    }
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                        String v = line.substring(colon + 1).trim();
                        respHeaders.put(k, v);
                    }
                }

                String contentType = respHeaders.get("content-type");
                long contentLength = -1L;
                String lenStr = respHeaders.get("content-length");
                if (lenStr != null && !lenStr.isEmpty()) {
                    try {
                        contentLength = Long.parseLong(lenStr);
                    } catch (NumberFormatException ignored) {
                        contentLength = -1L;
                    }
                }
                String connHeader = respHeaders.get("connection");
                boolean serverClose = "close".equalsIgnoreCase(connHeader);
                conn.uses++;

                // 304 Not Modified 与 204 No Content 严禁读取包体字节
                if (code == 304 || code == 204) {
                    if (consumer != null) {
                        consumer.onHeaders(code, contentType, 0L, respHeaders);
                    }
                    keepConn = !serverClose;
                    if (keepConn) {
                        returnConnection(conn);
                        conn = null;
                    }
                    return new CoreResponse(code, contentType, new byte[0], respHeaders);
                }

                if (consumer != null) {
                    OutputStream forwardOut = consumer.onHeaders(
                            code, contentType, contentLength, respHeaders);
                    if (forwardOut != null) {
                        streamCommitted = true;
                        boolean streamedOk = streamExact(conn.in, forwardOut, contentLength);
                        forwardOut.flush();
                        if (contentLength >= 0L && !streamedOk) {
                            throw new IOException("incomplete_stream");
                        }
                        keepConn = streamedOk && contentLength >= 0L && !serverClose;
                        if (keepConn) {
                            returnConnection(conn);
                            conn = null;
                        }
                        return new CoreResponse(code, contentType, new byte[0], respHeaders);
                    }
                }

                byte[] bytes;
                boolean readComplete;
                if (contentLength >= 0L) {
                    int cap = (int) Math.min(contentLength, MAX_RESPONSE);
                    bytes = readExact(conn.in, cap);
                    readComplete = bytes.length == cap && contentLength <= MAX_RESPONSE;
                } else {
                    bytes = readAll(conn.in);
                    readComplete = false;
                }
                keepConn = readComplete && !serverClose;
                if (keepConn) {
                    returnConnection(conn);
                    conn = null;
                }
                return new CoreResponse(code, contentType, bytes, respHeaders);
            } catch (IOException ioe) {
                if (conn != null) {
                    conn.closeQuietly();
                    conn = null;
                }
                if (reused[0] && attempt == 0 && !streamCommitted) {
                    continue;
                }
                if (streamCommitted) {
                    throw ioe;
                }
                return null;
            } catch (Throwable t) {
                if (conn != null) {
                    conn.closeQuietly();
                    conn = null;
                }
                if (streamCommitted) {
                    throw new IOException("stream_failed", t);
                }
                return null;
            } finally {
                if (conn != null && !keepConn) {
                    conn.closeQuietly();
                }
            }
        }
        return null;
    }

    private static int parseStatusCode(String statusLine) {
        String[] parts = statusLine.trim().split("\\s+", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
            return -1;
        }
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buf.write(b);
            }
            if (buf.size() > 16 * 1024) {
                throw new IOException("header_line_too_long");
            }
        }
        if (b == -1 && buf.size() == 0) {
            return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static boolean streamExact(InputStream in, OutputStream out, long expected)
            throws IOException {
        byte[] buffer = new byte[16384];
        if (expected < 0L) {
            int n;
            long total = 0L;
            while (total < MAX_RESPONSE && (n = in.read(buffer)) >= 0) {
                int toWrite = (int) Math.min(n, MAX_RESPONSE - total);
                out.write(buffer, 0, toWrite);
                total += toWrite;
            }
            return false;
        }
        if (expected > MAX_RESPONSE) {
            throw new IOException("stream_too_large");
        }
        long remaining = expected;
        while (remaining > 0L) {
            int toRead = (int) Math.min(buffer.length, remaining);
            int n = in.read(buffer, 0, toRead);
            if (n < 0) {
                throw new EOFException("unexpected_eof");
            }
            out.write(buffer, 0, n);
            remaining -= n;
        }
        return true;
    }

    private static byte[] readExact(InputStream in, int expected) throws IOException {
        if (expected <= 0) {
            return new byte[0];
        }
        byte[] out = new byte[expected];
        int offset = 0;
        while (offset < expected) {
            int n = in.read(out, offset, expected - offset);
            if (n < 0) {
                throw new EOFException("unexpected_eof");
            }
            offset += n;
        }
        return out;
    }

    static JSONObject parse(CoreResponse response, String errorCode) throws Exception {
        if (response == null) {
            JSONObject error = Json.error(errorCode);
            error.put("hint", "虚拟屏核心不在线；先运行 ./droidhand.py vscreen create");
            return error;
        }
        JSONObject parsed = parseBody(response);
        if (parsed == null) {
            if (response.code == 403) {
                JSONObject error = Json.error("protected_package_blocked");
                error.put("http", 403);
                return error;
            }
            JSONObject error = Json.error(errorCode);
            error.put("http", response.code);
            return error;
        }
        if (response.code >= 400) {
            parsed.put("ok", false);
            if (!parsed.has("http")) {
                parsed.put("http", response.code);
            }
            if (response.code == 403 && !parsed.has("error")) {
                parsed.put("error", "protected_package_blocked");
            }
        }
        return parsed;
    }

    private static JSONObject parseWithCoreIdCheck(Meta meta, CoreResponse response,
                                                   String errorCode) throws Exception {
        JSONObject parsed = parse(response, errorCode);
        if (meta != null && parsed != null && response != null) {
            String expectedCoreId = meta.coreId;
            String actualCoreId = parsed.optString("core_id", "");
            if (!expectedCoreId.isEmpty() && !actualCoreId.isEmpty()
                    && !expectedCoreId.equals(actualCoreId)) {
                return Json.error("vscreen_core_mismatch");
            }
        }
        return parsed;
    }

    private static JSONObject parseWithIdentityCheck(Meta meta, CoreResponse response,
                                                     String errorCode) throws Exception {
        JSONObject parsed = parseWithCoreIdCheck(meta, response, errorCode);
        if (meta != null && parsed != null && response != null
                && parsed.optBoolean("ok", true)) {
            int actualDisplay = parsed.optInt("display_id", 0);
            if (actualDisplay > 0 && meta.displayId > 0
                    && actualDisplay != meta.displayId
                    && !meta.slotDisplays.contains(actualDisplay)) {
                return Json.error("display_mismatch");
            }
        }
        return parsed;
    }

    private static JSONObject parseBody(CoreResponse response) {
        try {
            return new JSONObject(new String(response.body, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) >= 0) {
            if (out.size() >= MAX_RESPONSE) {
                break;
            }
            out.write(buffer, 0, Math.min(n, MAX_RESPONSE - out.size()));
        }
        return out.toByteArray();
    }
}
