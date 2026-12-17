package com.local.droidhand;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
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
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 极简本地 HTTP 服务（Wave 1/2/3）：只监听 127.0.0.1，支持 HTTP/1.1 Keep-Alive、
 * TCP_NODELAY 与小响应头体合并单次写出。
 *
 * <p>保留全部安全边界：loopback-only、Origin/Referer/Sec-Fetch 拦截、
 * Host 校验、Transfer-Encoding 拒绝、恒定时间 Token 鉴权、受保护包与密码框拦截、
 * Kill Switch 熔断与 L2 高危动作二次确认。
 */
public final class HttpServer {

    private static final String TAG = "DroidHand";
    public static final String VERSION = "1.3.2";
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private static final int SHARE_MAX_BODY = 48 * 1024 * 1024;
    private static final int MAX_LINE = 16 * 1024;
    private static final int MAX_HEADER_BYTES = 4 * MAX_LINE;
    private static final int MERGED_WRITE_LIMIT = 512 * 1024;
    private static final int MAX_KEEPALIVE_REQUESTS = 100;
    private static final long KEEPALIVE_IDLE_MS = 2500L;
    private static final long HEADER_TIMEOUT_MS = 5000L;
    private static final long BODY_TIMEOUT_MS = 5000L;
    private static final long TOTAL_TIMEOUT_MS = 45000L;
    private static final long SCREENSHOT_LOCK_TIMEOUT_MS = 3000L;

    private final Context context;
    private final String token;
    private final Semaphore mainScreenshotLock = new Semaphore(1);
    private final Semaphore vscreenScreenshotLock = new Semaphore(1);

