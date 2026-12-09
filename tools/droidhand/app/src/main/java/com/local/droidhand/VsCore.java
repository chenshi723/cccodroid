package com.local.droidhand;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 独立虚拟屏核心（V1.2）。
 *
 * <p>由 droidhand.py 通过 priv（Shizuku shell）以 app_process 启动，运行在 uid 2000：
 * shell 持有 CAPTURE_VIDEO_OUTPUT / INTERNAL_SYSTEM_WINDOW / ADD_TRUSTED_DISPLAY，
 * 只有它才能创建能被其他 App 使用的 PUBLIC 虚拟屏并把应用启动到副屏。
 *
 * <p>进程内 HTTP 只监听 127.0.0.1 动态端口，token 由本进程随机生成并通过
 * bootstrap 输出给调用方，不出现在命令行参数里。
 */
public final class VsCore {

    public static final String BOOTSTRAP_PREFIX = "DROIDHAND_VSCREEN_BOOTSTRAP ";
    public static final String STARTED_PREFIX = "DROIDHAND_VSCREEN_STARTED ";
    public static final String ERROR_PREFIX = "DROIDHAND_VSCREEN_ERROR ";

    private static final String TAG = "DroidHandVs";
    private static final String DISPLAY_NAME = "DroidHand-VScreen";
    private static final int DEFAULT_WIDTH = 1080;
    private static final int DEFAULT_HEIGHT = 2340;
    private static final int DEFAULT_DPI = 420;
    private static final int MAX_BODY = 1024 * 1024;
    private static final int MAX_LINE = 16 * 1024;
    private static final int MAX_DIMENSION = 2560;
    private static final long MAX_PIXELS = 4_000_000L;
    private static final long FRAME_MIN_INTERVAL_MS = 250L;

    private static final Object FRAME_LOCK = new Object();
    private static final Object LIFECYCLE_LOCK = new Object();
    private static final Semaphore SNAPSHOT_LOCK = new Semaphore(1);

    private static Context context;
    private static VirtualDisplay display;
    private static ImageReader reader;
    private static HandlerThread frameThread;
    private static ExecutorService clients;
    private static ServerSocket server;

    private static int width = DEFAULT_WIDTH;
    private static int height = DEFAULT_HEIGHT;
    private static int density = DEFAULT_DPI;
    private static int displayId = -1;
    private static int port = -1;
    private static String token = "";
    private static String coreId = "";
    private static String missingFlags = "";
    private static long idleExitSeconds;
    private static volatile boolean running;
    private static volatile long lastActivityAt;
    private static volatile String lastError = "";
    private static volatile long lastErrorAt;
    private static long startedAt;
    private static Bitmap frame;
    private static long frameSeq;
    private static long lastCopyAt;
    private static volatile boolean snapshotPending;
    private static volatile long lastFrameAt;
    private static volatile String startupStage = "START";

    private VsCore() {
    }

