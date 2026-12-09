package com.local.droidhand;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * 极简本地 HTTP 服务：只监听 127.0.0.1，所有接口返回 JSON（截图接口返回图片二进制）。
 *
 * <p>没有第三方依赖，直接用 ServerSocket 实现 HTTP/1.1 的最小可用子集：
 * 读取请求行/头部/Content-Length 正文，响应后立即关闭连接。
 */
public final class HttpServer {

    private static final String TAG = "DroidHand";
    public static final String VERSION = "1.2.2";
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private static final int MAX_LINE = 16 * 1024;

    private final Context context;
    private final String token;
    private final Object lock = new Object();
    private final Semaphore screenshotLock = new Semaphore(1);

    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private volatile int port = -1;
    private volatile String lastError = "";
    private ExecutorService pool;
    private Thread acceptThread;

    private volatile JSONArray appsCache;
    private volatile long appsCacheAt;

    public HttpServer(Context context, String token) {
        this.context = context.getApplicationContext();
        this.token = token == null ? "" : token;
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        return port;
    }

    public String getLastError() {
        return lastError;
    }

    public String getToken() {
        return token;
    }

    /** 尝试绑定 127.0.0.1:preferred，端口占用时最多向后尝试 10 个端口。 */
    public synchronized boolean start(int preferredPort) {
        if (running) {
            return true;
        }
        int first = preferredPort <= 0 || preferredPort > 65535 ? 18765 : preferredPort;
        String last = "";
        for (int candidate = first; candidate < first + 10 && candidate <= 65535; candidate++) {
            try {
                ServerSocket socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate), 50);
                serverSocket = socket;
                port = candidate;
                running = true;
                lastError = "";
                pool = Executors.newFixedThreadPool(4);
                acceptThread = new Thread(this::acceptLoop, "droidhand-http-accept");
                acceptThread.setDaemon(true);
                acceptThread.start();
                Log.i(TAG, "http listening on 127.0.0.1:" + candidate);
                return true;
            } catch (Throwable t) {
                last = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
        }
        lastError = last.isEmpty() ? "bind_failed" : last;
        port = -1;
        running = false;
        return false;
    }

    public synchronized void stop() {
        running = false;
        ServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        ExecutorService executor = pool;
        pool = null;
        if (executor != null) {
            executor.shutdownNow();
        }
        Thread thread = acceptThread;
        acceptThread = null;
        if (thread != null) {
            thread.interrupt();
        }
        port = -1;
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                ServerSocket server = serverSocket;
                if (server == null) {
                    break;
                }
                socket = server.accept();
            } catch (Throwable t) {
                if (!running) {
                    break;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            ExecutorService executor = pool;
            if (executor == null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                break;
            }
            executor.execute(() -> handle(socket));
        }
    }

    private void handle(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(20000);
            InputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = client.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.trim().split("\\s+");
            if (parts.length < 2) {
                sendJson(out, 400, Json.error("bad_request"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];

            Map<String, String> headers = new HashMap<>();
            int headerBytes = requestLine.length();
            while (true) {
                String line = readLine(in);
                if (line == null || line.isEmpty()) {
                    break;
                }
                headerBytes += line.length();
                if (headerBytes > 4 * MAX_LINE) {
                    sendJson(out, 431, Json.error("headers_too_large"));
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }

            if (headers.containsKey("origin")) {
                JSONObject error = Json.error("origin_forbidden");
                error.put("hint", "DroidHand 仅接受不带 Origin 的本机请求");
                sendJson(out, 403, error);
                return;
            }

            int contentLength = 0;
            String rawLength = headers.get("content-length");
            if (rawLength != null) {
                try {
                    contentLength = Integer.parseInt(rawLength);
                } catch (NumberFormatException ignored) {
                    contentLength = 0;
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY) {
                sendJson(out, 413, Json.error("body_too_large"));
                return;
            }
            byte[] bodyBytes = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(bodyBytes, read, contentLength - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            if (read < contentLength) {
                sendJson(out, 400, Json.error("incomplete_body"));
                return;
            }

            Uri uri;
            try {
                uri = Uri.parse(target);
            } catch (Throwable t) {
                uri = Uri.parse("/");
            }
            String path = uri.getPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }

            String requiredMethod = requiredMethod(path);
            if (requiredMethod != null && !requiredMethod.equals(method)) {
                JSONObject error = Json.error("method_not_allowed");
                error.put("allowed", requiredMethod);
                sendJson(out, 405, error);
                return;
            }
            if (!"/health".equals(path) && !authorized(headers)) {
                JSONObject error = Json.error("unauthorized");
                error.put("hint", "请求头 X-DroidHand-Token 必须与 App 中显示的一致");
                sendJson(out, 401, error);
                return;
            }

            JSONObject body = new JSONObject();
            if (read > 0) {
                String text = new String(bodyBytes, StandardCharsets.UTF_8).trim();
                if (text.startsWith("{")) {
                    try {
                        body = new JSONObject(text);
                    } catch (JSONException e) {
                        sendJson(out, 400, Json.error("invalid_json"));
                        return;
                    }
                }
            }

            route(path, uri, body, out);
        } catch (java.net.SocketTimeoutException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "request handling failed", t);
        }
    }

    private void route(String path, Uri uri, JSONObject body, OutputStream out) throws Exception {
        switch (path) {
            case "/health":
                sendJson(out, 200, health());
                return;
            case "/apps":
                sendJson(out, 200, appList(uri, body));
                return;
            case "/app/launch":
                sendJson(out, 200, appLaunch(uri, body));
                return;
            case "/screen/tree":
                sendJson(out, 200, screenTree(uri, body));
                return;
            case "/screen/current":
                sendJson(out, 200, screenCurrent(uri, body));
                return;
            case "/screen/tap":
                sendJson(out, 200, screenTap(uri, body, false));
                return;
            case "/screen/longpress":
                sendJson(out, 200, screenTap(uri, body, true));
                return;
            case "/screen/input":
                sendJson(out, 200, screenInput(uri, body));
                return;
            case "/screen/swipe":
                sendJson(out, 200, screenSwipe(uri, body));
                return;
            case "/screen/key":
                sendJson(out, 200, screenKey(uri, body));
                return;
            case "/screen/find":
                sendJson(out, 200, screenFind(uri, body));
                return;
            case "/screen/shot":
                screenShot(uri, out);
                return;
            case "/clipboard":
                sendJson(out, 200, clipboardSet(uri, body));
                return;
            case "/vscreen/create":
                sendJson(out, 200, vscreenCreate(uri, body));
                return;
            case "/vscreen/status":
                sendJson(out, 200, vscreenStatus(uri, body));
                return;
            case "/vscreen/register":
                sendJson(out, 200, vscreenRegister(body));
                return;
            case "/vscreen/destroy":
                sendJson(out, 200, vscreenDestroy());
                return;
            default:
                JSONObject error = Json.error("not_found");
                error.put("path", path);
                error.put("routes", new JSONArray()
                        .put("GET /health")
                        .put("GET /apps")
                        .put("POST /app/launch")
                        .put("GET /screen/tree")
                        .put("GET /screen/current")
                        .put("POST /screen/tap")
                        .put("POST /screen/longpress")
                        .put("POST /screen/input")
                        .put("POST /screen/swipe")
                        .put("POST /screen/key")
                        .put("GET /screen/find")
                        .put("GET /screen/shot")
                        .put("POST /clipboard")
                        .put("POST /vscreen/create")
                        .put("GET /vscreen/status")
                        .put("POST /vscreen/register")
                        .put("POST /vscreen/destroy"));
                sendJson(out, 404, error);
        }
    }

    /** 查询/读屏/截图用 GET，动作/剪贴板/虚拟屏管理用 POST；未知路径返回 null。 */
    private static String requiredMethod(String path) {
        switch (path) {
            case "/health":
            case "/apps":
            case "/screen/tree":
            case "/screen/current":
            case "/screen/find":
            case "/screen/shot":
            case "/vscreen/status":
                return "GET";
            case "/app/launch":
            case "/screen/tap":
            case "/screen/longpress":
            case "/screen/input":
            case "/screen/swipe":
            case "/screen/key":
            case "/clipboard":
            case "/vscreen/create":
            case "/vscreen/register":
            case "/vscreen/destroy":
                return "POST";
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // 路由实现
    // ------------------------------------------------------------------

    private JSONObject health() throws JSONException {
        JSONObject result = Json.ok();
        result.put("service", "droidhand");
        result.put("version", VERSION);
        result.put("protocol", 3);
        result.put("accessibility", DroidAccessibilityService.isConnected());
        result.put("multi_window", true);
        result.put("vscreen", true);
        result.put("vscreen_registered", VscreenManager.meta(context) != null);
        result.put("port", port);
        result.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        result.put("sdk", Build.VERSION.SDK_INT);
        result.put("screen", screenSize(context));
        result.put("token_required", !token.isEmpty());
        result.put("time", System.currentTimeMillis());
        return result;
    }

    private JSONObject appList(Uri uri, JSONObject body) throws JSONException {
        JSONArray all = appsCache;
        long now = System.currentTimeMillis();
        if (all == null || now - appsCacheAt > 60000L) {
            all = buildApps();
            appsCache = all;
            appsCacheAt = now;
        }
        String query = param(body, uri, "q").toLowerCase(Locale.ROOT);
        boolean launchableOnly = boolParam(body, uri, "launchable", false);
        JSONArray filtered = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject item = all.optJSONObject(i);
            if (item == null) {
                continue;
            }
            if (launchableOnly && !item.optBoolean("launchable")) {
                continue;
            }
            if (!query.isEmpty()) {
                String label = item.optString("label", "").toLowerCase(Locale.ROOT);
                String pkg = item.optString("package", "").toLowerCase(Locale.ROOT);
                if (!label.contains(query) && !pkg.contains(query)) {
                    continue;
                }
            }
            filtered.put(item);
        }
        JSONObject result = Json.ok();
        result.put("count", filtered.length());
        result.put("apps", filtered);
        return result;
    }

    private JSONArray buildApps() {
        List<AppIndex.Entry> entries = AppIndex.load(context);
        JSONArray result = new JSONArray();
        for (AppIndex.Entry entry : entries) {
            try {
                JSONObject item = new JSONObject();
                item.put("package", entry.packageName);
                item.put("label", entry.label);
                item.put("system", entry.system);
                item.put("launchable", entry.launchable);
                result.put(item);
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    private JSONObject appLaunch(Uri uri, JSONObject body) throws Exception {
        String query = param(body, uri, "package");
        if (query.isEmpty()) {
            query = param(body, uri, "name");
        }
        if (query.isEmpty()) {
            query = param(body, uri, "q");
        }
        if (query.isEmpty()) {
            return Json.error("missing_query");
        }
        int display = intParam(body, uri, "display", 0);
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            JSONObject resolved = service.resolveLaunch(query);
            if (!resolved.optBoolean("ok")) {
                return resolved;
            }
            String component = resolved.optString("component", "");
            if (component.isEmpty()) {
                JSONObject error = Json.error("app_not_launchable");
                error.put("package", resolved.optString("package"));
                error.put("label", resolved.optString("label"));
                return error;
            }
            JSONObject launched = VscreenManager.launch(context, component);
            if (!launched.optBoolean("ok")) {
                launched.put("package", resolved.optString("package"));
                launched.put("label", resolved.optString("label"));
                launched.put("display", display);
                return launched;
            }
            JSONObject result = Json.ok();
            result.put("package", resolved.optString("package"));
            result.put("label", resolved.optString("label"));
            result.put("component", component);
            result.put("display", display);
            result.put("core", launched);
            return maybeWait(result, body, uri);
        }
        JSONObject result = service.launchApp(query);
        return maybeWait(result, body, uri);
    }

    private JSONObject screenTree(Uri uri, JSONObject body) throws Exception {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        int limit = intParam(body, uri, "limit", 400);
        int depth = intParam(body, uri, "depth", 60);
        String packageFilter = param(body, uri, "package");
        boolean raw = boolParam(body, uri, "raw", false);
        boolean textOnly = boolParam(body, uri, "text_only", false);
        int display = intParam(body, uri, "display", 0);
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long started = SystemClock.elapsedRealtime();
        JSONObject result = service.dumpTree(limit, depth, packageFilter, raw, display,
                textOnly);
        result.put("took_ms", SystemClock.elapsedRealtime() - started);
        return result;
    }

    private JSONObject screenCurrent(Uri uri, JSONObject body) throws Exception {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        int display = intParam(body, uri, "display", 0);
        if (display > 0) {
            VscreenManager.touch(context);
        }
        return service.currentWindow(display);
    }

    private JSONObject screenFind(Uri uri, JSONObject body) throws Exception {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        String query = param(body, uri, "text");
        if (query.isEmpty()) {
            query = param(body, uri, "desc");
        }
        boolean exact = boolParam(body, uri, "exact", false);
        int limit = intParam(body, uri, "limit", 20);
        String packageFilter = param(body, uri, "package");
        boolean raw = boolParam(body, uri, "raw", false);
        int display = intParam(body, uri, "display", 0);
        if (display > 0) {
            VscreenManager.touch(context);
        }
        return service.find(query, exact, limit, packageFilter, raw, display);
    }

    private JSONObject screenTap(Uri uri, JSONObject body, boolean longPress) throws Exception {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        int display = intParam(body, uri, "display", 0);
        if (display > 0) {
            VscreenManager.touch(context);
        }
        boolean hasCoordinates = body.has("x") || uri.getQueryParameter("x") != null;
        JSONObject result;
        if (hasCoordinates) {
            int x = intParam(body, uri, "x", -1);
            int y = intParam(body, uri, "y", -1);
            if (x < 0 || y < 0) {
                return Json.error("invalid_coordinates");
            }
            if (display > 0) {
                JSONObject payload = new JSONObject();
                payload.put("action", longPress ? "longpress" : "tap");
                payload.put("x", x);
                payload.put("y", y);
                result = VscreenManager.input(context, payload);
                result.put("display", display);
            } else {
                result = service.tap(x, y, longPress);
            }
        } else {
            String query = param(body, uri, "text");
            if (query.isEmpty()) {
                query = param(body, uri, "desc");
            }
            if (query.isEmpty()) {
                return Json.error("missing_target");
            }
            boolean exact = boolParam(body, uri, "exact", false);
            int index = intParam(body, uri, "index", 0);
            String packageFilter = param(body, uri, "package");
            boolean raw = boolParam(body, uri, "raw", false);
            result = service.tapByText(query, exact, index, longPress, packageFilter, raw,
                    display);
            if (!result.optBoolean("ok") && display > 0
                    && "gesture_requires_core".equals(result.optString("error"))) {
                JSONArray center = result.optJSONArray("center");
                if (center != null && center.length() >= 2) {
                    JSONObject payload = new JSONObject();
                    payload.put("action", longPress ? "longpress" : "tap");
                    payload.put("x", center.optInt(0));
                    payload.put("y", center.optInt(1));
                    JSONObject core = VscreenManager.input(context, payload);
                    if (core.optBoolean("ok")) {
                        JSONObject merged = Json.ok();
                        merged.put("method", "core_gesture");
                        merged.put("display", display);
                        for (String key : new String[]{"matched", "index", "text",
                                "package", "bounds", "center"}) {
                            if (result.has(key)) {
                                merged.put(key, result.opt(key));
                            }
                        }
                        result = merged;
                    } else {
                        core.put("original_error", result.optString("error"));
                        core.put("text", result.optString("text"));
                        core.put("center", center);
                        result = core;
                    }
                }
            }
        }
        return maybeWait(result, body, uri);
    }

    private JSONObject screenInput(Uri uri, JSONObject body) throws Exception {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        boolean hasText = body.has("text") || uri.getQueryParameter("text") != null;
        if (!hasText) {
            return Json.error("missing_text");
        }
        String text = param(body, uri, "text");
        int x = intParam(body, uri, "x", -1);
        int y = intParam(body, uri, "y", -1);
        boolean hasCoordinates = x >= 0 && y >= 0;
        boolean tapWanted = hasCoordinates && boolParam(body, uri, "tap", true);
        String packageFilter = param(body, uri, "package");
        boolean raw = boolParam(body, uri, "raw", false);
        int display = intParam(body, uri, "display", 0);
        if (display > 0) {
            VscreenManager.touch(context);
        }
        JSONObject result;
        if (display > 0) {
            if (tapWanted) {
                JSONObject payload = new JSONObject();
                payload.put("action", "tap");
                payload.put("x", x);
                payload.put("y", y);
                JSONObject tapped = VscreenManager.input(context, payload);
                if (!tapped.optBoolean("ok")) {
                    tapped.put("stage", "tap");
                    tapped.put("display", display);
                    return maybeWait(tapped, body, uri);
                }
                try {
                    Thread.sleep(220);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            // 副屏的 tap 已由核心完成，这里只按坐标定位输入框并写文字。
            result = service.inputText(text, x, y, false, packageFilter, raw, display);
        } else {
            result = service.inputText(text, x, y, tapWanted, packageFilter, raw);
        }
        result.put("tapped", tapWanted);
        return maybeWait(result, body, uri);
    }

    private JSONObject screenSwipe(Uri uri, JSONObject body) throws Exception {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        int x1 = intParam(body, uri, "x1", -1);
        int y1 = intParam(body, uri, "y1", -1);
        int x2 = intParam(body, uri, "x2", -1);
        int y2 = intParam(body, uri, "y2", -1);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            return Json.error("invalid_coordinates");
        }
        int duration = intParam(body, uri, "duration", 300);
        int display = intParam(body, uri, "display", 0);
        if (display > 0) {
            VscreenManager.touch(context);
        }
        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "swipe");
            payload.put("x1", x1);
            payload.put("y1", y1);
            payload.put("x2", x2);
            payload.put("y2", y2);
            payload.put("duration", duration);
            result = VscreenManager.input(context, payload);
            result.put("display", display);
        } else {
            result = service.swipe(x1, y1, x2, y2, duration);
        }
        return maybeWait(result, body, uri);
    }

    private JSONObject screenKey(Uri uri, JSONObject body) throws Exception {
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        String key = param(body, uri, "key");
        if (key.isEmpty()) {
            key = param(body, uri, "name");
        }
        if (key.isEmpty()) {
            return Json.error("missing_key");
        }
        int display = intParam(body, uri, "display", 0);
        if (display > 0) {
            VscreenManager.touch(context);
        }
        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", key);
            result = VscreenManager.input(context, payload);
            result.put("display", display);
        } else {
            result = service.globalKey(key);
        }
        return maybeWait(result, body, uri);
    }

    private void screenShot(Uri uri, OutputStream out) throws Exception {
        screenshotLock.acquire();
        try {
            int display = intParam(new JSONObject(), uri, "display", 0);
            if (display > 0) {
                screenShotVirtual(uri, out, display);
                return;
            }
            DroidAccessibilityService service = DroidAccessibilityService.getInstance();
            if (service == null) {
                sendJson(out, 503, noService());
                return;
            }
            Bitmap bitmap = null;
            try {
                try {
                    bitmap = service.takeScreenshotBitmap();
                } catch (Throwable t) {
                    JSONObject error = Json.error("screenshot_failed");
                    error.put("detail", String.valueOf(t.getMessage()));
                    sendJson(out, 200, error);
                    return;
                }

                JSONObject empty = new JSONObject();
                int max = intParam(empty, uri, "max", 0);
                if (max > 0 && Math.max(bitmap.getWidth(), bitmap.getHeight()) > max) {
                    float scale = max / (float) Math.max(bitmap.getWidth(), bitmap.getHeight());
                    int width = Math.max(1, Math.round(bitmap.getWidth() * scale));
                    int height = Math.max(1, Math.round(bitmap.getHeight() * scale));
                    try {
                        Bitmap scaled = Bitmap.createScaledBitmap(bitmap, width, height, true);
                        if (scaled != bitmap) {
                            bitmap.recycle();
                            bitmap = scaled;
                        }
                    } catch (Throwable ignored) {
                    }
                }

                if (boolParam(empty, uri, "grid", false)) {
                    Bitmap gridded = withGrid(bitmap);
                    if (gridded != bitmap) {
                        bitmap.recycle();
                        bitmap = gridded;
                    }
                }

                String format = param(empty, uri, "format");
                int quality = Math.max(30, Math.min(intParam(empty, uri, "quality", 85), 100));
                boolean jpeg = "jpg".equalsIgnoreCase(format)
                        || "jpeg".equalsIgnoreCase(format);
                String mime = jpeg ? "image/jpeg" : "image/png";
                int width = bitmap.getWidth();
                int height = bitmap.getHeight();
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                boolean compressed;
                if (jpeg) {
                    compressed = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer);
                } else {
                    compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                }
                if (!compressed) {
                    sendJson(out, 200, Json.error("screenshot_encode_failed"));
                    return;
                }
                byte[] bytes = buffer.toByteArray();
                if (boolParam(empty, uri, "b64", false)) {
                    JSONObject result = Json.ok();
                    result.put("mime", mime);
                    result.put("width", width);
                    result.put("height", height);
                    result.put("bytes", bytes.length);
                    result.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                    sendJson(out, 200, result);
                } else {
                    sendBytes(out, 200, mime, bytes);
                }
            } finally {
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        } finally {
            screenshotLock.release();
        }
    }

    /** 副屏截图：代理到 VsCore 的 ImageReader 帧，支持缩放、网格与 base64。 */
    private void screenShotVirtual(Uri uri, OutputStream out, int display) throws Exception {
        JSONObject empty = new JSONObject();
        String format = param(empty, uri, "format");
        if (format.isEmpty()) {
            format = "png";
        }
        int quality = Math.max(30, Math.min(intParam(empty, uri, "quality", 85), 100));
        StringBuilder params = new StringBuilder();
        params.append("format=").append(uriEncode(format));
        params.append("&quality=").append(quality);
        int max = intParam(empty, uri, "max", 0);
        if (max > 0) {
            params.append("&max=").append(max);
        }
        if (boolParam(empty, uri, "grid", false)) {
            params.append("&grid=1");
        }
        if (boolParam(empty, uri, "b64", false)) {
            params.append("&b64=1");
        }
        VscreenManager.CoreResponse response =
                VscreenManager.request(context, "GET", "/snapshot?" + params, null, 15000);
        if (response == null) {
            JSONObject error = Json.error("core_unreachable");
            error.put("display", display);
            error.put("hint", "虚拟屏核心不在线；先运行 ./droidhand.py vscreen create");
            sendJson(out, 200, error);
            return;
        }
        if (response.code == 200
                && response.contentType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            sendBytes(out, 200, response.contentType, response.body);
            return;
        }
        try {
            JSONObject parsed = new JSONObject(
                    new String(response.body, StandardCharsets.UTF_8));
            parsed.put("display", display);
            sendJson(out, 200, parsed);
        } catch (Throwable t) {
            JSONObject error = Json.error("vscreen_snapshot_failed");
            error.put("display", display);
            error.put("http", response.code);
            sendJson(out, 200, error);
        }
    }

    private static String uriEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (Throwable t) {
            return value;
        }
    }

    /** 服务端网格兜底：Pillow 不可用时由 Java Canvas 绘制 0-1000 参考线。 */
    private static Bitmap withGrid(Bitmap source) {
        Bitmap out;
        try {
            out = source.copy(Bitmap.Config.ARGB_8888, true);
        } catch (Throwable t) {
            return source;
        }
        if (out == null) {
            return source;
        }
        Canvas canvas = new Canvas(out);
        int width = out.getWidth();
        int height = out.getHeight();
        if (width <= 0 || height <= 0) {
            return out;
        }

        try {
            Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setColor(0x4E00E5FF);
        line.setStrokeWidth(Math.max(1f, width / 1700f));
        for (int i = 0; i <= 10; i++) {
            float x = i * (width - 1) / 10f;
            float y = i * (height - 1) / 10f;
            canvas.drawLine(x, 0f, x, height - 1f, line);
            canvas.drawLine(0f, y, width - 1f, y, line);
        }

        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(0xFFFFFFFF);
        text.setTextSize(Math.max(14f, width / 80f));
        text.setTypeface(Typeface.DEFAULT_BOLD);
        Paint background = new Paint();
        background.setColor(0x91000000);
        float pad = Math.max(2f, text.getTextSize() / 6f);
        Paint.FontMetrics metrics = text.getFontMetrics();
        float textHeight = metrics.descent - metrics.ascent;

        for (int i = 0; i <= 10; i++) {
            String label = String.valueOf(i * 100);
            float textWidth = text.measureText(label);
            float x = i * (width - 1) / 10f;
            float y = i * (height - 1) / 10f;

            float tx = Math.min(Math.max(2f, x - textWidth / 2f),
                    Math.max(2f, width - textWidth - 2f));
            float ty = 2f - metrics.ascent;
            canvas.drawRect(tx - pad, 2f - pad, tx + textWidth + pad,
                    2f + textHeight + pad, background);
            canvas.drawText(label, tx, ty, text);

            if (i == 0) {
                continue;
            }
            tx = 2f;
            ty = y - textHeight / 2f - metrics.ascent;
            ty = Math.min(Math.max(2f - metrics.ascent, ty),
                    Math.max(2f - metrics.ascent, height - 2f - metrics.descent));
            canvas.drawRect(tx - pad, ty + metrics.ascent - pad,
                    tx + textWidth + pad, ty + metrics.descent + pad, background);
            canvas.drawText(label, tx, ty, text);
            }
            return out;
        } catch (Throwable t) {
            try {
                out.recycle();
            } catch (Throwable ignored) {
            }
            return source;
        }
    }

    /** 写系统剪贴板，供 0 节点页面的盲贴输入使用。 */
    private JSONObject clipboardSet(Uri uri, JSONObject body) throws JSONException {
        boolean hasText = (body != null && body.has("text"))
                || uri.getQueryParameter("text") != null;
        if (!hasText) {
            return Json.error("missing_text");
        }
        String text = param(body, uri, "text");
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                return Json.error("clipboard_unavailable");
            }
            if (text.isEmpty()) {
                clipboard.clearPrimaryClip();
            } else {
                clipboard.setPrimaryClip(ClipData.newPlainText("DroidHand", text));
            }
        } catch (Throwable t) {
            JSONObject error = Json.error("clipboard_write_failed");
            error.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
            return error;
        }
        JSONObject result = Json.ok();
        result.put("chars", text.length());
        result.put("cleared", text.isEmpty());
        result.put("method", "clipboard");
        return result;
    }

    // ------------------------------------------------------------------
    // 虚拟屏管理
    // ------------------------------------------------------------------

    /**
     * App 自己无法创建 PUBLIC 虚拟屏（CAPTURE_VIDEO_OUTPUT 是签名权限），
     * 创建由 CLI 通过 priv 启动 shell 核心完成；这里只在核心已注册时返回复用结果。
     */
    private JSONObject vscreenCreate(Uri uri, JSONObject body) throws Exception {
        int display = intParam(body, uri, "display", 0);
        JSONObject status = VscreenManager.status(context, display);
        if (status.optBoolean("active", false)) {
            status.put("reused", true);
            return status;
        }
        JSONObject error = Json.error("privileged_create_required");
        error.put("registered", status.optBoolean("registered", false));
        error.put("app_uid", android.os.Process.myUid());
        error.put("capture_video_output", false);
        error.put("hint", "普通 App 缺少 CAPTURE_VIDEO_OUTPUT 签名权限，不能创建能承载其他应用的 "
                + "PUBLIC 虚拟屏。请在终端运行 ./droidhand.py vscreen create，"
                + "由 priv（shell）启动虚拟屏核心。");
        error.put("cli", "./droidhand.py vscreen create");
        error.put("status", status);
        return error;
    }

    private JSONObject vscreenStatus(Uri uri, JSONObject body) throws Exception {
        return VscreenManager.status(context, intParam(body, uri, "display", 0),
                boolParam(body, uri, "brief", false));
    }

    private JSONObject vscreenRegister(JSONObject body) throws Exception {
        return VscreenManager.register(context, body);
    }

    private JSONObject vscreenDestroy() throws Exception {
        return VscreenManager.destroy(context);
    }

    // ------------------------------------------------------------------
    // HTTP 基础
    // ------------------------------------------------------------------

    private boolean authorized(Map<String, String> headers) {
        if (token.isEmpty()) {
            return false;
        }
        String provided = headers.get("x-droidhand-token");
        return token.equals(provided);
    }

    private JSONObject noService() throws JSONException {
        JSONObject error = Json.error("accessibility_service_not_connected");
        error.put("hint", "请在 DroidHand App 中打开无障碍服务");
        return error;
    }

    private static JSONObject maybeWait(JSONObject result, JSONObject body, Uri uri) {
        int wait = intParam(body, uri, "wait_ms", 0);
        if (wait <= 0) {
            wait = intParam(body, uri, "wait", 0);
        }
        if (wait > 0) {
            try {
                Thread.sleep(Math.min(wait, 3000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return result;
    }

    private static String param(JSONObject body, Uri uri, String key) {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object value = body.opt(key);
            if (value instanceof String) {
                return (String) value;
            }
            return String.valueOf(value);
        }
        try {
            String value = uri.getQueryParameter(key);
            return value == null ? "" : value;
        } catch (Throwable t) {
            return "";
        }
    }

    private static int intParam(JSONObject body, Uri uri, String key, int fallback) {
        String value = param(body, uri, key);
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return (int) Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean boolParam(JSONObject body, Uri uri, String key, boolean fallback) {
        String value = param(body, uri, key);
        if (value.isEmpty()) {
            return fallback;
        }
        return "1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buffer.write(b);
            }
            if (buffer.size() > MAX_LINE) {
                throw new IOException("line_too_long");
            }
        }
        if (b == -1 && buffer.size() == 0) {
            return null;
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void sendJson(OutputStream out, int code, JSONObject object) throws IOException {
        sendBytes(out, code, "application/json; charset=utf-8",
                object.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void sendEmpty(OutputStream out, int code) throws IOException {
        byte[] head = responseHead(code, "text/plain; charset=utf-8", 0)
                .getBytes(StandardCharsets.ISO_8859_1);
        out.write(head);
        out.flush();
    }

    private static void sendBytes(OutputStream out, int code, String contentType, byte[] body)
            throws IOException {
        byte[] head = responseHead(code, contentType, body.length)
                .getBytes(StandardCharsets.ISO_8859_1);
        out.write(head);
        out.write(body);
        out.flush();
    }

    private static String responseHead(int code, String contentType, int length) {
        return "HTTP/1.1 " + code + " " + reason(code) + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + length + "\r\n"
                + "Connection: close\r\n"
                + "Cache-Control: no-store\r\n"
                + "\r\n";
    }

    private static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 413:
                return "Payload Too Large";
            case 431:
                return "Request Header Fields Too Large";
            case 503:
                return "Service Unavailable";
            default:
                return "Internal Server Error";
        }
    }

    private static JSONArray screenSize(Context context) {
        try {
            DisplayManager manager =
                    (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);
                return new JSONArray().put(metrics.widthPixels).put(metrics.heightPixels);
            }
        } catch (Throwable ignored) {
        }
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        return new JSONArray().put(metrics.widthPixels).put(metrics.heightPixels);
    }
}