    private volatile ServerSocket serverSocket;
    private volatile boolean running;
    private volatile int port = -1;
    private volatile String lastError = "";
    private ThreadPoolExecutor pool;
    private Thread acceptThread;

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
                pool = new ThreadPoolExecutor(
                        4,
                        16,
                        30L,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(32));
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
        ThreadPoolExecutor executor = pool;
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
                try {
                    socket.setTcpNoDelay(true);
                } catch (Throwable ignored) {
                }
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
            ThreadPoolExecutor executor = pool;
            if (executor == null) {
                closeQuietly(socket);
                break;
            }
            try {
                executor.execute(() -> handle(socket));
            } catch (RejectedExecutionException rejected) {
                sendBusyAndClose(socket);
            }
        }
    }

    private void sendBusyAndClose(Socket socket) {
        try {
            socket.setSoTimeout(1000);
            OutputStream out = socket.getOutputStream();
            sendJson(out, 503, Json.error("server_busy"), null, false);
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(socket);
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void updateSoTimeout(Socket socket, long deadlineMs)
            throws SocketTimeoutException {
        long remaining = deadlineMs - SystemClock.elapsedRealtime();
        if (remaining <= 0L) {
            throw new SocketTimeoutException("request_timeout");
        }
        try {
            socket.setSoTimeout((int) Math.min(remaining, Integer.MAX_VALUE));
        } catch (IOException ignored) {
        }
    }

    private boolean shouldKeepAlive(boolean isHttp11, Map<String, String> headers, int reqCount) {
        if (!isHttp11 || !running || reqCount + 1 >= MAX_KEEPALIVE_REQUESTS) {
            return false;
        }
        String conn = headers != null ? headers.get("connection") : null;
        if (conn != null && "close".equalsIgnoreCase(conn.trim())) {
            return false;
        }
        ThreadPoolExecutor executor = pool;
        return executor != null
                && executor.getQueue().isEmpty()
                && executor.getActiveCount() < 12;
    }

    private void handle(Socket socket) {
        final boolean[] responseStarted = new boolean[]{false};
        OutputStream out = null;
        int reqCount = 0;
        try (Socket client = socket) {
            try {
                client.setTcpNoDelay(true);
            } catch (Throwable ignored) {
            }
            InputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            out = client.getOutputStream();

            for (; reqCount < MAX_KEEPALIVE_REQUESTS && running; reqCount++) {
                responseStarted[0] = false;
                long firstTimeout = reqCount == 0 ? HEADER_TIMEOUT_MS : KEEPALIVE_IDLE_MS;
                try {
                    client.setSoTimeout((int) firstTimeout);
                } catch (IOException ignored) {
                }

                // 1. Request line -> 400 bad_request
                String requestLine;
                try {
                    requestLine = readLine(in);
                } catch (LineTooLongException e) {
                    sendJson(out, 400, Json.error("bad_request"), responseStarted, false);
                    return;
                } catch (SocketTimeoutException idleTimeout) {
                    if (reqCount > 0) {
                        return;
                    }
                    throw idleTimeout;
                }
                if (requestLine == null || requestLine.isEmpty()) {
                    return;
                }

                long now = SystemClock.elapsedRealtime();
                long totalDeadline = now + TOTAL_TIMEOUT_MS;
                long headerDeadline = Math.min(totalDeadline, now + HEADER_TIMEOUT_MS);

                String[] parts = requestLine.trim().split("\\s+");
                if (parts.length < 2 || parts.length > 3) {
                    sendJson(out, 400, Json.error("bad_request"), responseStarted, false);
                    return;
                }
                if (parts.length == 3 && !parts[2].toUpperCase(Locale.ROOT).startsWith("HTTP/")) {
                    sendJson(out, 400, Json.error("bad_request"), responseStarted, false);
                    return;
                }
                String method = parts[0].toUpperCase(Locale.ROOT);
                String target = parts[1];
                boolean isHttp11 = parts.length == 3 && "HTTP/1.1".equalsIgnoreCase(parts[2]);

                // 2. Read headers (cap 4 * 16KB, 5000ms deadline)
                Map<String, String> headers = new HashMap<>();
                int headerBytes = requestLine.length();
                boolean duplicateHeader = false;
                boolean malformedHeader = false;
                while (true) {
                    updateSoTimeout(client, headerDeadline);
                    String line;
                    try {
                        line = readLine(in);
                    } catch (LineTooLongException e) {
                        sendJson(out, 431, Json.error("headers_too_large"), responseStarted, false);
                        return;
                    }
                    if (line == null || line.isEmpty()) {
                        break;
                    }
                    headerBytes += line.length();
                    if (headerBytes > MAX_HEADER_BYTES) {
                        sendJson(out, 431, Json.error("headers_too_large"), responseStarted, false);
                        return;
                    }
                    int colon = line.indexOf(':');
                    if (colon <= 0) {
                        malformedHeader = true;
                        continue;
                    }
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String value = line.substring(colon + 1).trim();
                    if (isSingletonHeader(name) && headers.containsKey(name)) {
                        duplicateHeader = true;
                    } else {
                        headers.put(name, value);
                    }
                }
                if (malformedHeader) {
                    sendJson(out, 400, Json.error("bad_request"), responseStarted, false);
                    return;
                }
                if (duplicateHeader) {
                    sendJson(out, 400, Json.error("duplicate_header"), responseStarted, false);
                    return;
                }

                // 3. Browser / DNS rebinding guard (P1-1)
                if (headers.containsKey("origin")) {
                    JSONObject error = Json.error("origin_forbidden");
                    error.put("hint", "DroidHand 仅接受不带 Origin 的本机请求");
                    sendJson(out, 403, error, responseStarted, false);
                    return;
                }
                if (headers.containsKey("referer") || hasSecFetchHeader(headers)) {
                    JSONObject error = Json.error("browser_request_forbidden");
                    error.put("hint", "DroidHand 拒绝浏览器上下文请求");
                    sendJson(out, 403, error, responseStarted, false);
                    return;
                }
                String host = headers.get("host");
                if (host == null || host.isEmpty()) {
                    sendJson(out, 400, Json.error("missing_host"), responseStarted, false);
                    return;
                }
                if (!isAllowedHost(host)) {
                    sendJson(out, 403, Json.error("invalid_host"), responseStarted, false);
                    return;
                }

                // 4. Reject non-empty Transfer-Encoding -> 501 transfer_encoding_unsupported
                String transferEncoding = headers.get("transfer-encoding");
                if (transferEncoding != null && !transferEncoding.trim().isEmpty()) {
                    sendJson(out, 501, Json.error("transfer_encoding_unsupported"),
                            responseStarted, false);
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

                // 5. Authenticate BEFORE method check (405) or reading body (except GET /health)
                boolean isPublicHealth = "/health".equals(path) && "GET".equals(method);
                if (!isPublicHealth && !authorized(headers)) {
                    JSONObject error = Json.error("unauthorized");
                    error.put("hint", "请求头 X-DroidHand-Token 必须与 App 中显示的一致");
                    sendJson(out, 401, error, responseStarted, false);
                    return;
                }

                // 6. Check requiredMethod(path) -> 404 / 405
                String requiredMethod = requiredMethod(path);
                if (requiredMethod == null) {
                    sendNotFound(out, path, responseStarted, false);
                    return;
                }
                if ("GET_OR_POST".equals(requiredMethod)) {
                    if (!"GET".equals(method) && !"POST".equals(method)) {
                        JSONObject error = Json.error("method_not_allowed");
                        error.put("allowed", "GET, POST");
                        sendJson(out, 405, error, responseStarted, false);
                        return;
                    }
                } else if (!requiredMethod.equals(method)) {
                    JSONObject error = Json.error("method_not_allowed");
                    error.put("allowed", requiredMethod);
                    sendJson(out, 405, error, responseStarted, false);
                    return;
                }

                // 7. Parse Content-Length strictly & read exact body
                int maxBodyForRoute = "/intent/share".equals(path) ? SHARE_MAX_BODY : MAX_BODY;
                int contentLength = 0;
                String rawLength = headers.get("content-length");
                if (rawLength != null) {
                    String trimmed = rawLength.trim();
                    if (!isAsciiDigits(trimmed)) {
                        sendJson(out, 400, Json.error("invalid_content_length"),
                                responseStarted, false);
                        return;
                    }
                    long parsedLength;
                    try {
                        parsedLength = Long.parseLong(trimmed);
                    } catch (NumberFormatException e) {
                        sendJson(out, 413, Json.error("body_too_large"), responseStarted, false);
                        return;
                    }
                    if (parsedLength < 0L) {
                        sendJson(out, 400, Json.error("invalid_content_length"),
                                responseStarted, false);
                        return;
                    }
                    if (parsedLength > maxBodyForRoute) {
                        sendJson(out, 413, Json.error("body_too_large"), responseStarted, false);
                        return;
                    }
                    contentLength = (int) parsedLength;
                }

                byte[] bodyBytes = new byte[contentLength];
                if (contentLength > 0) {
                    long bodyDeadline = Math.min(totalDeadline,
                            SystemClock.elapsedRealtime() + BODY_TIMEOUT_MS);
                    int read = 0;
                    while (read < contentLength) {
                        updateSoTimeout(client, bodyDeadline);
                        int n = in.read(bodyBytes, read, contentLength - read);
                        if (n < 0) {
                            break;
                        }
                        read += n;
                    }
                    if (read < contentLength) {
                        sendJson(out, 400, Json.error("incomplete_body"), responseStarted, false);
                        return;
                    }
                }

                // 8. Parse JSON object if contentLength > 0
                JSONObject body = new JSONObject();
                if (contentLength > 0) {
                    String text = new String(bodyBytes, StandardCharsets.UTF_8).trim();
                    if (!text.startsWith("{")) {
                        sendJson(out, 400, Json.error("invalid_json"), responseStarted, false);
                        return;
                    }
                    try {
                        body = new JSONObject(text);
                    } catch (JSONException e) {
                        sendJson(out, 400, Json.error("invalid_json"), responseStarted, false);
                        return;
                    }
                }

                // 9. Execute route within total request deadline & request scope
                updateSoTimeout(client, totalDeadline);
                boolean keepAlive = shouldKeepAlive(isHttp11, headers, reqCount);
                boolean continueLoop;
                DroidAccessibilityService.beginRequestScope();
                try {
                    continueLoop = route(method, path, uri, headers, body, out,
                            keepAlive, responseStarted);
                } finally {
                    DroidAccessibilityService.endRequestScope();
                }
                if (!continueLoop) {
                    return;
                }
            }
        } catch (SocketTimeoutException timeout) {
            trySendError(out, 408, "request_timeout", responseStarted);
        } catch (Throwable t) {
            Log.w(TAG, "request handling failed", t);
            trySendError(out, 500, "internal_error", responseStarted);
        }
    }

    private void trySendError(OutputStream out, int code, String errorCode,
                              boolean[] responseStarted) {
        if (out == null || (responseStarted != null && responseStarted[0])) {
            return;
        }
        try {
            sendJson(out, code, Json.error(errorCode), responseStarted, false);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isSingletonHeader(String name) {
        return "host".equals(name)
                || "content-length".equals(name)
                || "transfer-encoding".equals(name)
                || "x-droidhand-token".equals(name)
                || "x-droidhand-vscreen".equals(name)
                || "x-droidhand-lease".equals(name);
    }

    private static boolean hasSecFetchHeader(Map<String, String> headers) {
        for (String key : headers.keySet()) {
            if (key.startsWith("sec-fetch-")) {
                return true;
            }
        }
        return false;
    }

    private boolean isAllowedHost(String host) {
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if ("127.0.0.1".equals(normalized)) {
            return true;
        }
        int boundPort = port;
        return boundPort > 0 && ("127.0.0.1:" + boundPort).equals(normalized);
    }

    private static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private boolean route(String method, String path, Uri uri, Map<String, String> headers,
                          JSONObject body, OutputStream out, boolean keepAlive,
                          boolean[] responseStarted) throws Exception {
        try {
            if (isLeaseControlledWriteRoute(path)) {
                if (SafetyPolicy.isKillSwitchActive()) {
                    JSONObject err = Json.error("kill_switch_active");
                    return sendJson(out, statusForResponse(err), err, responseStarted, keepAlive);
                }
                JSONObject leaseErr = SafetyPolicy.checkControlLease(
                        context, readLeaseToken(headers, body, uri));
                if (leaseErr != null) {
                    return sendJson(out, statusForResponse(leaseErr), leaseErr,
                            responseStarted, keepAlive);
                }
            }
            JSONObject res;
            switch (path) {
                case "/health":
                    res = health();
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/apps":
                    res = appList(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/app/launch":
                    res = appLaunch(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/app/shortcuts":
                    res = appShortcuts(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/app/shortcut":
                    res = appShortcutLaunch(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/intent/start":
                    res = intentStart(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/intent/share":
                    res = intentShare(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/tree":
                    res = screenTree(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/current":
                    res = screenCurrent(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/find":
                    res = screenFind(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/wait":
                    res = screenWait(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/shot":
                    return screenShot(uri, headers, out, keepAlive, responseStarted);
                case "/screen/tap":
                    res = screenTap(uri, body, false);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/longpress":
                    res = screenTap(uri, body, true);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/input":
                    res = screenInput(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/blind_input":
                    res = screenBlindInput(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/swipe":
                    res = screenSwipe(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/scroll":
                    res = screenScroll(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/pinch":
                    res = screenPinch(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/drag":
                    res = screenDrag(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/key":
                    res = screenKey(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/screen/batch":
                    res = screenBatch(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/clipboard":
                    res = clipboardSet(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/kill_switch":
                    res = killSwitch(method, uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/notifications":
                    res = notificationsList(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/notifications/wait":
                    res = notificationsWait(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/notifications/reply":
                    res = notificationsReply(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/create":
                    res = vscreenCreate(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/status":
                    res = vscreenStatus(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/register":
                    res = vscreenRegister(body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/destroy":
                    res = vscreenDestroy();
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/clear":
                    res = vscreenClear(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/slots":
                    res = vscreenSlots();
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/slot/create":
                    res = vscreenSlotCreate(body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/slot/destroy":
                    res = vscreenSlotDestroy(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/vscreen/slot/idle":
                    res = vscreenSlotIdle(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/ime/status":
                    res = imeStatus();
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/ime/restore":
                    res = imeRestore();
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/policy":
                    res = policyStatus();
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/lease/status":
                    res = SafetyPolicy.leaseStatusJson(context);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/lease/acquire":
                    res = leaseAcquire(uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                case "/lease/release":
                    res = leaseRelease(headers, uri, body);
                    return sendJson(out, statusForResponse(res), res, responseStarted, keepAlive);
                default:
                    sendNotFound(out, path, responseStarted, false);
                    return false;
            }
        } catch (InvalidParameterException invalid) {
            JSONObject error = Json.error("invalid_parameter");
            error.put("parameter", invalid.parameter);
            sendJson(out, 400, error, responseStarted, false);
            return false;
        }
    }

    private static void sendNotFound(OutputStream out, String path,
                                     boolean[] responseStarted, boolean keepAlive) throws Exception {
        JSONObject error = Json.error("not_found");
        error.put("path", path);
        error.put("routes", new JSONArray()
                .put("GET /health")
                .put("GET /apps")
                .put("POST /app/launch")
                .put("GET /app/shortcuts")
                .put("POST /app/shortcut")
                .put("POST /intent/start")
                .put("POST /intent/share")
                .put("GET /screen/tree")
                .put("GET /screen/current")
                .put("GET /screen/find")
                .put("GET|POST /screen/wait")
                .put("GET /screen/shot")
                .put("POST /screen/tap")
                .put("POST /screen/longpress")
                .put("POST /screen/input")
                .put("POST /screen/blind_input")
                .put("POST /screen/swipe")
                .put("POST /screen/scroll")
                .put("POST /screen/pinch")
                .put("POST /screen/drag")
                .put("POST /screen/key")
                .put("POST /screen/batch")
                .put("POST /clipboard")
                .put("GET|POST /kill_switch")
                .put("GET /notifications")
                .put("GET /notifications/wait")
                .put("POST /notifications/reply")
                .put("POST /vscreen/create")
                .put("GET /vscreen/status")
                .put("POST /vscreen/register")
                .put("POST /vscreen/destroy")
                .put("POST /vscreen/clear")
                .put("GET /vscreen/slots")
                .put("POST /vscreen/slot/create")
                .put("POST /vscreen/slot/destroy")
                .put("POST /vscreen/slot/idle")
                .put("GET /ime/status")
                .put("POST /ime/restore")
                .put("GET /policy")
                .put("GET /lease/status")
                .put("POST /lease/acquire")
                .put("POST /lease/release"));
        sendJson(out, 404, error, responseStarted, keepAlive);
    }

    static int statusForResponse(JSONObject res) {
        if (res == null) {
            return 500;
        }
        if (res.optBoolean("ok", false)) {
            return 200;
        }
        String err = res.optString("error", "");
        switch (err) {
            case "bad_request":
            case "missing_host":
            case "duplicate_header":
            case "invalid_content_length":
            case "incomplete_body":
            case "invalid_json":
            case "invalid_parameter":
            case "missing_query":
            case "missing_text":
            case "missing_key":
            case "missing_target":
            case "missing_steps":
            case "missing_op":
            case "missing_package":
            case "missing_shortcut_id":
            case "missing_file":
            case "missing_wait_condition":
            case "empty_reply_text":
            case "invalid_coordinates":
            case "invalid_port":
            case "invalid_token":
            case "invalid_display":
            case "invalid_package":
            case "invalid_component":
            case "invalid_mime":
            case "invalid_ref":
            case "invalid_step":
            case "too_many_steps":
            case "self_port_forbidden":
                return 400;
            case "unauthorized":
                return 401;
            case "origin_forbidden":
            case "browser_request_forbidden":
            case "invalid_host":
            case "protected_package_blocked":
            case "uri_scheme_forbidden":
            case "action_forbidden":
            case "shortcut_blocked":
            case "shortcut_launch_forbidden":
            case "forbidden_path":
            case "forbidden_symlink":
            case "redacted_notification_blocked":
            case "kill_switch_unlock_forbidden":
            case "vscreen_app_not_allowed":
            case "main_display_input_forbidden":
                return 403;
            case "not_found":
            case "display_not_found":
            case "notification_not_found":
            case "file_not_found":
            case "shortcut_not_found":
            case "activity_not_found":
            case "ref_not_found":
                return 404;
            case "method_not_allowed":
                return 405;
            case "request_timeout":
            case "a11y_timeout":
                return 408;
            case "stale_element_ref":
            case "no_cached_snapshot":
            case "foreground_package_changed":
            case "slot_limit_reached":
            case "app_active_on_main_display":
            case "relaunch_approval_required":
            case "launched_on_wrong_display":
            case "control_lease_required":
            case "control_lease_expired":
            case "control_lease_revoked":
            case "control_lease_mismatch":
                return 409;
            case "notification_expired":
                return 410;
            case "body_too_large":
            case "clipboard_too_large":
            case "file_too_large":
                return 413;
            case "kill_switch_active":
                return 423;
            case "confirmation_required":
                return 428;
            case "headers_too_large":
                return 431;
            case "internal_error":
                return 500;
            case "transfer_encoding_unsupported":
                return 501;
            case "server_busy":
            case "screenshot_busy":
            case "accessibility_service_not_connected":
            case "vscreen_core_required":
            case "a11y_busy":
            case "safety_check_failed":
                return 503;
            default:
                return 200;
        }
    }

    /** 查询/读屏/截图用 GET，动作/剪贴板/虚拟屏管理用 POST；未知路径返回 null。 */
    private static String requiredMethod(String path) {
        switch (path) {
            case "/health":
            case "/apps":
            case "/app/shortcuts":
            case "/screen/tree":
            case "/screen/current":
            case "/screen/find":
            case "/screen/shot":
            case "/notifications":
            case "/notifications/wait":
            case "/vscreen/status":
            case "/vscreen/slots":
            case "/ime/status":
            case "/policy":
            case "/lease/status":
                return "GET";
            case "/screen/wait":
            case "/kill_switch":
                return "GET_OR_POST";
            case "/app/launch":
            case "/app/shortcut":
            case "/intent/start":
            case "/intent/share":
            case "/screen/tap":
            case "/screen/longpress":
            case "/screen/input":
            case "/screen/blind_input":
            case "/screen/swipe":
            case "/screen/scroll":
            case "/screen/pinch":
            case "/screen/drag":
            case "/screen/key":
            case "/screen/batch":
            case "/clipboard":
            case "/notifications/reply":
            case "/vscreen/create":
            case "/vscreen/register":
            case "/vscreen/destroy":
            case "/vscreen/clear":
            case "/vscreen/slot/create":
            case "/vscreen/slot/destroy":
            case "/vscreen/slot/idle":
            case "/ime/restore":
            case "/lease/acquire":
            case "/lease/release":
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
        result.put("kill_switch", SafetyPolicy.isKillSwitchActive());
        result.put("vscreen_allowlist_mode", ProtectedPackages.isVscreenAllowlistMode(context));
        result.put("auto_approve_relaunch", SafetyPolicy.isAutoApproveRelaunch(context));
        result.put("control_lease_required", SafetyPolicy.isControlLeaseRequired(context));
        result.put("control_lease_active",
                SafetyPolicy.leaseStatusJson(context).optBoolean("active", false));
        result.put("ime_connected", DroidHandImeService.isConnected());
        result.put("notifications_connected", DroidNotificationListener.isConnected());
        result.put("port", port);
        result.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        result.put("sdk", Build.VERSION.SDK_INT);
        result.put("screen", screenSize(context));
        result.put("token_required", !token.isEmpty());
        result.put("time", System.currentTimeMillis());
        return result;
    }

    private JSONObject appList(Uri uri, JSONObject body) throws JSONException {
        boolean forceRefresh = boolParam(body, uri, "refresh", false);
        List<AppIndex.Entry> entries = forceRefresh
                ? AppIndex.refresh(context)
                : AppIndex.getCached(context);
        String query = param(body, uri, "q").toLowerCase(Locale.ROOT);
        boolean launchableOnly = boolParam(body, uri, "launchable", false);
        JSONArray filtered = new JSONArray();
        for (AppIndex.Entry entry : entries) {
            if (entry == null) {
                continue;
            }
            if (launchableOnly && !entry.launchable) {
                continue;
            }
            if (!query.isEmpty()) {
                String label = entry.label == null ? "" : entry.label.toLowerCase(Locale.ROOT);
                String pkg = entry.packageName == null
                        ? "" : entry.packageName.toLowerCase(Locale.ROOT);
                if (!label.contains(query) && !pkg.contains(query)) {
                    continue;
                }
            }
            filtered.put(entry.toJson());
        }
        JSONObject result = Json.ok();
        result.put("count", filtered.length());
        result.put("apps", filtered);
        return result;
    }

    private JSONObject appLaunch(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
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
        if (ProtectedPackages.isBlockedOrProtected(context, query)) {
            return blockedPackageError(query);
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean multipleTask = boolParam(body, uri, "multiple_task", false);
        boolean forceRelaunch = boolParam(body, uri, "force_relaunch", false);
        boolean allowMainConflict = boolParam(body, uri, "allow_main_conflict", false);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject resolved = service.resolveLaunch(query);
        String resolvedPkg = resolved.optBoolean("ok") ? resolved.optString("package", "") : "";
        if (!resolvedPkg.isEmpty() && ProtectedPackages.isBlockedOrProtected(context, resolvedPkg)) {
            return blockedPackageError(resolvedPkg);
        }
        if (!resolved.optBoolean("ok")
                && "protected_package_blocked".equals(resolved.optString("error"))) {
            return resolved;
        }

        String l2Target = !resolvedPkg.isEmpty() ? (resolvedPkg + " " + query) : query;
        JSONObject l2Gate = checkL2Gate(service, display, "launch", l2Target, null,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject result;
        if (display > 0) {
            if (!resolved.optBoolean("ok")) {
                result = resolved;
            } else {
                String component = resolved.optString("component", "");
                String targetPkg = resolvedPkg;
                if (!component.isEmpty()) {
                    ComponentName cn = ComponentName.unflattenFromString(component);
                    String compPkg = cn != null ? cn.getPackageName() : "";
                    if (ProtectedPackages.isBlockedOrProtected(context, compPkg)) {
                        return blockedPackageError(compPkg);
                    }
                    if (!compPkg.isEmpty()) {
                        targetPkg = compPkg;
                    }
                }
                if (!targetPkg.isEmpty() && !ProtectedPackages.isVscreenAppAllowed(context, targetPkg)) {
                    return vscreenAppNotAllowedError(targetPkg);
                }
                if (!targetPkg.isEmpty() && !allowMainConflict
                        && service.isPackageOnMainDisplay(targetPkg)) {
                    if (!forceRelaunch) {
                        return mainDisplayConflictError(targetPkg, display, false);
                    }
                    if (!SafetyPolicy.isAutoApproveRelaunch(context)) {
                        return mainDisplayConflictError(targetPkg, display, true);
                    }
                }
                if (component.isEmpty()) {
                    JSONObject error = Json.error("app_not_launchable");
                    error.put("package", resolvedPkg);
                    error.put("label", resolved.optString("label"));
                    result = error;
                } else {
                    boolean effectiveForceRelaunch = forceRelaunch
                            && SafetyPolicy.isAutoApproveRelaunch(context);
                    JSONObject launched = VscreenManager.launch(
                            context, display, component, multipleTask,
                            effectiveForceRelaunch, allowMainConflict);
                    if (!launched.optBoolean("ok")) {
                        if ("app_active_on_main_display".equals(launched.optString("error"))
                                && forceRelaunch && !effectiveForceRelaunch) {
                            launched.put("error", "relaunch_approval_required");
                            launched.put("hint", "目标应用正在主屏前台运行，当前未开启「主屏冲突自动重启授权」；请让用户在 DroidHand 主界面授权，或先在主屏切走该应用");
                        }
                        launched.put("package", resolvedPkg);
                        launched.put("label", resolved.optString("label"));
                        launched.put("display", display);
                        result = launched;
                    } else {
                        result = Json.ok();
                        result.put("package", resolvedPkg);
                        result.put("label", resolved.optString("label"));
                        result.put("component", component);
                        result.put("display", display);
                        if (launched.optBoolean("restarted", false)) {
                            result.put("restarted", true);
                        }
                        result.put("core", launched);
                    }
                }
            }
        } else {
            result = service.launchApp(query);
        }

        sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (result.optBoolean("ok", false) && waitMs <= 0 && wantsObserve(observeMode)) {
            service.waitForActivityTransition(
                    display, result.optString("package", resolvedPkg), prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    private JSONObject appShortcuts(Uri uri, JSONObject body) throws JSONException {
        String pkg = param(body, uri, "package");
        if (pkg.isEmpty()) {
            pkg = param(body, uri, "q");
        }
        return IntentLauncher.getShortcuts(context, pkg);
    }

    private JSONObject appShortcutLaunch(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        String pkg = param(body, uri, "package").trim();
        String id = param(body, uri, "id").trim();
        if (id.isEmpty()) {
            id = param(body, uri, "shortcut_id").trim();
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (display > 0 && !pkg.isEmpty()) {
            if (!ProtectedPackages.isVscreenAppAllowed(context, pkg)) {
                return vscreenAppNotAllowedError(pkg);
            }
            boolean allowMainConflict = boolParam(body, uri, "allow_main_conflict", false);
            if (!allowMainConflict && service != null && service.isPackageOnMainDisplay(pkg)) {
                return mainDisplayConflictError(pkg, display, false);
            }
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject l2Gate = checkL2Gate(service, display, "shortcut",
                pkg + " " + id, null, policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject result = IntentLauncher.launchShortcut(context, pkg, id, display);
        sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (service != null && result.optBoolean("ok", false)
                && waitMs <= 0 && wantsObserve(observeMode)) {
            service.waitForActivityTransition(
                    display, result.optString("package", pkg), prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    private JSONObject intentStart(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        String targetDesc = (param(body, uri, "uri") + " " + param(body, uri, "alias") + " "
                + param(body, uri, "action") + " " + param(body, uri, "package") + " "
                + param(body, uri, "component")).trim();
        JSONObject l2Gate = checkL2Gate(service, display, "open", targetDesc, null,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject effectiveBody = body != null ? new JSONObject(body.toString()) : new JSONObject();
        if (!effectiveBody.has("display") && display > 0) {
            effectiveBody.put("display", display);
        }
        JSONObject result = IntentLauncher.startIntent(context, service, effectiveBody);
        sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (service != null && result.optBoolean("ok", false)
                && waitMs <= 0 && wantsObserve(observeMode)) {
            String expectedPkg = result.optString("package", param(body, uri, "package").trim());
            service.waitForActivityTransition(
                    display, expectedPkg, prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    private JSONObject intentShare(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        String targetDesc = (param(body, uri, "package") + " "
                + param(body, uri, "filename") + " "
                + param(body, uri, "file_path")).trim();
        JSONObject l2Gate = checkL2Gate(service, display, "share", targetDesc, null,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject effectiveBody = body != null ? new JSONObject(body.toString()) : new JSONObject();
        if (!effectiveBody.has("display") && display > 0) {
            effectiveBody.put("display", display);
        }
        JSONObject result = IntentLauncher.shareFile(context, service, effectiveBody);
        sleepWait(result, waitMs);
        boolean transitionSettled = false;
        if (service != null && result.optBoolean("ok", false)
                && waitMs <= 0 && wantsObserve(observeMode)) {
            String expectedPkg = result.optString("package", param(body, uri, "package").trim());
            service.waitForActivityTransition(
                    display, expectedPkg, prePkg, preFrameSeq, 1500L);
            transitionSettled = true;
        }
        return attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, transitionSettled);
    }

    private static JSONObject blockedPackageError(String pkg) throws JSONException {
        JSONObject error = Json.error("protected_package_blocked");
        if (pkg != null && !pkg.isEmpty()) {
            error.put("package", pkg);
        }
        error.put("hint", "目标应用属于受保护/宿主屏蔽列表，禁止自动拉起或操控");
        return error;
    }

    private JSONObject vscreenAppNotAllowedError(String pkg) throws JSONException {
        JSONObject error = Json.error("vscreen_app_not_allowed");
        if (pkg != null && !pkg.isEmpty()) {
            error.put("package", pkg);
        }
        error.put("allowlist_mode", ProtectedPackages.isVscreenAllowlistMode(context));
        error.put("hint", "目标应用不在虚拟屏白名单内（或已被用户加入黑名单），请在 DroidHand 主界面调整应用管控策略");
        return error;
    }

    private static JSONObject mainDisplayConflictError(String pkg, int display,
                                                       boolean needApproval) throws JSONException {
        JSONObject err = Json.error(needApproval
                ? "relaunch_approval_required" : "app_active_on_main_display");
        if (pkg != null && !pkg.isEmpty()) {
            err.put("package", pkg);
        }
        err.put("display", display);
        err.put("active_on_display", 0);
        err.put("hint", needApproval
                ? "目标应用正在主屏前台运行，当前未开启「主屏冲突自动重启授权」；请让用户在 DroidHand 主界面授权，或先在主屏切走该应用"
                : "目标应用正在主屏前台运行，已拦截以防抢走用户窗口；请先在主屏切走该应用，或在用户授权后传 force_relaunch=true");
        return err;
    }

    private JSONObject checkDisplayMismatch(int display) throws JSONException {
        if (display <= 0) {
            return null;
        }
        JSONObject meta = VscreenManager.meta(context);
        if (meta == null) {
            return null;
        }
        if (VscreenManager.isRegisteredDisplay(context, display)) {
            return null;
        }
        int registeredDisplay = meta.optInt("display_id", 0);
        Set<Integer> registeredSet = VscreenManager.registeredDisplays(context);
        JSONArray registeredArr = new JSONArray();
        for (Integer id : registeredSet) {
            if (id != null && id > 0) {
                registeredArr.put(id);
            }
        }
        JSONObject err = Json.error("display_mismatch");
        err.put("display", display);
        err.put("registered_display", registeredDisplay);
        err.put("registered_displays", registeredArr);
        err.put("hint", "请求 display=" + display + " 与当前注册虚拟屏不一致");
        return err;
    }

    private JSONObject screenTree(Uri uri, JSONObject body) throws Exception {
        int limit = intParam(body, uri, "limit", 400, 0, Integer.MAX_VALUE);
        int depth = intParam(body, uri, "depth", 60, 0, Integer.MAX_VALUE);
        String packageFilter = param(body, uri, "package");
        boolean raw = boolParam(body, uri, "raw", false);
        boolean textOnly = boolParam(body, uri, "text_only", false);
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean norm = boolParam(body, uri, "norm", false);
        boolean actionable = boolParam(body, uri, "actionable", false);
        boolean brief = boolParam(body, uri, "brief", false);
        boolean compact = boolParam(body, uri, "compact", false);
        boolean important = boolParam(body, uri, "important", false);
        long diffFrom = longParam(body, uri, "diff_from", 0L);

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long started = SystemClock.elapsedRealtime();
        JSONObject result = service.dumpTree(
                limit, depth, packageFilter, raw, display, textOnly,
                norm, actionable, brief, compact, important, diffFrom);
        result.put("took_ms", SystemClock.elapsedRealtime() - started);
        return result;
    }

    private JSONObject screenCurrent(Uri uri, JSONObject body) throws Exception {
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        return service.currentWindow(display);
    }

    private JSONObject screenFind(Uri uri, JSONObject body) throws Exception {
        String query = param(body, uri, "text");
        if (query.isEmpty()) {
            query = param(body, uri, "desc");
        }
        boolean exact = boolParam(body, uri, "exact", false);
        int limit = intParam(body, uri, "limit", 20, 0, Integer.MAX_VALUE);
        String packageFilter = param(body, uri, "package");
        boolean raw = boolParam(body, uri, "raw", false);
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        return service.find(query, exact, limit, packageFilter, raw, display);
    }

    private JSONObject screenWait(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        String text = param(body, uri, "text");
        String desc = param(body, uri, "desc");
        boolean gone = boolParam(body, uri, "gone", false);
        String pkg = param(body, uri, "package");
        boolean stable = boolParam(body, uri, "stable", false);
        long stableMs = longParam(body, uri, "stable_ms", 400L);
        String anyPattern = param(body, uri, "any");
        boolean exact = boolParam(body, uri, "exact", false);
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        long timeoutMs = longParam(body, uri, "timeout_ms", 10000L);
        String observeMode = readObserveMode(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        JSONObject result = service.waitForCondition(
                text, desc, gone, pkg, stable, stableMs, anyPattern, exact, display, timeoutMs);
        return attachObserve(service, display, observeMode, norm, result, false, preRev, prePkg);
    }

    private JSONObject screenTap(Uri uri, JSONObject body, boolean longPress) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        String actionName = longPress ? "longpress" : "tap";
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        int waitMs = readWaitMs(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);
        String observeMode = readObserveMode(body, uri);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();
        String ref = param(body, uri, "ref").trim();
        long expectedRev = longParam(body, uri, "rev", 0L);
        String expectedSig = param(body, uri, "sig").trim();
        String expectedPkg = param(body, uri, "expected_package").trim();
        String anchor = param(body, uri, "anchor").trim().toLowerCase(Locale.ROOT);
        if (!DroidAccessibilityService.isValidAnchor(anchor)) {
            throw new InvalidParameterException("anchor");
        }

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);

        int[] screenDims = WindowCollector.screenSize(context, display);
        boolean hasRef = !ref.isEmpty();
        boolean hasCoordinates = !hasRef && (body.has("x") || uri.getQueryParameter("x") != null);

        int x = -1;
        int y = -1;
        Rect targetBounds = null;
        String targetDesc = "";
        SnapshotCache.SnapshotEntry resolvedEntry = null;
        String textQuery = "";
        String descQuery = "";
        String query = "";
        boolean exact = false;
        int index = 0;
        String packageFilter = param(body, uri, "package");
        boolean raw = boolParam(body, uri, "raw", false);

        if (hasRef) {
            SnapshotCache.ResolvedRef resolved =
                    service.resolveElementRef(display, ref, expectedRev, expectedSig);
            if (!resolved.ok) {
                JSONObject err = resolved.toErrorJson();
                String obsMode = "stale_element_ref".equals(resolved.error) && "none".equals(observeMode)
                        ? "auto" : observeMode;
                return attachObserve(service, display, obsMode, norm, err, false, preRev, prePkg);
            }
            if (resolved.entry.password) {
                return Json.error("password_field_refused");
            }
            resolvedEntry = resolved.entry;
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
            int[] pt = DroidAccessibilityService.resolveAnchorPoint(
                    resolved.entry.bounds, anchor, screenDims[0], screenDims[1]);
            x = pt[0];
            y = pt[1];
            targetBounds = resolved.entry.bounds;
            targetDesc = resolved.entry.label;
            hasCoordinates = true;
        } else if (hasCoordinates) {
            x = resolveCoord(intParam(body, uri, "x", -1), norm, screenDims[0]);
            y = resolveCoord(intParam(body, uri, "y", -1), norm, screenDims[1]);
            if (x < 0 || y < 0) {
                return Json.error("invalid_coordinates");
            }
            if (expectedPkg.isEmpty() && expectedRev > 0L) {
                expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
            }
        } else {
            if (expectedPkg.isEmpty() && expectedRev > 0L) {
                expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
            }
            textQuery = param(body, uri, "text");
            descQuery = param(body, uri, "desc");
            query = !textQuery.isEmpty() ? textQuery : descQuery;
            if (query.isEmpty()) {
                return Json.error("missing_target");
            }
            exact = boolParam(body, uri, "exact", false);
            index = intParam(body, uri, "index", 0, 0, Integer.MAX_VALUE);
            targetDesc = query;
        }

        JSONObject result;
        if (hasCoordinates) {
            if (!expectedPkg.isEmpty()) {
                JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x, y);
                if (fgGuard != null) {
                    return fgGuard;
                }
            }
            JSONObject safety = service.checkActionSafety(display, x, y);
            if (safety != null) {
                return safety;
            }
            JSONObject pwdSafety = service.checkPasswordSafety(display, x, y, packageFilter, raw);
            if (pwdSafety != null) {
                return pwdSafety;
            }
            if (!hasRef && ("safe".equals(policy) || dryRun)) {
                DroidAccessibilityService.TargetInfo info =
                        service.resolveTargetAt(display, x, y, null);
                if (info != null) {
                    targetDesc = info.label;
                    targetBounds = info.bounds;
                }
                if (targetBounds == null) {
                    targetBounds = new Rect(Math.max(0, x - 24), Math.max(0, y - 24),
                            x + 24, y + 24);
                }
            }
            JSONObject l2Gate = checkL2Gate(service, display, actionName, targetDesc, targetBounds,
                    policy, dryRun, confirmToken);
            if (l2Gate != null) {
                return l2Gate;
            }
            long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                    ? VscreenManager.currentFrameSeq(context, display) : 0L;
            result = null;
            if ("a11y".equals(anchor) && resolvedEntry != null) {
                result = service.clickElementByRefA11y(display, resolvedEntry, longPress);
            }
            if (result == null) {
                if (display > 0) {
                    JSONObject payload = new JSONObject();
                    payload.put("action", actionName);
                    payload.put("x", x);
                    payload.put("y", y);
                    result = VscreenManager.input(context, display, payload);
                    result.put("display", display);
                } else {
                    result = service.tap(x, y, longPress);
                }
            }
            if (hasRef && result.optBoolean("ok", false)) {
                result.put("ref", ref);
                if (!result.has("center")) {
                    result.put("center", new JSONArray().put(x).put(y));
                }
                if (!anchor.isEmpty() && !"center".equals(anchor)) {
                    result.put("anchor", anchor);
                }
            }
            sleepWait(result, waitMs);
            return attachObserve(service, display, observeMode, norm, result,
                    true, preRev, prePkg, false, preFrameSeq);
        } else {
            if (!expectedPkg.isEmpty()) {
                JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, -1, -1);
                if (fgGuard != null) {
                    return fgGuard;
                }
            }
            JSONObject safety = service.checkActionSafety(display, -1, -1);
            if (safety != null) {
                return safety;
            }
            DroidAccessibilityService.TargetInfo target = service.resolveTargetByText(
                    display, textQuery, descQuery, exact, index, packageFilter, raw);
            if (target != null && target.errorJson != null) {
                if ("protected_package_blocked".equals(target.error)) {
                    return target.errorJson;
                }
                return attachObserve(service, display, observeMode, norm, target.errorJson,
                        false, preRev, prePkg);
            }
            if (target != null && target.password) {
                return Json.error("password_field_refused");
            }
            String l2Label = (target != null && target.found && !target.label.isEmpty())
                    ? target.label : query;
            Rect l2Bounds = (target != null && target.found) ? target.bounds : null;
            JSONObject l2Gate = checkL2Gate(service, display, actionName, l2Label, l2Bounds,
                    policy, dryRun, confirmToken);
            if (l2Gate != null) {
                return l2Gate;
            }
            long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                    ? VscreenManager.currentFrameSeq(context, display) : 0L;
            result = service.tapByText(query, exact, index, longPress, packageFilter, raw, display);
            if (!result.optBoolean("ok") && display > 0
                    && "gesture_requires_core".equals(result.optString("error"))) {
                JSONArray center = result.optJSONArray("center");
                if (center != null && center.length() >= 2) {
                    int cx = center.optInt(0);
                    int cy = center.optInt(1);
                    JSONObject coordSafety = service.checkActionSafety(display, cx, cy);
                    if (coordSafety != null) {
                        return coordSafety;
                    }
                    JSONObject coordPwd = service.checkPasswordSafety(
                            display, cx, cy, packageFilter, raw);
                    if (coordPwd != null) {
                        return coordPwd;
                    }
                    JSONObject payload = new JSONObject();
                    payload.put("action", actionName);
                    payload.put("x", cx);
                    payload.put("y", cy);
                    JSONObject core = VscreenManager.input(context, display, payload);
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
            sleepWait(result, waitMs);
            return attachObserve(service, display, observeMode, norm, result,
                    true, preRev, prePkg, false, preFrameSeq);
        }
    }

    private JSONObject screenInput(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (!(body.has("text") || uri.getQueryParameter("text") != null)) {
            return Json.error("missing_text");
        }
        String text = param(body, uri, "text");
        String ref = param(body, uri, "ref").trim();
        boolean norm = boolParam(body, uri, "norm", false);
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        int waitMs = readWaitMs(body, uri);
        String packageFilter = param(body, uri, "package");
        boolean raw = boolParam(body, uri, "raw", false);
        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        TargetCoords target = resolveInputCoords(uri, body, service, display, ref, norm, preRev, prePkg);
        if (target.error != null) {
            return target.error;
        }
        int x = target.x;
        int y = target.y;
        boolean hasCoordinates = x >= 0 && y >= 0;
        boolean tapWanted = hasCoordinates && boolParam(body, uri, "tap", true);
        String expectedPkg = param(body, uri, "expected_package").trim();
        if (expectedPkg.isEmpty() && !target.expectedPackage.isEmpty()) {
            expectedPkg = target.expectedPackage;
        }
        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(
                    display, expectedPkg, hasCoordinates ? x : -1, hasCoordinates ? y : -1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        if (hasCoordinates) {
            JSONObject pwSafety = service.checkPasswordSafety(display, x, y, packageFilter, raw);
            if (pwSafety != null) {
                if (!pwSafety.has("display")) {
                    pwSafety.put("display", display);
                }
                if ("password_field_refused".equals(pwSafety.optString("error"))
                        && !pwSafety.has("stage")) {
                    pwSafety.put("stage", "pre_tap");
                }
                return pwSafety;
            }
        }
        JSONObject safety = service.checkActionSafety(
                display, hasCoordinates ? x : -1, hasCoordinates ? y : -1);
        if (safety != null) {
            return safety;
        }
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();
        Rect targetBounds = target.bounds;
        String targetDesc = target.desc;
        if (hasCoordinates && ref.isEmpty() && ("safe".equals(policy) || dryRun)) {
            DroidAccessibilityService.TargetInfo info = service.resolveTargetAt(display, x, y, null);
            if (info != null) {
                targetDesc = info.label;
                targetBounds = info.bounds;
            }
        }
        JSONObject l2Gate = checkL2Gate(service, display, "input",
                targetDesc.isEmpty() ? text : (targetDesc + " " + text),
                targetBounds, policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        boolean clear = boolParam(body, uri, "clear", false);
        boolean submit = boolParam(body, uri, "submit", false);
        // 虚拟屏(display > 0)默认不切全局 IME（防止抢占用户主屏键盘），除非显式传 ime_lease=true。
        boolean imeLease = boolParam(body, uri, "ime_lease", display == 0);
        boolean restoreClipboard = boolParam(body, uri, "restore_clipboard", true);
        String observeMode = readObserveMode(body, uri);

        JSONObject result;
        if (display > 0) {
            if (tapWanted) {
                JSONObject payload = new JSONObject();
                payload.put("action", "tap");
                payload.put("x", x);
                payload.put("y", y);
                JSONObject tapped = VscreenManager.input(context, display, payload);
                if (!tapped.optBoolean("ok")) {
                    tapped.put("stage", "tap");
                    tapped.put("display", display);
                    sleepWait(tapped, waitMs);
                    return attachObserve(service, display, observeMode, norm, tapped,
                            false, preRev, prePkg);
                }
                service.waitForFocus(350L);
            }
            result = service.inputText(text, x, y, false, packageFilter, raw, display,
                    clear, submit, imeLease, restoreClipboard);
        } else {
            result = service.inputText(text, x, y, tapWanted, packageFilter, raw, 0,
                    clear, submit, imeLease, restoreClipboard);
        }
        result.put("tapped", tapWanted);
        if (!ref.isEmpty() && result.optBoolean("ok", false)) {
            result.put("ref", ref);
        }
        sleepWait(result, waitMs);
        boolean imeSettled = result.optBoolean("post_commit_settled", false);
        return attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, imeSettled);
    }

    private static final class TargetCoords {
        final int x;
        final int y;
        final Rect bounds;
        final String desc;
        final String expectedPackage;
        final JSONObject error;

        TargetCoords(int x, int y, Rect bounds, String desc, String expectedPackage,
                     JSONObject error) {
            this.x = x;
            this.y = y;
            this.bounds = bounds;
            this.desc = desc == null ? "" : desc;
            this.expectedPackage = expectedPackage == null ? "" : expectedPackage;
            this.error = error;
        }
    }

    private TargetCoords resolveInputCoords(Uri uri, JSONObject body,
                                            DroidAccessibilityService service, int display,
                                            String ref, boolean norm, long preRev, String prePkg)
            throws Exception {
        long expectedRev = longParam(body, uri, "rev", 0L);
        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved = service.resolveElementRef(
                    display, ref, expectedRev, param(body, uri, "sig").trim());
            if (!resolved.ok) {
                String obsMode = "stale_element_ref".equals(resolved.error)
                        && "none".equals(readObserveMode(body, uri))
                        ? "auto" : readObserveMode(body, uri);
                return new TargetCoords(-1, -1, null, "", "",
                        attachObserve(service, display, obsMode, norm, resolved.toErrorJson(),
                                false, preRev, prePkg));
            }
            if (resolved.entry.password) {
                return new TargetCoords(-1, -1, null, "", "",
                        Json.error("password_field_refused"));
            }
            return new TargetCoords(resolved.entry.centerX, resolved.entry.centerY,
                    resolved.entry.bounds, resolved.entry.label, resolved.targetPackage(), null);
        }
        String revPkg = expectedRev > 0L ? SnapshotCache.packageForRev(display, expectedRev) : "";
        if (body.has("x") || uri.getQueryParameter("x") != null) {
            int[] screenDims = WindowCollector.screenSize(context, display);
            int x = resolveCoord(intParam(body, uri, "x", -1), norm, screenDims[0]);
            int y = resolveCoord(intParam(body, uri, "y", -1), norm, screenDims[1]);
            if (x < 0 || y < 0) {
                return new TargetCoords(-1, -1, null, "", "",
                        Json.error("invalid_coordinates"));
            }
            return new TargetCoords(x, y, null, "", revPkg, null);
        }
        return new TargetCoords(-1, -1, null, "", revPkg, null);
    }

    private JSONObject screenBlindInput(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        boolean hasText = body.has("text") || uri.getQueryParameter("text") != null;
        if (!hasText) {
            return Json.error("missing_text");
        }
        String text = param(body, uri, "text");
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        int waitMs = readWaitMs(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);
        String observeMode = readObserveMode(body, uri);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();
        String ref = param(body, uri, "ref").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);

        int x = -1;
        int y = -1;
        Rect targetBounds = null;
        String targetDesc = "";
        String expectedPkg = param(body, uri, "expected_package").trim();
        long expectedRev = longParam(body, uri, "rev", 0L);
        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved = service.resolveElementRef(
                    display, ref, expectedRev, param(body, uri, "sig").trim());
            if (!resolved.ok) {
                String obsMode = "stale_element_ref".equals(resolved.error)
                        && "none".equals(observeMode) ? "auto" : observeMode;
                return attachObserve(service, display, obsMode, norm, resolved.toErrorJson(),
                        false, preRev, prePkg);
            }
            if (resolved.entry.password) {
                return Json.error("password_field_refused");
            }
            x = resolved.entry.centerX;
            y = resolved.entry.centerY;
            targetBounds = resolved.entry.bounds;
            targetDesc = resolved.entry.label;
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
        } else {
            if (expectedPkg.isEmpty() && expectedRev > 0L) {
                expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
            }
            if (body.has("x") || uri.getQueryParameter("x") != null) {
                int[] screenDims = WindowCollector.screenSize(context, display);
                x = resolveCoord(intParam(body, uri, "x", -1), norm, screenDims[0]);
                y = resolveCoord(intParam(body, uri, "y", -1), norm, screenDims[1]);
                if (x < 0 || y < 0) {
                    return Json.error("invalid_coordinates");
                }
            }
        }
        boolean tapWanted = (x >= 0 && y >= 0) && boolParam(body, uri, "tap", true);
        boolean submit = boolParam(body, uri, "submit", false);
        boolean restoreClipboard = boolParam(body, uri, "restore_clipboard", true);

        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(
                    display, expectedPkg, (x >= 0 && y >= 0) ? x : -1, (x >= 0 && y >= 0) ? y : -1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject safety = service.checkActionSafety(
                display, tapWanted ? x : -1, tapWanted ? y : -1);
        if (safety != null) {
            return safety;
        }
        if (x >= 0 && y >= 0) {
            JSONObject pwSafety = service.checkPasswordSafety(display, x, y, "", false);
            if (pwSafety != null) {
                return pwSafety;
            }
            if (ref.isEmpty() && ("safe".equals(policy) || dryRun)) {
                DroidAccessibilityService.TargetInfo info = service.resolveTargetAt(display, x, y, null);
                if (info != null) {
                    targetDesc = info.label;
                    targetBounds = info.bounds;
                }
            }
        }

        JSONObject l2Gate = checkL2Gate(service, display, "blind_input",
                targetDesc.isEmpty() ? text : (targetDesc + " " + text),
                targetBounds, policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject result = service.blindInput(
                text, x, y, tapWanted, submit, restoreClipboard, display);
        if (!result.optBoolean("ok", false)
                && "priv_required".equals(result.optString("error"))) {
            return result;
        }
        sleepWait(result, waitMs);
        boolean imeSettled = result.optBoolean("post_commit_settled", false);
        return attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, imeSettled);
    }

    private JSONObject screenSwipe(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean norm = boolParam(body, uri, "norm", false);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        int[] screenDims = WindowCollector.screenSize(context, display);
        int x1 = resolveCoord(intParam(body, uri, "x1", -1), norm, screenDims[0]);
        int y1 = resolveCoord(intParam(body, uri, "y1", -1), norm, screenDims[1]);
        int x2 = resolveCoord(intParam(body, uri, "x2", -1), norm, screenDims[0]);
        int y2 = resolveCoord(intParam(body, uri, "y2", -1), norm, screenDims[1]);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            return Json.error("invalid_coordinates");
        }
        int duration = intParam(body, uri, "duration", 300, 0, Integer.MAX_VALUE);
        float curve = floatParam(body, uri, "curve", 0f);
        boolean hasCtrlPt = (body.has("cx") || uri.getQueryParameter("cx") != null)
                && (body.has("cy") || uri.getQueryParameter("cy") != null);
        float ctrlX = hasCtrlPt
                ? resolveCoord(intParam(body, uri, "cx", 0), norm, screenDims[0]) : 0f;
        float ctrlY = hasCtrlPt
                ? resolveCoord(intParam(body, uri, "cy", 0), norm, screenDims[1]) : 0f;

        String expectedPkg = param(body, uri, "expected_package").trim();
        long expectedRev = longParam(body, uri, "rev", 0L);
        if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }
        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x1, y1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject safety1 = service.checkActionSafety(display, x1, y1);
        if (safety1 != null) {
            return safety1;
        }
        JSONObject safety2 = service.checkActionSafety(display, x2, y2);
        if (safety2 != null) {
            return safety2;
        }
        Rect actionRect = new Rect(Math.min(x1, x2), Math.min(y1, y2),
                Math.max(x1, x2), Math.max(y1, y2));
        JSONObject l2Gate = checkL2Gate(service, display, "swipe", "", actionRect,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "swipe");
            payload.put("x1", x1);
            payload.put("y1", y1);
            payload.put("x2", x2);
            payload.put("y2", y2);
            payload.put("duration", duration);
            if (Math.abs(curve) > 0.01f) {
                payload.put("curve", curve);
            }
            if (hasCtrlPt) {
                payload.put("cx", ctrlX);
                payload.put("cy", ctrlY);
            }
            result = VscreenManager.input(context, display, payload);
            result.put("display", display);
        } else {
            result = service.swipe(x1, y1, x2, y2, duration, curve, hasCtrlPt, ctrlX, ctrlY);
        }
        sleepWait(result, waitMs);
        return attachObserve(service, display, observeMode, norm, result,
                true, preRev, prePkg, false, preFrameSeq);
    }

    private JSONObject screenScroll(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean norm = boolParam(body, uri, "norm", false);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        String rawDirection = param(body, uri, "direction").trim().toLowerCase(Locale.ROOT);
        if (!DroidAccessibilityService.isValidScrollDirection(rawDirection)) {
            throw new InvalidParameterException("direction");
        }
        String direction = rawDirection.isEmpty() ? "down" : rawDirection;
        float distance = floatParam(body, uri, "distance", 0.65f);
        int rawDuration = intParam(body, uri, "duration", 280, 0, Integer.MAX_VALUE);
        int duration = Math.max(80, Math.min(rawDuration, 2000));

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }

        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        String ref = param(body, uri, "ref").trim();
        String sig = param(body, uri, "sig").trim();
        long expectedRev = longParam(body, uri, "rev", 0L);
        String expectedPkg = param(body, uri, "expected_package").trim();
        SnapshotCache.SnapshotEntry refEntry = null;
        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved =
                    service.resolveElementRef(display, ref, expectedRev, sig);
            if (!resolved.ok) {
                String obsMode = "stale_element_ref".equals(resolved.error)
                        && "none".equals(observeMode) ? "auto" : observeMode;
                return attachObserve(service, display, obsMode, norm, resolved.toErrorJson(),
                        false, preRev, prePkg);
            }
            refEntry = resolved.entry;
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
        } else if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }

        int[] screenDims = WindowCollector.screenSize(context, display);
        boolean vertical = "down".equals(direction) || "up".equals(direction);
        SnapshotCache.SnapshotEntry container = SnapshotCache.findScrollContainer(
                display, refEntry, vertical, screenDims[0], screenDims[1]);
        Rect containerBounds = container != null
                ? container.bounds : (refEntry != null ? refEntry.bounds : null);
        int[] swipe = DroidAccessibilityService.computeScrollSwipe(
                containerBounds, direction, distance, screenDims[0], screenDims[1]);
        int x1 = swipe[0];
        int y1 = swipe[1];
        int x2 = swipe[2];
        int y2 = swipe[3];

        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x1, y1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject safety1 = service.checkActionSafety(display, x1, y1);
        if (safety1 != null) {
            return safety1;
        }
        JSONObject safety2 = service.checkActionSafety(display, x2, y2);
        if (safety2 != null) {
            return safety2;
        }

        Rect actionRect = new Rect(Math.min(x1, x2), Math.min(y1, y2),
                Math.max(x1, x2), Math.max(y1, y2));
        String targetDesc = container != null
                ? container.label : (refEntry != null ? refEntry.label : "");
        JSONObject l2Gate = checkL2Gate(service, display, "scroll", targetDesc, actionRect,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "swipe");
            payload.put("x1", x1);
            payload.put("y1", y1);
            payload.put("x2", x2);
            payload.put("y2", y2);
            payload.put("duration", duration);
            result = VscreenManager.input(context, display, payload);
            result.put("display", display);
        } else {
            result = service.swipe(x1, y1, x2, y2, duration, 0f, false, 0f, 0f);
        }
        if (result != null && result.optBoolean("ok", false)) {
            result.put("action", "scroll");
            result.put("direction", direction);
            if (refEntry != null) {
                result.put("ref", refEntry.ref);
            }
            if (container != null) {
                result.put("container_ref", container.ref);
            }
            result.put("container_bounds", new JSONArray()
                    .put(swipe[4]).put(swipe[5]).put(swipe[6]).put(swipe[7]));
            result.put("from", new JSONArray().put(x1).put(y1));
            result.put("to", new JSONArray().put(x2).put(y2));
        }
        sleepWait(result, waitMs);
        return attachObserve(service, display, observeMode, norm, result,
                true, preRev, prePkg, false, preFrameSeq);
    }

    private JSONObject screenPinch(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean norm = boolParam(body, uri, "norm", false);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        int[] screenDims = WindowCollector.screenSize(context, display);
        int rawCx = (body.has("cx") || uri.getQueryParameter("cx") != null)
                ? intParam(body, uri, "cx", -1)
                : (norm ? 500 : screenDims[0] / 2);
        int rawCy = (body.has("cy") || uri.getQueryParameter("cy") != null)
                ? intParam(body, uri, "cy", -1)
                : (norm ? 500 : screenDims[1] / 2);
        int cx = resolveCoord(rawCx, norm, screenDims[0]);
        int cy = resolveCoord(rawCy, norm, screenDims[1]);
        if (cx < 0 || cy < 0) {
            return Json.error("invalid_coordinates");
        }

        float scale = floatParam(body, uri, "scale", 0f);
        int startDist = intParam(body, uri, "start_dist", -1);
        int endDist = intParam(body, uri, "end_dist", -1);
        if (startDist <= 0 || endDist <= 0) {
            if (scale > 0f) {
                if (scale >= 1.0f) {
                    startDist = 100;
                    endDist = Math.min(800, Math.round(100f * scale));
                } else {
                    startDist = 300;
                    endDist = Math.max(20, Math.round(300f * scale));
                }
            } else {
                startDist = 120;
                endDist = 260;
            }
        }
        float angle = floatParam(body, uri, "angle", 0f);
        long duration = Math.max(80L, Math.min(longParam(body, uri, "duration", 300L), 3000L));

        String expectedPkg = param(body, uri, "expected_package").trim();
        long expectedRev = longParam(body, uri, "rev", 0L);
        if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }
        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, cx, cy);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject safety = service.checkActionSafety(display, cx, cy);
        if (safety != null) {
            return safety;
        }
        Rect actionRect = new Rect(Math.max(0, cx - 40), Math.max(0, cy - 40), cx + 40, cy + 40);
        JSONObject l2Gate = checkL2Gate(service, display, "pinch", "", actionRect,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);

        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "pinch");
            payload.put("cx", cx);
            payload.put("cy", cy);
            payload.put("start_dist", startDist);
            payload.put("end_dist", endDist);
            payload.put("angle", angle);
            payload.put("duration", duration);
            result = VscreenManager.input(context, display, payload);
            result.put("display", display);
        } else {
            result = service.pinch(cx, cy, startDist, endDist, angle, duration);
        }
        sleepWait(result, waitMs);
        return attachObserve(service, display, observeMode, norm, result, false, preRev, prePkg);
    }

    private JSONObject screenDrag(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean norm = boolParam(body, uri, "norm", false);
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        int[] screenDims = WindowCollector.screenSize(context, display);
        int x1 = resolveCoord(intParam(body, uri, "x1", -1), norm, screenDims[0]);
        int y1 = resolveCoord(intParam(body, uri, "y1", -1), norm, screenDims[1]);
        int x2 = resolveCoord(intParam(body, uri, "x2", -1), norm, screenDims[0]);
        int y2 = resolveCoord(intParam(body, uri, "y2", -1), norm, screenDims[1]);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            return Json.error("invalid_coordinates");
        }
        long holdStart = longParam(body, uri, "hold_start", 300L);
        long dwellEnd = longParam(body, uri, "dwell_end", 150L);
        long duration = longParam(body, uri, "duration", 500L);

        String expectedPkg = param(body, uri, "expected_package").trim();
        long expectedRev = longParam(body, uri, "rev", 0L);
        if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }
        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x1, y1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject safety1 = service.checkActionSafety(display, x1, y1);
        if (safety1 != null) {
            return safety1;
        }
        JSONObject safety2 = service.checkActionSafety(display, x2, y2);
        if (safety2 != null) {
            return safety2;
        }
        Rect actionRect = new Rect(Math.min(x1, x2), Math.min(y1, y2),
                Math.max(x1, x2), Math.max(y1, y2));
        JSONObject l2Gate = checkL2Gate(service, display, "drag", "", actionRect,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);

        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "drag");
            payload.put("x1", x1);
            payload.put("y1", y1);
            payload.put("x2", x2);
            payload.put("y2", y2);
            payload.put("hold_start", holdStart);
            payload.put("dwell_end", dwellEnd);
            payload.put("duration", duration);
            result = VscreenManager.input(context, display, payload);
            result.put("display", display);
        } else {
            result = service.drag(x1, y1, x2, y2, holdStart, dwellEnd, duration);
        }
        sleepWait(result, waitMs);
        return attachObserve(service, display, observeMode, norm, result, false, preRev, prePkg);
    }

    private JSONObject screenKey(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        String key = param(body, uri, "key");
        if (key.isEmpty()) {
            key = param(body, uri, "name");
        }
        if (key.isEmpty()) {
            return Json.error("missing_key");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        int meta = intParam(body, uri, "meta_state", intParam(body, uri, "meta", 0));
        int waitMs = readWaitMs(body, uri);
        String observeMode = readObserveMode(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);
        String policy = readPolicy(body, uri);
        boolean dryRun = boolParam(body, uri, "dry_run", false);
        String confirmToken = param(body, uri, "confirm_token").trim();

        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        if (!ProtectedPackages.isKeyAllowedOnProtected(key)) {
            JSONObject safety = service.checkActionSafety(display, -1, -1);
            if (safety != null) {
                return safety;
            }
        }
        JSONObject l2Gate = checkL2Gate(service, display, "key", key, null,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }
        long preRev = SnapshotCache.currentRev(display);
        String prePkg = currentSnapshotPackage(display);
        long preFrameSeq = (display > 0 && wantsObserve(observeMode) && waitMs <= 0)
                ? VscreenManager.currentFrameSeq(context, display) : 0L;

        JSONObject result;
        if (display > 0) {
            VscreenManager.touch(context);
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", key);
            if (meta != 0) {
                payload.put("meta_state", meta);
            }
            result = VscreenManager.input(context, display, payload);
            result.put("display", display);
        } else if (isGlobalAccessibilityKey(key) && meta == 0) {
            result = service.globalKey(key);
        } else {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", key);
            if (meta != 0) {
                payload.put("meta_state", meta);
            }
            JSONObject coreRes = VscreenManager.input(context, 0, payload);
            if (coreRes == null
                    || (!coreRes.optBoolean("ok", false)
                    && "core_unreachable".equals(coreRes.optString("error")))) {
                JSONObject err = Json.error("vscreen_core_required");
                err.put("key", key);
                err.put("display", 0);
                err.put("hint", "主屏非全局按键（如 enter/delete/tab/方向键/组合键）需要虚拟屏核心在线（VsCore）");
                result = err;
            } else {
                result = coreRes;
            }
        }
        sleepWait(result, waitMs);
        return attachObserve(service, display, observeMode, norm, result,
                false, preRev, prePkg, false, preFrameSeq);
    }

    private JSONObject screenBatch(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            return noService();
        }
        return BatchExecutor.executeBatch(context, service, body);
    }

    private boolean screenShot(Uri uri, Map<String, String> headers, OutputStream out,
                               boolean keepAlive, boolean[] responseStarted) throws Exception {
        JSONObject empty = new JSONObject();
        int display = intParam(empty, uri, "display", 0, 0, Integer.MAX_VALUE);
        int max = intParam(empty, uri, "max", 0, 0, Integer.MAX_VALUE);
        int rawQuality = intParam(empty, uri, "quality", 85, 1, 100);
        int quality = Math.max(30, Math.min(rawQuality, 100));
        String format = param(empty, uri, "format");
        boolean grid = boolParam(empty, uri, "grid", false);
        boolean som = boolParam(empty, uri, "som", false);
        boolean b64 = boolParam(empty, uri, "b64", false);
        String cropParam = param(empty, uri, "crop").trim();
        boolean normCrop = boolParam(empty, uri, "norm_crop", false);
        long sinceSeq = longParam(empty, uri, "since_seq", 0L);
        String ifNoneMatch = headers == null ? "" : headers.get("if-none-match");

        if (display > 0) {
            JSONObject mismatch = checkDisplayMismatch(display);
            if (mismatch != null) {
                return sendJson(out, statusForResponse(mismatch), mismatch,
                        responseStarted, keepAlive);
            }
            boolean acquired;
            try {
                acquired = vscreenScreenshotLock.tryAcquire(
                        SCREENSHOT_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                acquired = false;
            }
            if (!acquired) {
                return sendJson(out, 503, Json.error("screenshot_busy"),
                        responseStarted, keepAlive);
            }
            try {
                DroidAccessibilityService service = DroidAccessibilityService.getInstance();
                if (service != null) {
                    JSONObject safety = service.checkScreenshotSafety(display);
                    if (safety != null) {
                        return sendJson(out, statusForResponse(safety), safety,
                                responseStarted, keepAlive);
                    }
                }
                return screenShotVirtual(out, service, display, format, quality, max,
                        grid, som, b64, cropParam, normCrop, sinceSeq, ifNoneMatch,
                        keepAlive, responseStarted);
            } finally {
                vscreenScreenshotLock.release();
            }
        }

        boolean acquired;
        try {
            acquired = mainScreenshotLock.tryAcquire(
                    SCREENSHOT_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            return sendJson(out, 503, Json.error("screenshot_busy"), responseStarted, keepAlive);
        }
        try {
            DroidAccessibilityService service = DroidAccessibilityService.getInstance();
            if (service == null) {
                return sendJson(out, 503, noService(), responseStarted, keepAlive);
            }
            JSONObject safety = service.checkScreenshotSafety(0);
            if (safety != null) {
                return sendJson(out, statusForResponse(safety), safety, responseStarted, keepAlive);
            }

            SnapshotCache.SnapshotResult somSnap = null;
            if (som) {
                DroidAccessibilityService.CompactSnapshotOutcome outcome =
                        service.collectCompactSnapshot(0, "", false, false);
                if (!outcome.ok() && outcome.error != null
                        && "protected_package_blocked".equals(outcome.error.optString("error"))) {
                    return sendJson(out, 403, outcome.error, responseStarted, keepAlive);
                }
                somSnap = outcome.snapshot;
            }

            Bitmap bitmap = null;
            try {
                try {
                    bitmap = service.takeScreenshotBitmap();
                } catch (Throwable t) {
                    String msg = String.valueOf(t.getMessage());
                    if ("protected_package_blocked".equals(msg)) {
                        return sendJson(out, 403, Json.error("protected_package_blocked"),
                                responseStarted, keepAlive);
                    }
                    JSONObject error = Json.error("screenshot_failed");
                    error.put("detail", msg);
                    return sendJson(out, statusForResponse(error), error,
                            responseStarted, keepAlive);
                }

                int screenW = bitmap.getWidth();
                int screenH = bitmap.getHeight();
                Rect cropRect = null;
                if (!cropParam.isEmpty()) {
                    cropRect = parseCropRect(cropParam, normCrop, screenW, screenH);
                    Bitmap cropped = ScreenAnnotator.cropBitmap(bitmap, cropRect);
                    if (cropped == null) {
                        throw new InvalidParameterException("crop");
                    }
                    if (cropped != bitmap) {
                        bitmap.recycle();
                        bitmap = cropped;
                    }
                }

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

                int width = bitmap.getWidth();
                int height = bitmap.getHeight();

                if (som) {
                    List<ScreenAnnotator.SomBox> boxes =
                            buildSomBoxes(somSnap, cropRect, screenW, screenH, width, height);
                    Bitmap annotated = ScreenAnnotator.drawSom(bitmap, boxes);
                    if (annotated != null && annotated != bitmap) {
                        bitmap.recycle();
                        bitmap = annotated;
                    }
                    if (grid && !boxes.isEmpty()) {
                        Bitmap gridded = ScreenGrid.draw(bitmap);
                        if (gridded != null && gridded != bitmap) {
                            bitmap.recycle();
                            bitmap = gridded;
                        }
                    }
                } else if (grid) {
                    Bitmap gridded = ScreenGrid.draw(bitmap);
                    if (gridded != null && gridded != bitmap) {
                        bitmap.recycle();
                        bitmap = gridded;
                    }
                }

                String dhash = ScreenAnnotator.computeDHash(bitmap);
                boolean jpeg = "jpg".equalsIgnoreCase(format)
                        || "jpeg".equalsIgnoreCase(format);
                String mime = jpeg ? "image/jpeg" : "image/png";
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                boolean compressed = jpeg
                        ? bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer)
                        : bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                if (!compressed) {
                    return sendJson(out, 500, Json.error("screenshot_encode_failed"),
                            responseStarted, keepAlive);
                }
                byte[] bytes = buffer.toByteArray();
                String etag = "\"0-" + width + "x" + height + "-"
                        + (dhash.isEmpty() ? "0" : dhash) + "-"
                        + bytes.length + "-" + Integer.toHexString(Arrays.hashCode(bytes)) + "\"";

                Map<String, String> extraHeaders = new LinkedHashMap<>();
                extraHeaders.put("X-DroidHand-Width", String.valueOf(width));
                extraHeaders.put("X-DroidHand-Height", String.valueOf(height));
                extraHeaders.put("X-DroidHand-Screen-Width", String.valueOf(screenW));
                extraHeaders.put("X-DroidHand-Screen-Height", String.valueOf(screenH));
                if (!dhash.isEmpty()) {
                    extraHeaders.put("X-DroidHand-DHash", dhash);
                }
                extraHeaders.put("ETag", etag);

                if (!b64 && etagMatches(ifNoneMatch, etag)) {
                    return sendNotModified(out, extraHeaders, responseStarted, keepAlive);
                }

                if (b64) {
                    JSONObject result = Json.ok();
                    result.put("mime", mime);
                    result.put("width", width);
                    result.put("height", height);
                    result.put("screen_width", screenW);
                    result.put("screen_height", screenH);
                    if (!dhash.isEmpty()) {
                        result.put("dhash", dhash);
                    }
                    result.put("etag", stripTag(etag));
                    result.put("bytes", bytes.length);
                    result.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                    return sendJson(out, 200, result, responseStarted, keepAlive);
                } else {
                    return sendBytes(out, 200, mime, bytes, extraHeaders,
                            responseStarted, keepAlive);
                }
            } finally {
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        } finally {
            mainScreenshotLock.release();
        }
    }

    /** 副屏截图：非 SoM/b64 时直接零拷贝流式转发 VsCore 帧；SoM 时叠加 @eN 标号框后编码输出。 */
    private boolean screenShotVirtual(OutputStream out, DroidAccessibilityService service,
                                      int display, String format, int quality, int max,
                                      boolean grid, boolean som, boolean b64,
                                      String cropParam, boolean normCrop, long sinceSeq,
                                      String ifNoneMatch, boolean keepAlive,
                                      boolean[] responseStarted) throws Exception {
        int[] screenDims = WindowCollector.screenSize(context, display);
        int screenW = screenDims[0];
        int screenH = screenDims[1];
        Rect cropRect = null;
        if (cropParam != null && !cropParam.isEmpty()) {
            cropRect = parseCropRect(cropParam, normCrop, screenW, screenH);
        }

        if (som) {
            SnapshotCache.SnapshotResult somSnap = null;
            if (service != null) {
                DroidAccessibilityService.CompactSnapshotOutcome outcome =
                        service.collectCompactSnapshot(display, "", false, false);
                if (!outcome.ok() && outcome.error != null
                        && "protected_package_blocked".equals(outcome.error.optString("error"))) {
                    return sendJson(out, 403, outcome.error, responseStarted, keepAlive);
                }
                somSnap = outcome.snapshot;
            }
            StringBuilder snapPath = new StringBuilder("/snapshot?format=png");
            if (max > 0) {
                snapPath.append("&max=").append(max);
            }
            if (cropRect != null) {
                snapPath.append("&crop=").append(cropRect.left).append(',')
                        .append(cropRect.top).append(',').append(cropRect.right)
                        .append(',').append(cropRect.bottom);
            }
            VscreenManager.CoreResponse rawResp = VscreenManager.request(
                    context, display, "GET", snapPath.toString(), null, 15000);
            if (rawResp == null) {
                JSONObject error = Json.error("core_unreachable");
                error.put("display", display);
                error.put("hint", "虚拟屏核心不在线；先运行 ./droidhand.py vscreen create");
                return sendJson(out, 200, error, responseStarted, keepAlive);
            }
            String rawType = sanitizeHeaderValue(rawResp.contentType, "");
            if (rawResp.code != 200 || !rawType.toLowerCase(Locale.ROOT).startsWith("image/")) {
                return forwardCoreJsonResponse(out, display, rawResp, keepAlive, responseStarted);
            }
            Bitmap bitmap = BitmapFactory.decodeByteArray(rawResp.body, 0, rawResp.body.length);
            if (bitmap == null) {
                return sendJson(out, 500, Json.error("screenshot_decode_failed"),
                        responseStarted, keepAlive);
            }
            try {
                int outW = bitmap.getWidth();
                int outH = bitmap.getHeight();
                String coreScrW = rawResp.header("x-droidhand-screen-width");
                String coreScrH = rawResp.header("x-droidhand-screen-height");
                int realScrW = parsePositiveInt(coreScrW, screenW);
                int realScrH = parsePositiveInt(coreScrH, screenH);
                List<ScreenAnnotator.SomBox> boxes =
                        buildSomBoxes(somSnap, cropRect, realScrW, realScrH, outW, outH);
                Bitmap annotated = ScreenAnnotator.drawSom(bitmap, boxes);
                if (annotated != null && annotated != bitmap) {
                    bitmap.recycle();
                    bitmap = annotated;
                }
                if (grid && !boxes.isEmpty()) {
                    Bitmap gridded = ScreenGrid.draw(bitmap);
                    if (gridded != null && gridded != bitmap) {
                        bitmap.recycle();
                        bitmap = gridded;
                    }
                }
                String dhash = ScreenAnnotator.computeDHash(bitmap);
                boolean jpeg = "jpg".equalsIgnoreCase(format)
                        || "jpeg".equalsIgnoreCase(format);
                String mime = jpeg ? "image/jpeg" : "image/png";
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                boolean compressed = jpeg
                        ? bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer)
                        : bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                if (!compressed) {
                    return sendJson(out, 500, Json.error("screenshot_encode_failed"),
                            responseStarted, keepAlive);
                }
                byte[] bytes = buffer.toByteArray();
                String frameSeq = rawResp.header("x-frame-seq");
                String etag = "\"" + display + "-som-"
                        + (frameSeq != null ? frameSeq : "0") + "-"
                        + (dhash.isEmpty() ? "0" : dhash) + "-"
                        + Integer.toHexString(Arrays.hashCode(bytes)) + "\"";

                Map<String, String> extraHeaders = new LinkedHashMap<>();
                extraHeaders.put("X-DroidHand-Width", String.valueOf(outW));
                extraHeaders.put("X-DroidHand-Height", String.valueOf(outH));
                extraHeaders.put("X-DroidHand-Screen-Width", String.valueOf(realScrW));
                extraHeaders.put("X-DroidHand-Screen-Height", String.valueOf(realScrH));
                if (!dhash.isEmpty()) {
                    extraHeaders.put("X-DroidHand-DHash", dhash);
                }
                if (frameSeq != null && !frameSeq.isEmpty()) {
                    extraHeaders.put("X-Frame-Seq", frameSeq);
                }
                extraHeaders.put("ETag", etag);

                if (!b64 && etagMatches(ifNoneMatch, etag)) {
                    return sendNotModified(out, extraHeaders, responseStarted, keepAlive);
                }
                if (b64) {
                    JSONObject result = Json.ok();
                    result.put("mime", mime);
                    result.put("width", outW);
                    result.put("height", outH);
                    result.put("screen_width", realScrW);
                    result.put("screen_height", realScrH);
                    result.put("display", display);
                    result.put("som", true);
                    if (!dhash.isEmpty()) {
                        result.put("dhash", dhash);
                    }
                    if (frameSeq != null && !frameSeq.isEmpty()) {
                        result.put("frame_seq", Long.parseLong(frameSeq));
                    }
                    result.put("etag", stripTag(etag));
                    result.put("bytes", bytes.length);
                    result.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                    return sendJson(out, 200, result, responseStarted, keepAlive);
                }
                return sendBytes(out, 200, mime, bytes, extraHeaders, responseStarted, keepAlive);
            } finally {
                if (!bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        }

        String effectiveFormat = (format == null || format.isEmpty()) ? "png" : format;
        StringBuilder params = new StringBuilder();
        params.append("format=").append(uriEncode(effectiveFormat));
        params.append("&quality=").append(quality);
        if (max > 0) {
            params.append("&max=").append(max);
        }
        if (grid) {
            params.append("&grid=1");
        }
        if (b64) {
            params.append("&b64=1");
        }
        if (cropRect != null) {
            params.append("&crop=").append(cropRect.left).append(',')
                    .append(cropRect.top).append(',').append(cropRect.right)
                    .append(',').append(cropRect.bottom);
        }
        if (sinceSeq > 0L) {
            params.append("&since_seq=").append(sinceSeq);
        }

        Map<String, String> forwardReqHeaders = null;
        if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
            forwardReqHeaders = new LinkedHashMap<>();
            forwardReqHeaders.put("If-None-Match", sanitizeHeaderValue(ifNoneMatch, ""));
        }

        if (b64) {
            VscreenManager.CoreResponse response = VscreenManager.request(
                    context, display, "GET", "/snapshot?" + params, null, 15000);
            if (response == null) {
                JSONObject error = Json.error("core_unreachable");
                error.put("display", display);
                error.put("hint", "虚拟屏核心不在线；先运行 ./droidhand.py vscreen create");
                return sendJson(out, 200, error, responseStarted, keepAlive);
            }
            return forwardCoreJsonResponse(out, display, response, keepAlive, responseStarted);
        }

        final boolean[] streamHandled = new boolean[]{false};
        final boolean[] streamKeepAlive = new boolean[]{false};
        VscreenManager.CoreResponse response;
        try {
            response = VscreenManager.streamRequest(
                    context, display, "GET", "/snapshot?" + params, forwardReqHeaders,
                    new VscreenManager.StreamConsumer() {
                        @Override
                        public OutputStream onHeaders(int code, String contentType,
                                                      long contentLength,
                                                      Map<String, String> respHeaders)
                                throws IOException {
                            Map<String, String> forwarded = extractForwardedShotHeaders(respHeaders);
                            if (code == 304) {
                                streamHandled[0] = true;
                                streamKeepAlive[0] = sendNotModified(
                                        out, forwarded, responseStarted, keepAlive);
                                return null;
                            }
                            String safeType = sanitizeHeaderValue(contentType, "");
                            if (code == 200
                                    && safeType.toLowerCase(Locale.ROOT).startsWith("image/")) {
                                boolean effectiveKeep = keepAlive && contentLength >= 0L;
                                byte[] head = responseHead(
                                        200, safeType, contentLength, forwarded, effectiveKeep)
                                        .getBytes(StandardCharsets.ISO_8859_1);
                                if (responseStarted != null) {
                                    responseStarted[0] = true;
                                }
                                out.write(head);
                                streamHandled[0] = true;
                                streamKeepAlive[0] = effectiveKeep;
                                return out;
                            }
                            return null;
                        }
                    }, 15000);
        } catch (IOException ioe) {
            if (streamHandled[0] || (responseStarted != null && responseStarted[0])) {
                return false;
            }
            response = null;
        }

        if (streamHandled[0]) {
            return response != null && streamKeepAlive[0];
        }
        if (response == null) {
            JSONObject error = Json.error("core_unreachable");
            error.put("display", display);
            error.put("hint", "虚拟屏核心不在线；先运行 ./droidhand.py vscreen create");
            return sendJson(out, 200, error, responseStarted, keepAlive);
        }
        String sanitizedType = sanitizeHeaderValue(response.contentType, "");
        if (response.code == 200
                && sanitizedType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            Map<String, String> forwarded = extractForwardedShotHeaders(response.headers);
            return sendBytes(out, 200, sanitizedType, response.body, forwarded,
                    responseStarted, keepAlive);
        }
        return forwardCoreJsonResponse(out, display, response, keepAlive, responseStarted);
    }

    private static boolean forwardCoreJsonResponse(OutputStream out, int display,
                                                   VscreenManager.CoreResponse response,
                                                   boolean keepAlive, boolean[] responseStarted)
            throws IOException, JSONException {
        try {
            JSONObject parsed = new JSONObject(
                    new String(response.body, StandardCharsets.UTF_8));
            parsed.put("display", display);
            return sendJson(out, statusForResponse(parsed), parsed, responseStarted, keepAlive);
        } catch (Throwable t) {
            JSONObject error = Json.error("vscreen_snapshot_failed");
            Json.put(error, "display", display);
            Json.put(error, "http", response.code);
            return sendJson(out, 200, error, responseStarted, keepAlive);
        }
    }

    private static Map<String, String> extractForwardedShotHeaders(Map<String, String> src) {
        Map<String, String> out = new LinkedHashMap<>();
        if (src == null) {
            return out;
        }
        copyHeader(src, out, "x-droidhand-width", "X-DroidHand-Width");
        copyHeader(src, out, "x-droidhand-height", "X-DroidHand-Height");
        copyHeader(src, out, "x-droidhand-screen-width", "X-DroidHand-Screen-Width");
        copyHeader(src, out, "x-droidhand-screen-height", "X-DroidHand-Screen-Height");
        copyHeader(src, out, "x-droidhand-dhash", "X-DroidHand-DHash");
        copyHeader(src, out, "x-frame-seq", "X-Frame-Seq");
        copyHeader(src, out, "etag", "ETag");
        return out;
    }

    private static void copyHeader(Map<String, String> src, Map<String, String> dst,
                                   String lowerKey, String outKey) {
        String val = src.get(lowerKey);
        if (val != null && !val.isEmpty()) {
            dst.put(outKey, sanitizeHeaderValue(val, ""));
        }
    }

    private static List<ScreenAnnotator.SomBox> buildSomBoxes(
            SnapshotCache.SnapshotResult snap, Rect cropRect,
            int screenW, int screenH, int outW, int outH) {
        List<ScreenAnnotator.SomBox> boxes = new ArrayList<>();
        if (snap == null || snap.nodes == null) {
            return boxes;
        }
        int baseW = cropRect != null ? Math.max(1, cropRect.width())
                : Math.max(1, snap.screenWidth > 0 ? snap.screenWidth : screenW);
        int baseH = cropRect != null ? Math.max(1, cropRect.height())
                : Math.max(1, snap.screenHeight > 0 ? snap.screenHeight : screenH);
        float sx = outW / (float) baseW;
        float sy = outH / (float) baseH;

        for (SnapshotCache.SnapshotEntry entry : snap.nodes) {
            if (entry == null || !entry.actionable || entry.bounds.width() <= 0
                    || entry.bounds.height() <= 0) {
                continue;
            }
            Rect local = new Rect(entry.bounds);
            if (cropRect != null) {
                if (!local.intersect(cropRect)) {
                    continue;
                }
                local.offset(-cropRect.left, -cropRect.top);
            }
            Rect scaled = new Rect(
                    Math.round(local.left * sx),
                    Math.round(local.top * sy),
                    Math.round(local.right * sx),
                    Math.round(local.bottom * sy));
            if (scaled.width() >= 2 && scaled.height() >= 2) {
                boxes.add(new ScreenAnnotator.SomBox(entry.numId, scaled, entry.label, entry.role));
            }
        }
        return boxes;
    }

    private static Rect parseCropRect(String cropParam, boolean normCrop, int screenW, int screenH)
            throws InvalidParameterException {
        String[] parts = cropParam.split(",");
        if (parts.length != 4) {
            throw new InvalidParameterException("crop");
        }
        int[] vals = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                vals[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new InvalidParameterException("crop");
            }
        }
        if (normCrop) {
            for (int v : vals) {
                if (v < 0 || v > 1000) {
                    throw new InvalidParameterException("crop");
                }
            }
            if (vals[0] >= vals[2] || vals[1] >= vals[3]) {
                throw new InvalidParameterException("crop");
            }
            int x1 = Math.max(0, Math.min(screenW, Math.round(vals[0] * screenW / 1000.0f)));
            int y1 = Math.max(0, Math.min(screenH, Math.round(vals[1] * screenH / 1000.0f)));
            int x2 = Math.max(0, Math.min(screenW, Math.round(vals[2] * screenW / 1000.0f)));
            int y2 = Math.max(0, Math.min(screenH, Math.round(vals[3] * screenH / 1000.0f)));
            if (x2 <= x1) {
                x2 = Math.min(screenW, x1 + 1);
            }
            if (y2 <= y1) {
                y2 = Math.min(screenH, y1 + 1);
            }
            if (x1 >= x2 || y1 >= y2) {
                throw new InvalidParameterException("crop");
            }
            return new Rect(x1, y1, x2, y2);
        }
        int x1 = Math.max(0, Math.min(vals[0], screenW));
        int y1 = Math.max(0, Math.min(vals[1], screenH));
        int x2 = Math.max(0, Math.min(vals[2], screenW));
        int y2 = Math.max(0, Math.min(vals[3], screenH));
        if (vals[0] < 0 || vals[1] < 0 || x1 >= x2 || y1 >= y2) {
            throw new InvalidParameterException("crop");
        }
        return new Rect(x1, y1, x2, y2);
    }

    private static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isEmpty() || etag == null || etag.isEmpty()) {
            return false;
        }
        String target = stripTag(etag);
        for (String part : ifNoneMatch.split(",")) {
            String candidate = stripTag(part);
            if ("*".equals(candidate) || target.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static String stripTag(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("W/") || s.startsWith("w/")) {
            s = s.substring(2).trim();
        }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static int parsePositiveInt(String val, int fallback) {
        if (val == null || val.isEmpty()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(val.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String uriEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (Throwable t) {
            return value;
        }
    }

    /** 写系统剪贴板，供 0 节点页面的盲贴输入使用。 */
    private JSONObject clipboardSet(Uri uri, JSONObject body) throws JSONException {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        boolean hasText = (body != null && body.has("text"))
                || uri.getQueryParameter("text") != null;
        if (!hasText) {
            return Json.error("missing_text");
        }
        String text = param(body, uri, "text");
        if (ClipboardHelper.isTooLarge(text)) {
            JSONObject error = Json.error("clipboard_too_large");
            error.put("chars", text.length());
            error.put("max_chars", ClipboardHelper.MAX_CLIPBOARD_CHARS);
            error.put("hint", "剪贴板文本超过 64KB（65536 字符）上限");
            return error;
        }
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                return Json.error("clipboard_unavailable");
            }
            if (text.isEmpty()) {
                ClipboardHelper.clearImmediately(clipboard);
            } else {
                ClipboardHelper.setSensitiveClipboard(clipboard, "DroidHand", text);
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
    // 急停开关与通知监听
    // ------------------------------------------------------------------

    /**
     * 急停开关安全边界：
     * - HTTP 远程调用仅允许查询状态（GET）或激活急停（POST active=true）；
     * - 严禁远程关闭或 toggle 解除已开启的急停，解除必须由用户在手机通知栏或 DroidHand App 内手动操作。
     */
    private JSONObject killSwitch(String method, Uri uri, JSONObject body) throws JSONException {
        if ("POST".equals(method)) {
            boolean hasActive = (body != null && body.has("active") && !body.isNull("active"))
                    || uri.getQueryParameter("active") != null;
            boolean wantToggle = boolParam(body, uri, "toggle", false);
            if (hasActive) {
                boolean requested = boolParam(body, uri, "active", true);
                if (!requested) {
                    JSONObject err = Json.error("kill_switch_unlock_forbidden");
                    err.put("active", SafetyPolicy.isKillSwitchActive());
                    err.put("hint", "安全限制：不允许通过 HTTP/MCP 远程关闭急停开关，请在手机通知栏或 DroidHand 主界面手动恢复");
                    return err;
                }
                SafetyPolicy.setKillSwitchActive(true);
            } else if (wantToggle) {
                if (SafetyPolicy.isKillSwitchActive()) {
                    JSONObject err = Json.error("kill_switch_unlock_forbidden");
                    err.put("active", true);
                    err.put("hint", "安全限制：急停已开启，禁止远程 toggle 解锁，请在手机端手动恢复");
                    return err;
                }
                SafetyPolicy.setKillSwitchActive(true);
            } else {
                SafetyPolicy.setKillSwitchActive(true);
            }
            HttpBridgeService.refreshNotification(context);
        }
        JSONObject res = Json.ok();
        res.put("active", SafetyPolicy.isKillSwitchActive());
        res.put("remote_unlock_allowed", false);
        return res;
    }

    private JSONObject notificationsList(Uri uri, JSONObject body) throws Exception {
        int limit = intParam(body, uri, "limit", 50, 0, DroidNotificationListener.MAX_ENTRIES);
        String pkg = param(body, uri, "package").trim();
        long sinceId = longParam(body, uri, "since_id", 0L);
        return DroidNotificationListener.listNotifications(context, limit, pkg, sinceId);
    }

    private JSONObject notificationsWait(Uri uri, JSONObject body) throws Exception {
        String pkg = param(body, uri, "package").trim();
        long afterId = longParam(body, uri, "after_id", 0L);
        long timeoutMs = longParam(body, uri, "timeout_ms", 10000L);
        return DroidNotificationListener.waitNotification(context, pkg, afterId, timeoutMs);
    }

    private JSONObject notificationsReply(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        String key = param(body, uri, "key").trim();
        long id = longParam(body, uri, "id", 0L);
        String text = param(body, uri, "text");
        String policy = readPolicy(body, uri);
        String confirmToken = param(body, uri, "confirm_token").trim();
        return DroidNotificationListener.replyNotification(
                context, key, id, text, policy, confirmToken);
    }

    // ------------------------------------------------------------------
    // 虚拟屏管理与内置输入法租约
    // ------------------------------------------------------------------

    /**
     * App 自己无法创建 PUBLIC 虚拟屏（CAPTURE_VIDEO_OUTPUT 是签名权限），
     * 创建由 CLI 通过 priv 启动 shell 核心完成；这里只在核心已注册时返回复用结果。
     */
    private JSONObject vscreenCreate(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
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
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        boolean brief = boolParam(body, uri, "brief", false);
        return VscreenManager.status(context, display, brief);
    }

    private JSONObject vscreenRegister(JSONObject body) throws Exception {
        return VscreenManager.register(context, body, port);
    }

    private JSONObject vscreenDestroy() throws Exception {
        return VscreenManager.destroy(context);
    }

    /**
     * 清理虚拟屏前台残余弹窗/协议框并退回干净状态（仅作用于 display > 0 虚拟屏）：
     * 安全发送 back（收起模态框）+ home（移走残留前台任务），绝不点任何授权按钮。
     */
    private JSONObject vscreenClear(Uri uri, JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        int display = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        if (display <= 0) {
            JSONObject meta = VscreenManager.meta(context);
            if (meta != null) {
                display = meta.optInt("display_id", 0);
            }
        }
        if (display <= 0) {
            JSONObject err = Json.error("vscreen_not_active");
            err.put("hint", "当前没有活跃虚拟屏可清理");
            return err;
        }
        JSONObject mismatch = checkDisplayMismatch(display);
        if (mismatch != null) {
            return mismatch;
        }
        int backCount = intParam(body, uri, "back_count", 2, 0, 4);
        boolean goHome = boolParam(body, uri, "go_home", true);
        String observeMode = readObserveMode(body, uri);
        boolean norm = boolParam(body, uri, "norm", false);

        VscreenManager.touch(context);
        int backSent = 0;
        for (int i = 0; i < backCount; i++) {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", "back");
            JSONObject step = VscreenManager.input(context, display, payload);
            if (step == null || !step.optBoolean("ok", false)) {
                return step != null ? step : Json.error("core_unreachable");
            }
            backSent++;
            if (i + 1 < backCount || goHome) {
                try {
                    Thread.sleep(120L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        boolean homeSent = false;
        boolean homeSkippedDegraded = false;
        boolean forceHome = boolParam(body, uri, "force_home", false);
        if (goHome) {
            boolean degradedNoOwnFocus = false;
            try {
                JSONObject st = VscreenManager.status(context, display, true);
                if (st != null && st.optBoolean("active", false)) {
                    degradedNoOwnFocus = st.optBoolean("degraded_fallback", false)
                            || !st.optBoolean("own_focus", false);
                }
            } catch (Throwable ignored) {
            }
            if (degradedNoOwnFocus && !forceHome) {
                homeSkippedDegraded = true;
            } else {
                JSONObject payload = new JSONObject();
                payload.put("action", "key");
                payload.put("key", "home");
                JSONObject step = VscreenManager.input(context, display, payload);
                if (step == null || !step.optBoolean("ok", false)) {
                    return step != null ? step : Json.error("core_unreachable");
                }
                homeSent = true;
            }
        }
        SnapshotCache.clear(display);
        DroidAccessibilityService.invalidateRequestScope();

        JSONObject result = Json.ok();
        result.put("cleared", true);
        result.put("display", display);
        result.put("back_sent", backSent);
        result.put("home_sent", homeSent);
        if (homeSkippedDegraded) {
            result.put("home_skipped_degraded", true);
            result.put("hint", "当前虚拟屏未启用独立焦点(OWN_FOCUS)，已跳过 KEYCODE_HOME 以防误切主屏；如需强制发送请传 force_home=true");
        }
        DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service != null && wantsObserve(observeMode)) {
            return attachObserve(service, display, observeMode, norm, result, false, 0L, "");
        }
        return result;
    }

    private JSONObject vscreenSlots() throws Exception {
        return VscreenManager.slots(context);
    }

    private JSONObject vscreenSlotCreate(JSONObject body) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        return VscreenManager.createSlot(context, body);
    }

    private JSONObject vscreenSlotDestroy(Uri uri, JSONObject body) throws Exception {
        int displayId = intParam(body, uri, "display_id", -1);
        if (displayId < 0) {
            displayId = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        }
        return VscreenManager.destroySlot(context, displayId);
    }

    private JSONObject vscreenSlotIdle(Uri uri, JSONObject body) throws Exception {
        int displayId = intParam(body, uri, "display_id", -1);
        if (displayId < 0) {
            displayId = intParam(body, uri, "display", 0, 0, Integer.MAX_VALUE);
        }
        boolean idle = boolParam(body, uri, "idle", true);
        return VscreenManager.setSlotIdle(context, displayId, idle);
    }

    private JSONObject imeStatus() throws Exception {
        JSONObject local = DroidHandImeService.ImeLeaseManager.getStatus(context);
        try {
            JSONObject core = VscreenManager.imeStatus(context);
            if (core != null && core.optBoolean("ok", false)) {
                local.put("active_ime", core.optString("active_ime", ""));
                local.put("previous_ime", core.optString("previous_ime", ""));
                local.put("core_lease_remaining_ms", core.optLong("lease_remaining_ms", 0L));
            }
        } catch (Throwable ignored) {
        }
        return local;
    }

    private JSONObject imeRestore() {
        return DroidHandImeService.ImeLeaseManager.releaseLease(context);
    }

    private JSONObject policyStatus() throws JSONException {
        JSONObject policy = ProtectedPackages.exportPolicyJson(context);
        policy.put("auto_approve_relaunch", SafetyPolicy.isAutoApproveRelaunch(context));
        policy.put("control_lease_required", SafetyPolicy.isControlLeaseRequired(context));
        policy.put("kill_switch", SafetyPolicy.isKillSwitchActive());
        policy.put("kill_switch_remote_unlock", false);
        try {
            VscreenManager.CoreResponse coreResp = VscreenManager.request(
                    context, "GET", "/policy", null, 1200);
            if (coreResp != null && coreResp.code == 200) {
                JSONObject corePolicy = VscreenManager.parse(coreResp, "core_unreachable");
                if (corePolicy != null && corePolicy.optBoolean("ok", false)) {
                    policy.put("core_policy_synced", corePolicy.optBoolean("runtime_synced", false));
                }
            }
        } catch (Throwable ignored) {
        }
        return policy;
    }

    private JSONObject leaseAcquire(Uri uri, JSONObject body) {
        String purpose = param(body, uri, "purpose");
        return SafetyPolicy.acquireControlLease(context, purpose);
    }

    private JSONObject leaseRelease(Map<String, String> headers, Uri uri, JSONObject body) {
        String supplied = readLeaseToken(headers, body, uri);
        return SafetyPolicy.releaseControlLease(supplied);
    }

    private static String readLeaseToken(Map<String, String> headers, JSONObject body, Uri uri) {
        if (headers != null) {
            String headerVal = headers.get("x-droidhand-lease");
            if (headerVal != null && !headerVal.trim().isEmpty()) {
                return headerVal.trim();
            }
        }
        String bodyVal = param(body, uri, "lease_token");
        return bodyVal == null ? "" : bodyVal.trim();
    }

    private static boolean isLeaseControlledWriteRoute(String path) {
        if (path == null) {
            return false;
        }
        switch (path) {
            case "/app/launch":
            case "/app/shortcut":
            case "/intent/start":
            case "/intent/share":
            case "/screen/tap":
            case "/screen/longpress":
            case "/screen/input":
            case "/screen/blind_input":
            case "/screen/swipe":
            case "/screen/scroll":
            case "/screen/pinch":
            case "/screen/drag":
            case "/screen/key":
            case "/screen/batch":
            case "/clipboard":
            case "/notifications/reply":
            case "/vscreen/clear":
            case "/vscreen/create":
            case "/vscreen/slot/create":
            case "/vscreen/slot/idle":
                return true;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------
    // 闭环观测与安全确认辅助
    // ------------------------------------------------------------------

    private String currentSnapshotPackage(int display) {
        SnapshotCache.DisplaySnapshot snap = SnapshotCache.getSnapshot(display);
        return snap != null ? snap.packageName : "";
    }

    private static boolean wantsObserve(String observeMode) {
        if (observeMode == null) {
            return false;
        }
        String mode = observeMode.trim().toLowerCase(Locale.ROOT);
        return !mode.isEmpty() && !"none".equals(mode);
    }

    private JSONObject attachObserve(DroidAccessibilityService service, int display,
                                     String observeMode, boolean norm, JSONObject result,
                                     boolean isTapOrSwipe, long preRev, String prePkg)
            throws JSONException {
        return attachObserve(service, display, observeMode, norm, result,
                isTapOrSwipe, preRev, prePkg, false);
    }

    private JSONObject attachObserve(DroidAccessibilityService service, int display,
                                     String observeMode, boolean norm, JSONObject result,
                                     boolean isTapOrSwipe, long preRev, String prePkg,
                                     boolean alreadySettled)
            throws JSONException {
        return attachObserve(service, display, observeMode, norm, result,
                isTapOrSwipe, preRev, prePkg, alreadySettled, 0L);
    }

    private JSONObject attachObserve(DroidAccessibilityService service, int display,
                                     String observeMode, boolean norm, JSONObject result,
                                     boolean isTapOrSwipe, long preRev, String prePkg,
                                     boolean alreadySettled, long preFrameSeq)
            throws JSONException {
        if (service == null || result == null) {
            return result;
        }
        String mode = observeMode == null ? "none" : observeMode.trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || "none".equals(mode)) {
            return result;
        }
        String err = result.optString("error", "");
        if ("dry_run_preview".equals(err)
                || "confirmation_required".equals(err)
                || "kill_switch_active".equals(err)
                || "foreground_package_changed".equals(err)) {
            return result;
        }
        JSONObject obs = service.buildObservePayload(
                display, mode, norm, result.optBoolean("ok", false), err,
                isTapOrSwipe, preRev, prePkg, alreadySettled, preFrameSeq);
        if (obs != null) {
            result.put("observation", obs);
        }
        return result;
    }

    private static int parsePositiveInt(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            return val > 0 ? val : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private JSONObject checkL2Gate(DroidAccessibilityService service, int display,
                                   String action, String targetDesc, Rect targetBounds,
                                   String policy, boolean dryRun, String confirmToken) {
        boolean needPreview = dryRun
                || ("safe".equals(policy)
                        && (SafetyPolicy.isL2HighRiskText(targetDesc)
                                || SafetyPolicy.isL2HighRiskText(action)));
        if (!needPreview) {
            return null;
        }
        int[] screenDims = WindowCollector.screenSize(context, display);
        int screenW = screenDims[0];
        int screenH = screenDims[1];
        Bitmap previewBmp = null;
        try {
            boolean safeToCapture = service == null
                    || service.checkScreenshotSafety(display) == null;
            if (safeToCapture) {
                if (display == 0 && service != null) {
                    previewBmp = service.takeScreenshotBitmap();
                } else if (display > 0) {
                    VscreenManager.CoreResponse resp = VscreenManager.request(
                            context, display, "GET",
                            "/snapshot?format=jpg&quality=65&max=768", null, 5000);
                    if (resp != null && resp.code == 200 && resp.body.length > 0) {
                        previewBmp = BitmapFactory.decodeByteArray(
                                resp.body, 0, resp.body.length);
                        int hdrW = parsePositiveInt(resp.header("x-droidhand-screen-width"));
                        int hdrH = parsePositiveInt(resp.header("x-droidhand-screen-height"));
                        if (hdrW > 0 && hdrH > 0) {
                            screenW = hdrW;
                            screenH = hdrH;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            return SafetyPolicy.checkOrCreateConfirmation(
                    previewBmp, targetBounds, screenW, screenH, display, action, targetDesc,
                    policy, dryRun, confirmToken);
        } finally {
            if (previewBmp != null && !previewBmp.isRecycled()) {
                previewBmp.recycle();
            }
        }
    }

    private static int resolveCoord(int raw, boolean norm, int screenDim) {
        if (raw < 0) {
            return -1;
        }
        if (!norm) {
            return raw;
        }
        if (raw > 1000) {
            return -1;
        }
        if (screenDim <= 1) {
            return 0;
        }
        return Math.min(screenDim - 1, Math.max(0, Math.round(raw * (screenDim - 1) / 1000.0f)));
    }

    private static boolean isGlobalAccessibilityKey(String key) {
        String k = key.trim().toLowerCase(Locale.ROOT);
        return "back".equals(k) || "home".equals(k) || "recents".equals(k)
                || "recent".equals(k) || "notifications".equals(k)
                || "notification".equals(k) || "quick_settings".equals(k)
                || "quicksettings".equals(k) || "power".equals(k)
                || "power_dialog".equals(k) || "lock".equals(k)
                || "lock_screen".equals(k);
    }

    // ------------------------------------------------------------------
    // HTTP 基础
    // ------------------------------------------------------------------

    private boolean authorized(Map<String, String> headers) {
        if (token.isEmpty()) {
            return false;
        }
        String provided = headers.get("x-droidhand-token");
        if (provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    private JSONObject noService() throws JSONException {
        JSONObject error = Json.error("accessibility_service_not_connected");
        error.put("hint", "请在 DroidHand App 中打开无障碍服务");
        return error;
    }

    private static String readObserveMode(JSONObject body, Uri uri) {
        String mode = param(body, uri, "observe").trim().toLowerCase(Locale.ROOT);
        if ("tree".equals(mode)) {
            return "full";
        }
        return mode.isEmpty() ? "none" : mode;
    }

    private static String readPolicy(JSONObject body, Uri uri) {
        String p = param(body, uri, "policy").trim().toLowerCase(Locale.ROOT);
        return p.isEmpty() ? "normal" : p;
    }

    private static int readWaitMs(JSONObject body, Uri uri) throws InvalidParameterException {
        int wait = intParam(body, uri, "wait_ms", 0, 0, Integer.MAX_VALUE);
        if (wait <= 0) {
            wait = intParam(body, uri, "wait", 0, 0, Integer.MAX_VALUE);
        }
        return wait;
    }

    private static JSONObject sleepWait(JSONObject result, int waitMs) {
        if (waitMs > 0) {
            try {
                Thread.sleep(Math.min(waitMs, 3000));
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

    private static int intParam(JSONObject body, Uri uri, String key, int fallback)
            throws InvalidParameterException {
        return intParam(body, uri, key, fallback, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private static int intParam(JSONObject body, Uri uri, String key, int fallback,
                                int min, int max) throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                throw new InvalidParameterException(key);
            }
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d < min || d > max) {
                    throw new InvalidParameterException(key);
                }
                return (int) d;
            }
        }
        String value = param(body, uri, key);
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            double d = Double.parseDouble(value.trim());
            if (Double.isNaN(d) || Double.isInfinite(d) || d < min || d > max) {
                throw new InvalidParameterException(key);
            }
            return (int) d;
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key);
        }
    }

    private static long longParam(JSONObject body, Uri uri, String key, long fallback)
            throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                throw new InvalidParameterException(key);
            }
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new InvalidParameterException(key);
                }
                return ((Number) raw).longValue();
            }
        }
        String value = param(body, uri, key);
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key);
        }
    }

    private static float floatParam(JSONObject body, Uri uri, String key, float fallback)
            throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Boolean || raw instanceof JSONObject || raw instanceof JSONArray) {
                throw new InvalidParameterException(key);
            }
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new InvalidParameterException(key);
                }
                return (float) d;
            }
        }
        String value = param(body, uri, key);
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            double d = Double.parseDouble(value.trim());
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new InvalidParameterException(key);
            }
            return (float) d;
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key);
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
                throw new LineTooLongException();
            }
        }
        if (b == -1 && buffer.size() == 0) {
            return null;
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    private static boolean sendJson(OutputStream out, int code, JSONObject object,
                                    boolean[] responseStarted, boolean keepAlive)
            throws IOException {
        return sendBytes(out, code, "application/json; charset=utf-8",
                object.toString().getBytes(StandardCharsets.UTF_8), null,
                responseStarted, keepAlive);
    }

    private static boolean sendNotModified(OutputStream out, Map<String, String> extraHeaders,
                                           boolean[] responseStarted, boolean keepAlive)
            throws IOException {
        byte[] head = responseHead(304, null, -1L, extraHeaders, keepAlive)
                .getBytes(StandardCharsets.ISO_8859_1);
        if (responseStarted != null) {
            responseStarted[0] = true;
        }
        out.write(head);
        out.flush();
        return keepAlive;
    }

    private static boolean sendBytes(OutputStream out, int code, String contentType, byte[] body,
                                     Map<String, String> extraHeaders, boolean[] responseStarted,
                                     boolean keepAlive) throws IOException {
        boolean effectiveKeepAlive = keepAlive && code < 400;
        byte[] head = responseHead(code, contentType, body.length, extraHeaders, effectiveKeepAlive)
                .getBytes(StandardCharsets.ISO_8859_1);
        if (responseStarted != null) {
            responseStarted[0] = true;
        }
        if (body.length <= MERGED_WRITE_LIMIT) {
            byte[] combined = new byte[head.length + body.length];
            System.arraycopy(head, 0, combined, 0, head.length);
            System.arraycopy(body, 0, combined, head.length, body.length);
            out.write(combined);
        } else {
            out.write(head);
            out.write(body);
        }
        out.flush();
        return effectiveKeepAlive;
    }

    static String sanitizeHeaderValue(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                continue;
            }
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static String responseHead(int code, String contentType, long length,
                                       Map<String, String> extraHeaders, boolean keepAlive) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        if (contentType != null && !contentType.isEmpty()) {
            sb.append("Content-Type: ")
                    .append(sanitizeHeaderValue(contentType, "application/octet-stream"))
                    .append("\r\n");
        }
        if (length >= 0L) {
            sb.append("Content-Length: ").append(length).append("\r\n");
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k != null && !k.isEmpty() && v != null && !v.isEmpty()) {
                    sb.append(sanitizeHeaderValue(k, "")).append(": ")
                            .append(sanitizeHeaderValue(v, "")).append("\r\n");
                }
            }
        }
        if (keepAlive) {
            sb.append("Connection: keep-alive\r\n");
            sb.append("Keep-Alive: timeout=2, max=100\r\n");
        } else {
            sb.append("Connection: close\r\n");
        }
        sb.append("Cache-Control: no-store\r\n\r\n");
        return sb.toString();
    }

    private static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 304:
                return "Not Modified";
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
            case 408:
                return "Request Timeout";
            case 409:
                return "Conflict";
            case 410:
                return "Gone";
            case 413:
                return "Payload Too Large";
            case 423:
                return "Locked";
            case 428:
                return "Precondition Required";
            case 431:
                return "Request Header Fields Too Large";
            case 501:
                return "Not Implemented";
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

    private static final class LineTooLongException extends IOException {
    }

    private static final class InvalidParameterException extends Exception {
        final String parameter;

        InvalidParameterException(String parameter) {
            super("invalid_parameter: " + parameter);
            this.parameter = parameter;
        }
    }
}