    public static void main(String[] args) {
        boolean launch = false;
        boolean server = false;
        for (String arg : args) {
            if ("--launch".equals(arg)) {
                launch = true;
            } else if ("--server".equals(arg)) {
                server = true;
            }
        }
        if (launch == server) {
            System.out.println(ERROR_PREFIX + "ARGS usage: VsCore --launch|--server");
            System.exit(2);
            return;
        }
        try {
            if (launch) {
                doLaunch(args);
                System.exit(0);
                return;
            }
            doServer(args);
        } catch (Throwable t) {
            String message = t.getClass().getSimpleName() + ": " + t.getMessage();
            System.out.println(ERROR_PREFIX + startupStage + " " + message.replace('\n', ' '));
            System.out.flush();
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // 启动父进程：setsid 拉起常驻 server，读取 bootstrap 后退出
    // ------------------------------------------------------------------

    private static void doLaunch(String[] args) throws Exception {
        startupStage = "LAUNCH";
        String classPath = System.getProperty("java.class.path", "");
        if (classPath.isEmpty() || !classPath.endsWith(".apk")) {
            throw new IllegalArgumentException("INVALID_CLASSPATH");
        }
        File apk = new File(classPath);
        String canonical = apk.getCanonicalPath();
        if (!canonical.equals(classPath) || !apk.isFile()) {
            throw new IllegalArgumentException("INVALID_CLASSPATH");
        }

        List<String> command = new ArrayList<>();
        command.add("/system/bin/setsid");
        command.add("/system/bin/app_process");
        command.add("-Djava.class.path=" + canonical);
        command.add("/system/bin");
        command.add(VsCore.class.getName());
        command.add("--server");
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--launch".equals(arg)) {
                continue;
            }
            if ("--server".equals(arg)) {
                continue;
            }
            if (("--width".equals(arg) || "--height".equals(arg) || "--dpi".equals(arg)
                    || "--idle-exit".equals(arg)) && i + 1 < args.length) {
                command.add(arg);
                command.add(args[++i]);
                continue;
            }
            if (arg.startsWith("--width=") || arg.startsWith("--height=")
                    || arg.startsWith("--dpi=") || arg.startsWith("--idle-exit=")) {
                command.add(arg);
                continue;
            }
            throw new IllegalArgumentException("UNKNOWN_ARG " + arg);
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectInput(new File("/dev/null"));
        builder.redirectErrorStream(true);
        Process child = builder.start();
        boolean started = false;
        try {
            String bootstrap = readBootstrap(child, 25000L);
            started = true;
            System.out.println(STARTED_PREFIX + bootstrap);
            System.out.flush();
        } finally {
            if (!started) {
                try {
                    child.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readBootstrap(Process child, long timeoutMs) throws Exception {
        InputStream input = child.getInputStream();
        ByteArrayOutputStream logs = new ByteArrayOutputStream();
        StringBuilder line = new StringBuilder();
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            int available;
            try {
                available = input.available();
            } catch (IOException e) {
                available = -1;
            }
            if (available <= 0) {
                if (!child.isAlive()) {
                    throw new IOException("CORE_EXITED " + logText(logs));
                }
                Thread.sleep(20L);
                continue;
            }
            int b = input.read();
            if (b < 0) {
                break;
            }
            if (b == '\n') {
                String text = line.toString().trim();
                line.setLength(0);
                if (text.startsWith(BOOTSTRAP_PREFIX)) {
                    return text.substring(BOOTSTRAP_PREFIX.length());
                }
                if (text.startsWith(ERROR_PREFIX)) {
                    throw new IOException(text.substring(ERROR_PREFIX.length()).trim());
                }
                if (!text.isEmpty()) {
                    if (logs.size() < 8192) {
                        logs.write((text + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                }
            } else if (b != '\r' && line.length() < 4096) {
                line.append((char) b);
            }
        }
        throw new IOException("BOOTSTRAP_TIMEOUT " + logText(logs));
    }

    private static String logText(ByteArrayOutputStream logs) {
        String text = new String(logs.toByteArray(), StandardCharsets.UTF_8).trim();
        return text.isEmpty() ? "(no output)" : text.replace('\n', ' ');
    }

    // ------------------------------------------------------------------
    // 常驻服务
    // ------------------------------------------------------------------

    private static void doServer(String[] args) throws Exception {
        width = intArg(args, "--width", DEFAULT_WIDTH);
        height = intArg(args, "--height", DEFAULT_HEIGHT);
        density = intArg(args, "--dpi", DEFAULT_DPI);
        idleExitSeconds = longArg(args, "--idle-exit", 0L);
        if (width < 320 || height < 320 || width > MAX_DIMENSION || height > MAX_DIMENSION
                || (long) width * height > MAX_PIXELS) {
            throw new IllegalArgumentException("INVALID_SIZE " + width + "x" + height
                    + " (max " + MAX_DIMENSION + " per side, " + MAX_PIXELS + " pixels)");
        }
        if (density < 120 || density > 640) {
            throw new IllegalArgumentException("INVALID_DPI " + density);
        }

        startupStage = "LOOPER";
        if (Looper.getMainLooper() == null) {
            try {
                Looper.prepareMainLooper();
            } catch (IllegalStateException already) {
                // 已经有主 Looper，继续。
            }
        }
        startupStage = "CONTEXT";
        context = systemContext();
        // DisplayManagerService 校验 createVirtualDisplay 的 packageName 必须属于调用 uid。
        // 系统 Context 的包名是 android(uid 1000)，而本进程是 shell(2000)，要用 shell 包上下文。
        String ownerPackage = android.os.Process.myUid() == 2000 ? "com.android.shell" : "android";
        try {
            context = context.createPackageContext(ownerPackage, 0);
        } catch (Throwable ignored) {
            // 保留系统 Context；若 uid 与包名不匹配，createVirtualDisplay 会给出明确错误。
        }
        startupStage = "DISPLAY";
        createDisplay();
        startupStage = "TOKEN";
        token = randomToken();
        coreId = UUID.randomUUID().toString();
        startupStage = "LISTENER";
        server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        running = true;
        lastActivityAt = SystemClock.elapsedRealtime();
        startedAt = System.currentTimeMillis();
        clients = Executors.newFixedThreadPool(4);
        startAcceptLoop();
        startWatchdog();

        JSONObject boot = statusJson();
        boot.put("token", token);
        System.out.println(BOOTSTRAP_PREFIX + boot);
        System.out.flush();
        // 父进程读完 bootstrap 后管道不再有人读；服务端后续只走 HTTP。
        System.setOut(new PrintStream(nullStream()));
        System.setErr(new PrintStream(nullStream()));
        Looper.loop();
    }

    private static OutputStream nullStream() {
        return new OutputStream() {
            @Override
            public void write(int b) {
            }

            @Override
            public void write(byte[] b, int off, int len) {
            }
        };
    }

    private static Context systemContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Throwable first = null;
        try {
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            if (thread != null) {
                Object ctx = thread.getClass().getMethod("getSystemContext").invoke(thread);
                if (ctx instanceof Context) {
                    return (Context) ctx;
                }
            }
        } catch (Throwable t) {
            first = t;
        }
        try {
            Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                java.lang.reflect.Constructor<?> constructor =
                        activityThread.getDeclaredConstructor();
                constructor.setAccessible(true);
                thread = constructor.newInstance();
                setStaticBoolean(activityThread, "mSystemThread", true);
                setStatic(activityThread, "sCurrentActivityThread", thread);
            }
            Object ctx = thread.getClass().getMethod("getSystemContext").invoke(thread);
            if (ctx instanceof Context) {
                return (Context) ctx;
            }
        } catch (Throwable t) {
            if (first != null) {
                t.addSuppressed(first);
            }
            throw new IllegalStateException("SYSTEM_CONTEXT_UNAVAILABLE", t);
        }
        throw new IllegalStateException("SYSTEM_CONTEXT_UNAVAILABLE");
    }

    private static void setStatic(Class<?> type, String name, Object value) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void setStaticBoolean(Class<?> type, String name, boolean value)
            throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private static void createDisplay() throws Exception {
        DisplayManager manager =
                (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (manager == null) {
            throw new IllegalStateException("DISPLAY_MANAGER_UNAVAILABLE");
        }
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        frameThread = new HandlerThread("droidhand-vscreen-frames");
        frameThread.start();
        reader.setOnImageAvailableListener(VsCore::onImageAvailable,
                new Handler(frameThread.getLooper()));

        List<String> absent = new ArrayList<>();
        // 实测：PRESENTATION / OWN_DISPLAY_GROUP 不能让副屏在设备休眠时继续运行，
        // 反而可能改变 ROM 的显示组行为，因此只保留稳定可用的 flag 组合。
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | flag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", absent)
                | flag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", absent)
                | flag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", absent);
        boolean trusted = false;
        try {
            trusted = context.checkSelfPermission("android.permission.ADD_TRUSTED_DISPLAY")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
        }
        if (trusted) {
            flags |= flag("VIRTUAL_DISPLAY_FLAG_TRUSTED", absent);
        }
        missingFlags = join(absent);
        try {
            display = manager.createVirtualDisplay(DISPLAY_NAME, width, height, density,
                    reader.getSurface(), flags);
        } catch (SecurityException denied) {
            if (!trusted) {
                throw denied;
            }
            // TRUSTED 被 ROM 拒绝时退回普通 public 显示，不影响启动普通应用。
            flags &= ~flag("VIRTUAL_DISPLAY_FLAG_TRUSTED", new ArrayList<>());
            display = manager.createVirtualDisplay(DISPLAY_NAME, width, height, density,
                    reader.getSurface(), flags);
        }
        if (display == null) {
            throw new IllegalStateException("DISPLAY_CREATE_NULL");
        }
        Display created = display.getDisplay();
        displayId = created == null ? -1 : created.getDisplayId();
        if (displayId <= 0) {
            throw new IllegalStateException("DISPLAY_CREATE_INVALID_ID");
        }
    }

    private static int flag(String name, List<String> absent) {
        try {
            Field field = DisplayManager.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(null);
        } catch (Throwable t) {
            absent.add(name);
            return 0;
        }
    }

    private static String join(List<String> values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(value);
        }
        return out.toString();
    }

    private static void onImageAvailable(ImageReader source) {
        Image image = null;
        try {
            image = source.acquireLatestImage();
            if (image == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            boolean needCopy;
            synchronized (FRAME_LOCK) {
                needCopy = snapshotPending || frame == null
                        || now - lastCopyAt >= FRAME_MIN_INTERVAL_MS;
            }
            if (!needCopy) {
                return;
            }
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            if (pixelStride <= 0 || rowStride <= 0) {
                return;
            }
            int rowPadding = Math.max(0, rowStride - pixelStride * width);
            int bitmapWidth = width + rowPadding / pixelStride;
            synchronized (FRAME_LOCK) {
                if (frame == null || frame.getWidth() != bitmapWidth
                        || frame.getHeight() != height) {
                    Bitmap fresh = Bitmap.createBitmap(bitmapWidth, height,
                            Bitmap.Config.ARGB_8888);
                    if (frame != null) {
                        frame.recycle();
                    }
                    frame = fresh;
                }
                buffer.rewind();
                frame.copyPixelsFromBuffer(buffer);
                frameSeq++;
                lastFrameAt = now;
                lastCopyAt = now;
                snapshotPending = false;
            }
        } catch (Throwable ignored) {
        } finally {
            if (image != null) {
                try {
                    image.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 在 FRAME_LOCK 内调用；frame 可能含 rowPadding，必要时裁成逻辑宽度。 */
    private static Bitmap copyFrameLocked() {
        if (frame == null) {
            return null;
        }
        if (frame.getWidth() == width && frame.getHeight() == height) {
            return frame.copy(Bitmap.Config.ARGB_8888, false);
        }
        Bitmap copy = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(copy);
        canvas.drawBitmap(frame, 0f, 0f, null);
        return copy;
    }

    private static void startAcceptLoop() {
        Thread accept = new Thread(() -> {
            while (running) {
                Socket socket;
                try {
                    ServerSocket current = server;
                    if (current == null) {
                        break;
                    }
                    socket = current.accept();
                } catch (Throwable t) {
                    if (!running) {
                        break;
                    }
                    continue;
                }
                try {
                    clients.execute(() -> handle(socket));
                } catch (Throwable t) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }, "droidhand-vscreen-http");
        accept.setDaemon(true);
        accept.start();
    }

    private static void startWatchdog() {
        Thread watchdog = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException e) {
                    return;
                }
                if (idleExitSeconds > 0
                        && SystemClock.elapsedRealtime() - lastActivityAt > idleExitSeconds * 1000L) {
                    shutdown("idle_timeout");
                }
            }
        }, "droidhand-vscreen-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private static void handle(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = client.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.trim().split("\\s+");
            if (parts.length < 2) {
                sendJson(out, 400, error("bad_request"));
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
                    sendJson(out, 431, error("headers_too_large"));
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }

            if (headers.containsKey("origin")) {
                sendJson(out, 403, error("origin_forbidden"));
                return;
            }

            int contentLength = 0;
            String rawLength = headers.get("content-length");
            if (rawLength != null) {
                try {
                    contentLength = Integer.parseInt(rawLength);
                } catch (NumberFormatException ignored) {
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY) {
                sendJson(out, 413, error("body_too_large"));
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
                sendJson(out, 400, error("incomplete_body"));
                return;
            }

            Uri uri = Uri.parse(target);
            String path = uri.getPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            String requiredMethod = requiredMethod(path);
            if (requiredMethod != null && !requiredMethod.equals(method)) {
                JSONObject wrongMethod = error("method_not_allowed");
                wrongMethod.put("allowed", requiredMethod);
                sendJson(out, 405, wrongMethod);
                return;
            }
            if (!"/ping".equals(path) && !authorized(headers)) {
                sendJson(out, 401, error("unauthorized"));
                return;
            }

            JSONObject body = new JSONObject();
            if (read > 0) {
                String text = new String(bodyBytes, StandardCharsets.UTF_8).trim();
                if (text.startsWith("{")) {
                    try {
                        body = new JSONObject(text);
                    } catch (Throwable t) {
                        sendJson(out, 400, error("invalid_json"));
                        return;
                    }
                }
            }

            switch (path) {
                case "/ping":
                    JSONObject ping = ok();
                    ping.put("service", "droidhand-vscreen");
                    ping.put("display_id", displayId);
                    sendJson(out, 200, ping);
                    return;
                case "/status":
                    sendJson(out, 200, statusJson());
                    return;
                case "/touch":
                    touchActivity();
                    JSONObject touched = ok();
                    touched.put("idle_remaining_s", idleRemainingSeconds());
                    sendJson(out, 200, touched);
                    return;
                case "/snapshot":
                    touchActivity();
                    snapshot(uri, body, out);
                    return;
                case "/launch":
                    touchActivity();
                    sendJson(out, 200, launchPackage(body, uri));
                    return;
                case "/input":
                    touchActivity();
                    sendJson(out, 200, inject(body, uri));
                    return;
                case "/destroy":
                    JSONObject destroyed = ok();
                    destroyed.put("display_id", displayId);
                    destroyed.put("destroyed", true);
                    sendJson(out, 200, destroyed);
                    scheduleShutdown("destroy_requested");
                    return;
                default:
                    JSONObject missing = error("not_found");
                    missing.put("path", path);
                    sendJson(out, 404, missing);
            }
        } catch (Throwable t) {
            rememberError(t);
        }
    }

    private static void rememberError(Throwable t) {
        lastErrorAt = System.currentTimeMillis();
        StringBuilder text = new StringBuilder(t.getClass().getSimpleName());
        text.append(": ").append(t.getMessage());
        StackTraceElement[] trace = t.getStackTrace();
        for (int i = 0; i < trace.length && i < 4; i++) {
            text.append(" @").append(trace[i]);
        }
        Throwable cause = t.getCause();
        if (cause != null && cause != t) {
            text.append(" cause=").append(cause.getClass().getSimpleName())
                    .append(": ").append(cause.getMessage());
        }
        lastError = text.toString();
    }

    private static boolean authorized(Map<String, String> headers) {
        if (token.isEmpty()) {
            return false;
        }
        String provided = headers.get("x-droidhand-vscreen");
        return token.equals(provided);
    }

    /** 查询/截图用 GET，动作/销毁/续命用 POST；未知路径返回 null。 */
    private static String requiredMethod(String path) {
        switch (path) {
            case "/ping":
            case "/status":
            case "/snapshot":
                return "GET";
            case "/launch":
            case "/input":
            case "/destroy":
            case "/touch":
                return "POST";
            default:
                return null;
        }
    }

    private static void touchActivity() {
        lastActivityAt = SystemClock.elapsedRealtime();
    }

    private static long idleRemainingSeconds() {
        if (idleExitSeconds <= 0) {
            return -1;
        }
        long elapsed = (SystemClock.elapsedRealtime() - lastActivityAt) / 1000L;
        return Math.max(0L, idleExitSeconds - elapsed);
    }

    private static JSONObject statusJson() throws org.json.JSONException {
        JSONObject result = ok();
        result.put("service", "droidhand-vscreen");
        result.put("active", running);
        result.put("display_id", displayId);
        result.put("width", width);
        result.put("height", height);
        result.put("density", density);
        result.put("port", port);
        result.put("pid", android.os.Process.myPid());
        result.put("uid", android.os.Process.myUid());
        result.put("core_id", coreId);
        result.put("started_at", startedAt);
        result.put("uptime_ms", startedAt == 0 ? 0 : System.currentTimeMillis() - startedAt);
        boolean hasFrame;
        long frameAt;
        long seq;
        synchronized (FRAME_LOCK) {
            hasFrame = frame != null;
            frameAt = lastFrameAt;
            seq = frameSeq;
        }
        result.put("frame_seq", seq);
        result.put("has_frame", hasFrame);
        result.put("frame_age_ms",
                hasFrame ? SystemClock.elapsedRealtime() - frameAt : -1);
        result.put("idle_exit_s", idleExitSeconds);
        result.put("idle_remaining_s", idleRemainingSeconds());
        result.put("missing_display_flags", missingFlags);
        result.put("last_error", lastError);
        result.put("last_error_at", lastErrorAt);
        result.put("display_state", displayState());
        result.put("interactive", isInteractive());
        return result;
    }

    private static void snapshot(Uri uri, JSONObject body, OutputStream out) throws Exception {
        SNAPSHOT_LOCK.acquire();
        try {
            Bitmap copy;
            synchronized (FRAME_LOCK) {
                snapshotPending = true;
                if (frame == null) {
                    sendJson(out, 200, error("frame_not_ready"));
                    return;
                }
                try {
                    copy = copyFrameLocked();
                } catch (Throwable t) {
                    copy = null;
                }
            }
            if (copy == null) {
                sendJson(out, 200, error("frame_copy_failed"));
                return;
            }
            try {
                int max = intParam(body, uri, "max", 0);
                if (max > 0 && Math.max(copy.getWidth(), copy.getHeight()) > max) {
                    float scale = max / (float) Math.max(copy.getWidth(), copy.getHeight());
                    int targetWidth = Math.max(1, Math.round(copy.getWidth() * scale));
                    int targetHeight = Math.max(1, Math.round(copy.getHeight() * scale));
                    Bitmap scaled = Bitmap.createScaledBitmap(copy, targetWidth, targetHeight, true);
                    if (scaled != copy) {
                        copy.recycle();
                        copy = scaled;
                    }
                }
                if (boolParam(body, uri, "grid", false)) {
                    try {
                        Bitmap gridded = ScreenGrid.draw(copy);
                        if (gridded != null && gridded != copy) {
                            copy.recycle();
                            copy = gridded;
                        }
                    } catch (Throwable t) {
                        rememberError(t);
                        JSONObject error = error("grid_failed");
                        error.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
                        sendJson(out, 200, error);
                        return;
                    }
                }
                String format = param(body, uri, "format");
                boolean jpeg = "jpg".equalsIgnoreCase(format) || "jpeg".equalsIgnoreCase(format);
                if (format.isEmpty()) {
                    jpeg = true;
                }
                int quality = Math.max(30, Math.min(intParam(body, uri, "quality", 85), 100));
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                boolean compressed = jpeg
                        ? copy.compress(Bitmap.CompressFormat.JPEG, quality, buffer)
                        : copy.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                int outWidth = copy.getWidth();
                int outHeight = copy.getHeight();
                if (!compressed) {
                    sendJson(out, 200, error("encode_failed"));
                    return;
                }
                byte[] bytes = buffer.toByteArray();
                if (boolParam(body, uri, "b64", false)) {
                    JSONObject result = ok();
                    result.put("mime", jpeg ? "image/jpeg" : "image/png");
                    result.put("width", outWidth);
                    result.put("height", outHeight);
                    result.put("display_id", displayId);
                    result.put("bytes", bytes.length);
                    result.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                    sendJson(out, 200, result);
                } else {
                    sendBytes(out, 200, jpeg ? "image/jpeg" : "image/png", bytes);
                }
            } finally {
                copy.recycle();
            }
        } finally {
            SNAPSHOT_LOCK.release();
        }
    }

    private static JSONObject launchPackage(JSONObject body, Uri uri) throws Exception {
        String component = param(body, uri, "component");
        String pkg = param(body, uri, "package");
        if (component.isEmpty() && !pkg.isEmpty()) {
            component = resolveComponent(pkg);
        }
        if (component.isEmpty()) {
            return error("missing_component");
        }
        if (!component.matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")) {
            return error("invalid_component");
        }
        ExecResult result = exec(8000L, "/system/bin/am", "start", "--user", "current",
                "--display", String.valueOf(displayId), "-n", component, "-f", "0x18000000");
        boolean ok = result.exit == 0 && !result.output.contains("Error")
                && !result.output.contains("Exception");
        JSONObject response = ok ? ok() : error("launch_failed");
        response.put("display_id", displayId);
        response.put("component", component);
        response.put("exit", result.exit);
        response.put("output", trim(result.output, 1200));
        return response;
    }

    private static String resolveComponent(String pkg) {
        try {
            ExecResult result = exec(5000L, "/system/bin/cmd", "package",
                    "resolve-activity", "--brief", "--user", "current",
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER", pkg);
            for (String line : result.output.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith(pkg + "/")
                        && trimmed.matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")) {
                    return trimmed;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static JSONObject inject(JSONObject body, Uri uri) throws Exception {
        String action = param(body, uri, "action").toLowerCase(Locale.ROOT);
        if (action.isEmpty()) {
            action = param(body, uri, "command").toLowerCase(Locale.ROOT);
        }
        ExecResult result;
        if ("tap".equals(action)) {
            int x = intParam(body, uri, "x", Integer.MIN_VALUE);
            int y = intParam(body, uri, "y", Integer.MIN_VALUE);
            if (!validPoint(x, y)) {
                return error("invalid_coordinates");
            }
            result = exec(6000L, "/system/bin/input", "-d", String.valueOf(displayId),
                    "tap", String.valueOf(x), String.valueOf(y));
        } else if ("longpress".equals(action) || "long_press".equals(action)) {
            int x = intParam(body, uri, "x", Integer.MIN_VALUE);
            int y = intParam(body, uri, "y", Integer.MIN_VALUE);
            if (!validPoint(x, y)) {
                return error("invalid_coordinates");
            }
            int duration = Math.max(500, Math.min(intParam(body, uri, "duration", 800), 3000));
            result = exec(8000L, "/system/bin/input", "-d", String.valueOf(displayId),
                    "swipe", String.valueOf(x), String.valueOf(y),
                    String.valueOf(x), String.valueOf(y), String.valueOf(duration));
        } else if ("swipe".equals(action)) {
            int x1 = intParam(body, uri, "x1", Integer.MIN_VALUE);
            int y1 = intParam(body, uri, "y1", Integer.MIN_VALUE);
            int x2 = intParam(body, uri, "x2", Integer.MIN_VALUE);
            int y2 = intParam(body, uri, "y2", Integer.MIN_VALUE);
            if (!validPoint(x1, y1) || !validPoint(x2, y2)) {
                return error("invalid_coordinates");
            }
            int duration = Math.max(50, Math.min(intParam(body, uri, "duration", 300), 3000));
            result = exec(8000L, "/system/bin/input", "-d", String.valueOf(displayId),
                    "swipe", String.valueOf(x1), String.valueOf(y1),
                    String.valueOf(x2), String.valueOf(y2), String.valueOf(duration));
        } else if ("key".equals(action)) {
            int code = keyCode(param(body, uri, "key"));
            if (code <= 0) {
                JSONObject unknown = error("unknown_key");
                unknown.put("supported", "back,home,recents,enter,delete,tab,escape,paste");
                return unknown;
            }
            result = exec(6000L, "/system/bin/input", "-d", String.valueOf(displayId),
                    "keyevent", String.valueOf(code));
        } else if ("text".equals(action)) {
            String text = param(body, uri, "text");
            if (text.isEmpty()) {
                return error("missing_text");
            }
            if (!text.matches("[\\x20-\\x7E]{1,500}")) {
                return error("text_requires_accessibility");
            }
            result = exec(6000L, "/system/bin/input", "-d", String.valueOf(displayId),
                    "text", text.replace(" ", "%s"));
        } else {
            JSONObject unknown = error("unknown_action");
            unknown.put("supported", "tap,longpress,swipe,key,text");
            return unknown;
        }
        JSONObject response = result.exit == 0 ? ok() : error("input_failed");
        response.put("action", action);
        response.put("display_id", displayId);
        response.put("exit", result.exit);
        response.put("output", trim(result.output, 800));
        return response;
    }

    private static boolean validPoint(int x, int y) {
        return x >= 0 && y >= 0 && x < width && y < height;
    }

    private static int keyCode(String name) {
        String key = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (key.matches("\\d{1,5}")) {
            return Integer.parseInt(key);
        }
        switch (key) {
            case "back":
                return 4;
            case "home":
                return 3;
            case "recents":
            case "recent":
                return 187;
            case "enter":
                return 66;
            case "delete":
            case "del":
                return 67;
            case "tab":
                return 61;
            case "escape":
            case "esc":
                return 111;
            case "paste":
                return 279;
            default:
                return -1;
        }
    }

    private static final class ExecResult {
        final int exit;
        final String output;

        ExecResult(int exit, String output) {
            this.exit = exit;
            this.output = output;
        }
    }

    private static ExecResult exec(long timeoutMs, String... argv) throws Exception {
        Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread readerThread = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[2048];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    if (output.size() < 16384) {
                        output.write(buffer, 0, Math.min(n, 16384 - output.size()));
                    }
                }
            } catch (IOException ignored) {
            }
        }, "droidhand-vscreen-exec");
        readerThread.setDaemon(true);
        readerThread.start();
        boolean ended = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!ended) {
            process.destroy();
        }
        readerThread.join(400L);
        String text;
        synchronized (output) {
            text = new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
        }
        return new ExecResult(ended ? process.exitValue() : -1, text);
    }

    private static void scheduleShutdown(String reason) {
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(250L);
            } catch (InterruptedException ignored) {
            }
            shutdown(reason);
        }, "droidhand-vscreen-destroy");
        thread.setDaemon(true);
        thread.start();
    }

    private static void shutdown(String reason) {
        synchronized (LIFECYCLE_LOCK) {
            if (!running) {
                return;
            }
            running = false;
        }
        try {
            ServerSocket current = server;
            server = null;
            if (current != null) {
                current.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (display != null) {
                display.release();
                display = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (reader != null) {
                reader.close();
                reader = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (frameThread != null) {
                frameThread.quitSafely();
                frameThread = null;
            }
        } catch (Throwable ignored) {
        }
        synchronized (FRAME_LOCK) {
            if (frame != null) {
                frame.recycle();
                frame = null;
            }
            snapshotPending = false;
            lastCopyAt = 0L;
        }
        try {
            ExecutorService pool = clients;
            clients = null;
            if (pool != null) {
                pool.shutdownNow();
            }
        } catch (Throwable ignored) {
        }
        System.exit(0);
    }

    // ------------------------------------------------------------------
    // 参数与 HTTP 工具
    // ------------------------------------------------------------------

    private static int intArg(String[] args, String key, int fallback) {
        for (int i = 0; i + 1 < args.length; i++) {
            if (key.equals(args[i])) {
                try {
                    return Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException e) {
                    return fallback;
                }
            }
            if (args[i].startsWith(key + "=")) {
                try {
                    return Integer.parseInt(args[i].substring(key.length() + 1));
                } catch (NumberFormatException e) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private static long longArg(String[] args, String key, long fallback) {
        for (int i = 0; i + 1 < args.length; i++) {
            if (key.equals(args[i])) {
                try {
                    return Long.parseLong(args[i + 1]);
                } catch (NumberFormatException e) {
                    return fallback;
                }
            }
            if (args[i].startsWith(key + "=")) {
                try {
                    return Long.parseLong(args[i].substring(key.length() + 1));
                } catch (NumberFormatException e) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private static String displayState() {
        try {
            if (display == null || display.getDisplay() == null) {
                return "unknown";
            }
            int state = display.getDisplay().getState();
            switch (state) {
                case Display.STATE_ON:
                    return "on";
                case Display.STATE_OFF:
                    return "off";
                case Display.STATE_DOZE:
                    return "doze";
                case Display.STATE_DOZE_SUSPEND:
                    return "doze_suspend";
                default:
                    return "state_" + state;
            }
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static boolean isInteractive() {
        try {
            PowerManager manager =
                    (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return manager != null && manager.isInteractive();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String randomToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return out.toString();
    }

    private static String param(JSONObject body, Uri uri, String key) {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object value = body.opt(key);
            return value instanceof String ? (String) value : String.valueOf(value);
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

    private static String trim(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static JSONObject ok() {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", true);
        } catch (Throwable ignored) {
        }
        return result;
    }

    private static JSONObject error(String code) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", false);
            result.put("error", code);
        } catch (Throwable ignored) {
        }
        return result;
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

    private static void sendJson(OutputStream out, int code, JSONObject object)
            throws IOException {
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
            default:
                return "Internal Server Error";
        }
    }
}
