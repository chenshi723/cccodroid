package com.local.droidhand;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.DisplayMetrics;
import android.view.Display;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 虚拟屏注册表与 App 侧代理（V1.2）。
 *
 * <p>核心进程由 droidhand.py 通过 priv 以 shell 身份启动；App 不能自己创建
 * PUBLIC 虚拟屏（缺少 CAPTURE_VIDEO_OUTPUT 签名权限）。CLI 启动核心后把
 * port/token/display_id 注册到这里，App 的 /vscreen/* 与 /screen/*?display=N
 * 再代理到核心。注册信息只存 App 私有 SharedPreferences。
 */
final class VscreenManager {

    static final String KEY_META = "vscreen_meta";
    static final String HEADER = "X-DroidHand-Vscreen";
    private static final int MAX_RESPONSE = 32 * 1024 * 1024;

    private VscreenManager() {
    }

    static final class CoreResponse {
        final int code;
        final String contentType;
        final byte[] body;

        CoreResponse(int code, String contentType, byte[] body) {
            this.code = code;
            this.contentType = contentType == null ? "" : contentType;
            this.body = body == null ? new byte[0] : body;
        }
    }

    static JSONObject meta(Context context) {
        try {
            SharedPreferences prefs =
                    context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY_META, "");
            if (raw == null || raw.isEmpty()) {
                return null;
            }
            return new JSONObject(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    static JSONObject register(Context context, JSONObject input) throws Exception {
        int port = input.optInt("port", 0);
        String token = input.optString("token", "");
        int displayId = input.optInt("display_id", 0);
        int width = input.optInt("width", 0);
        int height = input.optInt("height", 0);
        int density = input.optInt("density", 0);
        int pid = input.optInt("pid", 0);
        if (port < 1 || port > 65535) {
            return Json.error("invalid_port");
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
        JSONObject meta = new JSONObject();
        meta.put("port", port);
        meta.put("token", token);
        meta.put("display_id", displayId);
        meta.put("width", width);
        meta.put("height", height);
        meta.put("density", density);
        meta.put("pid", pid);
        meta.put("core_id", input.optString("core_id", ""));
        meta.put("started_at", input.optLong("started_at", System.currentTimeMillis()));
        meta.put("registered_at", System.currentTimeMillis());
        SharedPreferences prefs =
                context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_META, meta.toString()).apply();
        JSONObject result = Json.ok();
        result.put("registered", true);
        result.put("display_id", displayId);
        result.put("width", width);
        result.put("height", height);
        result.put("density", density);
        result.put("port", port);
        result.put("pid", pid);
        return result;
    }

    static void clear(Context context) {
        try {
            SharedPreferences prefs =
                    context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
            prefs.edit().remove(KEY_META).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 核心实况；未注册或核心离线时返回带 registered/active 的说明。 */
    static JSONObject status(Context context, int requestedDisplay) throws Exception {
        return status(context, requestedDisplay, false);
    }

    static JSONObject status(Context context, int requestedDisplay, boolean brief)
            throws Exception {
        JSONObject meta = meta(context);
        JSONObject result = Json.ok();
        result.put("service", "droidhand");
        if (meta == null) {
            result.put("registered", false);
            result.put("active", false);
            result.put("hint", "运行 ./droidhand.py vscreen create（通过 priv 启动 shell 核心）");
        } else {
            result.put("registered", true);
            result.put("display_id", meta.optInt("display_id", 0));
            result.put("width", meta.optInt("width", 0));
            result.put("height", meta.optInt("height", 0));
            result.put("density", meta.optInt("density", 0));
            result.put("port", meta.optInt("port", 0));
            result.put("pid", meta.optInt("pid", 0));
            CoreResponse response = request(context, "GET", "/status", null, 2500);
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

    /** 核心是否在线（只读 /ping）。 */
    static boolean isCoreAlive(Context context) {
        CoreResponse response = request(context, "GET", "/ping", null, 1200);
        return response != null && response.code == 200;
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

    /** 副屏读屏/操作时轻量续命；失败不影响主操作。 */
    static void touch(Context context) {
        try {
            request(context, "POST", "/touch", new JSONObject(), 1000);
        } catch (Throwable ignored) {
        }
    }

    static JSONObject input(Context context, JSONObject body) throws Exception {
        CoreResponse response = request(context, "POST", "/input", body, 10000);
        return parse(response, "core_unreachable");
    }

    static JSONObject launch(Context context, String component) throws Exception {
        JSONObject body = new JSONObject();
        body.put("component", component);
        CoreResponse response = request(context, "POST", "/launch", body, 12000);
        return parse(response, "core_unreachable");
    }

    static JSONObject destroy(Context context) throws Exception {
        JSONObject meta = meta(context);
        JSONObject result = Json.ok();
        result.put("destroyed", false);
        if (meta == null) {
            result.put("registered", false);
            result.put("hint", "没有已注册的虚拟屏");
            return result;
        }
        result.put("display_id", meta.optInt("display_id", 0));
        CoreResponse response = request(context, "POST", "/destroy", new JSONObject(), 3000);
        boolean clear = false;
        if (response != null && response.code == 200) {
            result.put("destroyed", true);
            result.put("core", parseBody(response));
            clear = true;
        } else {
            result.put("core_unreachable", true);
            boolean alive = isCoreAlive(context);
            boolean pidAlive = isPidAlive(meta.optInt("pid", 0));
            result.put("core_alive", alive);
            result.put("pid_alive", pidAlive);
            if (alive || pidAlive) {
                result.put("kept_registered", true);
                result.put("hint", "核心可能仍存活，已保留注册线索；请用 ./droidhand.py vscreen destroy 校验 pid 后清理");
            } else {
                result.put("hint", "核心未响应且进程已退出；已清除注册");
                clear = true;
            }
        }
        if (clear) {
            clear(context);
        }
        result.put("registered", !clear);
        return result;
    }

    static CoreResponse request(Context context, String method, String path, JSONObject body,
                                int timeoutMs) {
        JSONObject meta = meta(context);
        if (meta == null) {
            return null;
        }
        int port = meta.optInt("port", 0);
        String token = meta.optString("token", "");
        if (port <= 0 || token.isEmpty()) {
            return null;
        }
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + path);
            connection = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(Math.min(timeoutMs, 3000));
            connection.setReadTimeout(timeoutMs);
            connection.setRequestMethod(method);
            connection.setRequestProperty(HEADER, token);
            connection.setRequestProperty("Accept", "application/json, image/*");
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type",
                        "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(payload.length);
                OutputStream out = connection.getOutputStream();
                try {
                    out.write(payload);
                } finally {
                    out.close();
                }
            }
            int code = connection.getResponseCode();
            String contentType = connection.getContentType();
            InputStream in = code >= 400 ? connection.getErrorStream()
                    : connection.getInputStream();
            byte[] bytes = readAll(in);
            return new CoreResponse(code, contentType, bytes);
        } catch (Throwable t) {
            return null;
        } finally {
            if (connection != null) {
                try {
                    connection.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static JSONObject parse(CoreResponse response, String errorCode) throws Exception {
        if (response == null) {
            JSONObject error = Json.error(errorCode);
            error.put("hint", "虚拟屏核心不在线；先运行 ./droidhand.py vscreen create");
            return error;
        }
        JSONObject parsed = parseBody(response);
        if (parsed == null) {
            JSONObject error = Json.error(errorCode);
            error.put("http", response.code);
            return error;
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

    private static byte[] readAll(InputStream in) throws Exception {
        if (in == null) {
            return new byte[0];
        }
        try {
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
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
