package com.local.droidhand;

import android.app.ActivityOptions;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 独立虚拟屏核心（V1.3 / Wave 1-3）。
 *
 * <p>由 droidhand.py 通过 priv（Shizuku shell）以 app_process 启动，运行在 uid 2000：
 * shell 持有 CAPTURE_VIDEO_OUTPUT / INTERNAL_SYSTEM_WINDOW / ADD_TRUSTED_DISPLAY，
 * 只有它才能创建能被其他 App 使用的 PUBLIC 虚拟屏并把应用启动到副屏。
 *
 * <p>特性：
 * - 单进程多槽位（最多 3 个 DisplaySlot），每槽位隔离锁、ImageReader、paddedFrame、编码缓存；
 * - 复用单个 paddedFrame + Canvas 一步完成去 padding / crop / downscale，降低峰值内存；
 * - Keep-Alive（2500ms 空闲超时、单连接最多 100 请求、TCP_NODELAY、单写合并、304 空包体）；
 * - 进程内 IActivityManager.startActivityAsUser 反射直启动（保留 am start 兜底）；
 * - 进程内 KeyCharacterMap 文本注入、pinch/drag/curved swipe/metaState/display 0 按键；
 * - uid 2000 剪贴板读写、应用快捷方式查询、专用无障碍 IME 租约切换与自动恢复。
 */
public final class VsCore {

    public static final String BOOTSTRAP_PREFIX = "DROIDHAND_VSCREEN_BOOTSTRAP ";
    public static final String STARTED_PREFIX = "DROIDHAND_VSCREEN_STARTED ";
    public static final String ERROR_PREFIX = "DROIDHAND_VSCREEN_ERROR ";

    private static final String TAG = "DroidHandVs";
    private static final String DISPLAY_NAME = "DroidHand-VScreen";
    private static final String DROIDHAND_IME_ID = "com.local.droidhand/.DroidHandImeService";
    private static final String PREV_IME_FILE = "/data/local/tmp/droidhand_prev_ime";
    private static final int DEFAULT_WIDTH = 1080;
    private static final int DEFAULT_HEIGHT = 2340;
    private static final int DEFAULT_DPI = 420;
    private static final int FAST_WIDTH = 720;
    private static final int FAST_HEIGHT = 1560;
    private static final int FAST_DPI = 280;
    private static final int MAX_SLOTS = 3;
    private static final int MAX_BODY = 1024 * 1024;
    private static final int MAX_LINE = 16 * 1024;
    private static final int MAX_DIMENSION = 2560;
    private static final long MAX_PIXELS = 4_000_000L;
    private static final int MAX_CLIPBOARD_CHARS = 65536;
    private static final long HEADER_TIMEOUT_MS = 5000L;
    private static final long BODY_TIMEOUT_MS = 5000L;
    private static final long TOTAL_TIMEOUT_MS = 25000L;
    private static final long KEEPALIVE_IDLE_MS = 2500L;
    private static final int MAX_KEEPALIVE_REQUESTS = 100;
    private static final int MERGED_WRITE_LIMIT = 512 * 1024;
    private static final long FIRST_FRAME_WAIT_MS = 1500L;
    private static final long SNAPSHOT_LOCK_WAIT_MS = 3000L;
    private static final Pattern DISPLAY_HEADER_PATTERN =
            Pattern.compile("^Display #(\\d+)\\b");
    private static final Pattern PAYMENT_SHORTCUT_PATTERN =
            Pattern.compile("(付款|收款|转账|扫一扫|pay|wallet|transfer)", Pattern.CASE_INSENSITIVE);
    private static final int GRANT_FLAGS_MASK =
            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    // 保留类级 FRAME_LOCK（默认槽位兜底锁，各 DisplaySlot 拥有独立隔离 FRAME_LOCK）
    private static final Object FRAME_LOCK = new Object();
    private static final Object LIFECYCLE_LOCK = new Object();
    private static final Object SLOTS_LOCK = new Object();
    private static final Object INPUT_LOCK = new Object();
    private static final Object IME_LOCK = new Object();
    private static final AtomicInteger inFlight = new AtomicInteger(0);
    private static final Map<Integer, DisplaySlot> SLOTS = new LinkedHashMap<>();

    private static Context context;
    private static DisplayManager displayManager;
    private static DisplayManager.DisplayListener displayListener;
    private static ThreadPoolExecutor clientPool;
    private static ServerSocket server;
    private static LocalServerSocket instanceLockSocket;
    private static Handler mainHandler;
    private static ScheduledExecutorService imeWatchdog;
    private static ScheduledFuture<?> imeRestoreFuture;

    private static int defaultWidth = DEFAULT_WIDTH;
    private static int defaultHeight = DEFAULT_HEIGHT;
    private static int defaultDensity = DEFAULT_DPI;
    private static int maxSlots = MAX_SLOTS;
    private static String defaultPreset = "";
    private static boolean defaultIndependentPower = false;
    private static volatile int primaryDisplayId = -1;
    private static int port = -1;
    private static String token = "";
    private static String coreId = "";
    private static long idleExitSeconds;
    private static volatile boolean running;
    private static volatile long lastActivityAt;
    private static volatile String lastError = "";
    private static volatile long lastErrorAt;
    private static long startedAt;
    private static volatile String startupStage = "START";

    private static String previousIme = "";
    private static long imeLeaseExpiresAt = 0L;

    /** 单个虚拟屏槽位，资源与锁完全隔离。 */
    private static final class DisplaySlot {
        final Object FRAME_LOCK = new Object();
        final Semaphore snapshotLock = new Semaphore(1);
        final int slotWidth;
        final int slotHeight;
        final int slotDensity;
        final boolean independentPower;

        int displayId = -1;
        VirtualDisplay virtualDisplay;
        ImageReader reader;
        HandlerThread frameThread;
        String missingFlags = "";
        boolean trustedDisplay;
        boolean ownFocus;
        boolean degradedFallback;
        String degradedReason = "";
        volatile boolean displayPaused;
        volatile boolean idleSurface;
        volatile boolean destroyed;

        Image pendingImage;
        Bitmap paddedFrame;
        int paddedFrameStrideWidth;
        byte[] fallbackStaging;
        Bitmap workBitmap;
        Canvas workCanvas;
        Bitmap dhashBitmap;
        Canvas dhashCanvas;
        int[] dhashPixels;

        long frameSeq;
        volatile long lastFrameAt;

        String encodedCacheKey;
        byte[] encodedBytes;
        String encodedMime;
        String encodedETag;
        String encodedDHash;
        int encodedOutWidth;
        int encodedOutHeight;

        DisplaySlot(int width, int height, int density, boolean independentPower) {
            this.slotWidth = width;
            this.slotHeight = height;
            this.slotDensity = density;
            this.independentPower = independentPower;
        }
    }

    private VsCore() {
    }

    public static void main(String[] args) {
        boolean launch = false;
        boolean serverMode = false;
        for (String arg : args) {
            if ("--launch".equals(arg)) {
                launch = true;
            } else if ("--server".equals(arg)) {
                serverMode = true;
            }
        }
        if (launch == serverMode) {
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
            if ("--launch".equals(arg) || "--server".equals(arg)) {
                continue;
            }
            if ("--independent-power".equals(arg)) {
                command.add(arg);
                continue;
            }
            if ("--width".equals(arg) || "--height".equals(arg)
                    || "--dpi".equals(arg) || "--idle-exit".equals(arg)
                    || "--preset".equals(arg) || "--max-slots".equals(arg)) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("MISSING_ARG_VALUE " + arg);
                }
                command.add(arg);
                command.add(args[++i]);
                continue;
            }
            if (arg.startsWith("--width=") || arg.startsWith("--height=")
                    || arg.startsWith("--dpi=") || arg.startsWith("--idle-exit=")
                    || arg.startsWith("--preset=") || arg.startsWith("--max-slots=")) {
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
                try {
                    child.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readBootstrap(Process child, long timeoutMs) throws Exception {
        InputStream input = child.getInputStream();
        ByteArrayOutputStream logs = new ByteArrayOutputStream();
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        final String eofSentinel = new String("<<EOF>>");
        Thread readerThread = new Thread(() -> {
            try (InputStream in = input) {
                ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
                int b;
                while ((b = in.read()) != -1) {
                    if (b == '\n') {
                        lines.offer(new String(lineBuf.toByteArray(), StandardCharsets.UTF_8));
                        lineBuf.reset();
                    } else if (b != '\r' && lineBuf.size() < 4096) {
                        lineBuf.write(b);
                    }
                }
                if (lineBuf.size() > 0) {
                    lines.offer(new String(lineBuf.toByteArray(), StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
            } finally {
                lines.offer(eofSentinel);
            }
        }, "droidhand-vscreen-bootstrap");
        readerThread.setDaemon(true);
        readerThread.start();

        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0L) {
                break;
            }
            String raw = lines.poll(remaining, TimeUnit.MILLISECONDS);
            if (raw == null) {
                break;
            }
            if (raw == eofSentinel) {
                throw new IOException("CORE_EXITED " + logText(logs));
            }
            String text = raw.trim();
            if (text.startsWith(BOOTSTRAP_PREFIX)) {
                return text.substring(BOOTSTRAP_PREFIX.length());
            }
            if (text.startsWith(ERROR_PREFIX)) {
                throw new IOException(text.substring(ERROR_PREFIX.length()).trim());
            }
            if (!text.isEmpty() && logs.size() < 8192) {
                byte[] bytes = (text + "\n").getBytes(StandardCharsets.UTF_8);
                logs.write(bytes, 0, Math.min(bytes.length, 8192 - logs.size()));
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
        defaultPreset = strArg(args, "--preset", "").trim().toLowerCase(Locale.ROOT);
        boolean fastPreset = "fast".equals(defaultPreset);
        int baseWidth = fastPreset ? FAST_WIDTH : DEFAULT_WIDTH;
        int baseHeight = fastPreset ? FAST_HEIGHT : DEFAULT_HEIGHT;
        int baseDpi = fastPreset ? FAST_DPI : DEFAULT_DPI;
        if (!defaultPreset.isEmpty() && !fastPreset && !"default".equals(defaultPreset)) {
            throw new IllegalArgumentException("UNKNOWN_PRESET " + defaultPreset);
        }

        defaultWidth = hasArg(args, "--width") ? intArg(args, "--width", baseWidth) : baseWidth;
        defaultHeight = hasArg(args, "--height") ? intArg(args, "--height", baseHeight) : baseHeight;
        defaultDensity = hasArg(args, "--dpi") ? intArg(args, "--dpi", baseDpi) : baseDpi;
        idleExitSeconds = longArg(args, "--idle-exit", 0L);
        maxSlots = intArg(args, "--max-slots", MAX_SLOTS);
        defaultIndependentPower = hasFlag(args, "--independent-power");

        validateDisplayParams(defaultWidth, defaultHeight, defaultDensity);
        if (maxSlots < 1 || maxSlots > MAX_SLOTS) {
            throw new IllegalArgumentException("INVALID_MAX_SLOTS " + maxSlots);
        }

        startupStage = "SINGLETON";
        try {
            instanceLockSocket = new LocalServerSocket(
                    "droidhand_vscore_" + android.os.Process.myUid());
        } catch (IOException e) {
            throw new IllegalStateException("ALREADY_RUNNING", e);
        }

        startupStage = "LOOPER";
        if (Looper.getMainLooper() == null) {
            try {
                Looper.prepareMainLooper();
            } catch (IllegalStateException already) {
                // 已经有主 Looper，继续。
            }
        }
        mainHandler = new Handler(Looper.getMainLooper());
        startupStage = "SHARED_MEM";
        initApplicationSharedMemoryIfNeeded();
        startupStage = "CONTEXT";
        context = systemContext();
        // DisplayManagerService 校验 createVirtualDisplay 的 packageName 必须属于调用 uid。
        // 系统 Context 的包名是 android(uid 1000)，而本进程是 shell(2000)，要用 shell 包上下文。
        String ownerPackage = android.os.Process.myUid() == 2000 ? "com.android.shell" : "android";
        try {
            Context pkgContext = context.createPackageContext(ownerPackage, 0);
            if (pkgContext != null) {
                context = pkgContext;
            }
        } catch (Throwable t) {
            rememberError(t);
        }
        String actualPkg = "";
        try {
            actualPkg = context.getPackageName();
        } catch (Throwable ignored) {
        }
        if (!ownerPackage.equals(actualPkg)) {
            context = wrapPackageContext(context, ownerPackage);
        }

        loadPersistedPreviousIme();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                restoreImeIfNeeded();
            } catch (Throwable ignored) {
            }
        }, "droidhand-ime-shutdown-hook"));

        startupStage = "DISPLAY";
        initDisplayManager();
        running = true;
        DisplaySlot firstSlot = createDisplaySlot(
                defaultWidth, defaultHeight, defaultDensity, defaultIndependentPower);
        primaryDisplayId = firstSlot.displayId;

        startupStage = "TOKEN";
        token = randomToken();
        coreId = UUID.randomUUID().toString();
        startupStage = "LISTENER";
        server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        port = server.getLocalPort();
        lastActivityAt = SystemClock.elapsedRealtime();
        startedAt = System.currentTimeMillis();
        clientPool = new ThreadPoolExecutor(
                4,
                16,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32),
                r -> {
                    Thread t = new Thread(r, "droidhand-vscreen-worker");
                    t.setDaemon(true);
                    return t;
                });
        imeWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "droidhand-ime-watchdog");
            t.setDaemon(true);
            return t;
        });

        startAcceptLoop();
        startWatchdog();

        JSONObject boot = statusJson(primaryDisplayId);
        boot.put("token", token);
        System.out.println(BOOTSTRAP_PREFIX + boot);
        System.out.flush();
        // 父进程读完 bootstrap 后管道不再有人读；服务端后续只走 HTTP 并脱离原 stdout/stderr FD。
        System.setOut(new PrintStream(nullStream()));
        System.setErr(new PrintStream(nullStream()));
        redirectStdFdsToDevNull();
        Looper.loop();
    }

    private static void validateDisplayParams(int w, int h, int dpi) {
        if (w < 320 || h < 320 || w > MAX_DIMENSION || h > MAX_DIMENSION
                || (long) w * h > MAX_PIXELS) {
            throw new IllegalArgumentException("INVALID_SIZE " + w + "x" + h
                    + " (max " + MAX_DIMENSION + " per side, " + MAX_PIXELS + " pixels)");
        }
        if (dpi < 120 || dpi > 640) {
            throw new IllegalArgumentException("INVALID_DPI " + dpi);
        }
    }

    private static void redirectStdFdsToDevNull() {
        FileDescriptor devNull = null;
        try {
            devNull = Os.open("/dev/null", OsConstants.O_RDWR, 0);
            Os.dup2(devNull, 1);
            Os.dup2(devNull, 2);
        } catch (Throwable ignored) {
        } finally {
            if (devNull != null) {
                try {
                    Os.close(devNull);
                } catch (Throwable ignored) {
                }
            }
        }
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

    private static Context wrapPackageContext(Context base, final String ownerPackage) {
        return new ContextWrapper(base) {
            @Override
            public String getPackageName() {
                return ownerPackage;
            }

            @Override
            public String getOpPackageName() {
                return ownerPackage;
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }
        };
    }

    /**
     * Android 17 / HyperOS 4 兼容：app_process 独立进程缺少 ApplicationSharedMemory 初始化，
     * 直接调 ActivityThread.systemMain()/DisplayManager 会抛出 ApplicationSharedMemory not initialized
     * 并导致虚拟屏创建失败（DISPLAY_GONE）。此处通过反射提前初始化（低版本无此类时静默跳过）。
     */
    private static void initApplicationSharedMemoryIfNeeded() {
        try {
            Class<?> cls = Class.forName("com.android.internal.os.ApplicationSharedMemory");
            try {
                Method getInst = cls.getMethod("getInstance");
                if (getInst.invoke(null) != null) {
                    return;
                }
            } catch (Throwable ignored) {
                // 未初始化时 getInstance() 会抛 IllegalStateException，继续创建并挂载。
            }
            Method create = cls.getMethod("create");
            Object mem = create.invoke(null);
            if (mem != null) {
                Method setInst = cls.getMethod("setInstance", cls);
                setInst.invoke(null, mem);
            }
        } catch (ClassNotFoundException ignored) {
            // Android 14 及以下不存在此类。
        } catch (Throwable t) {
            rememberError(t);
        }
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
                Constructor<?> constructor = activityThread.getDeclaredConstructor();
                constructor.setAccessible(true);
                thread = constructor.newInstance();
                setInstanceBoolean(thread, "mSystemThread", true);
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

    private static void setInstanceBoolean(Object target, String name, boolean value)
            throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                Field field = cls.getDeclaredField(name);
                field.setAccessible(true);
                field.setBoolean(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void initDisplayManager() {
        displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager == null) {
            throw new IllegalStateException("DISPLAY_MANAGER_UNAVAILABLE");
        }
        displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int id) {
            }

            @Override
            public void onDisplayRemoved(int id) {
                if (!running) {
                    return;
                }
                final DisplaySlot target;
                synchronized (SLOTS_LOCK) {
                    target = SLOTS.get(id);
                }
                if (target != null) {
                    Thread t = new Thread(() -> destroySlot(id, "display_removed"),
                            "droidhand-vscreen-removed");
                    t.setDaemon(true);
                    t.start();
                }
            }

            @Override
            public void onDisplayChanged(int id) {
            }
        };
        try {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        } catch (Throwable t) {
            rememberError(t);
        }
    }

    private static DisplaySlot createDisplaySlot(int w, int h, int dpi, boolean independentPower)
            throws Exception {
        validateDisplayParams(w, h, dpi);
        synchronized (SLOTS_LOCK) {
            if (SLOTS.size() >= maxSlots) {
                throw new IllegalStateException("SLOT_LIMIT_REACHED");
            }
        }
        final DisplaySlot slot = new DisplaySlot(w, h, dpi, independentPower);
        slot.reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        slot.frameThread = new HandlerThread("droidhand-vscreen-frames");
        slot.frameThread.start();
        Handler frameHandler = new Handler(slot.frameThread.getLooper());
        slot.reader.setOnImageAvailableListener(src -> onImageAvailable(slot, src), frameHandler);

        VirtualDisplay.Callback displayCallback = new VirtualDisplay.Callback() {
            @Override
            public void onPaused() {
                slot.displayPaused = true;
            }

            @Override
            public void onResumed() {
                slot.displayPaused = false;
            }

            @Override
            public void onStopped() {
                slot.displayPaused = true;
                if (running && slot.displayId > 0) {
                    final int stoppedId = slot.displayId;
                    Thread t = new Thread(() -> destroySlot(stoppedId, "display_stopped"),
                            "droidhand-vscreen-stopped");
                    t.setDaemon(true);
                    t.start();
                }
            }
        };

        List<String> absent = new ArrayList<>();
        int supportsTouch = flag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", absent);
        int destroyContent = flag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", absent);
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | supportsTouch
                | destroyContent;

        boolean trusted = false;
        try {
            trusted = context.checkSelfPermission("android.permission.ADD_TRUSTED_DISPLAY")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
        }
        int trustedFlag = 0;
        int ownFocusFlag = 0;
        if (trusted) {
            trustedFlag = flag("VIRTUAL_DISPLAY_FLAG_TRUSTED", absent);
            flags |= trustedFlag;
            if (Build.VERSION.SDK_INT >= 34) {
                ownFocusFlag = flag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS", absent);
                flags |= ownFocusFlag;
            }
        }

        int ownDisplayGroupFlag = 0;
        int alwaysUnlockedFlag = 0;
        if (independentPower) {
            ownDisplayGroupFlag = flag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", absent);
            flags |= ownDisplayGroupFlag;
            boolean canAlwaysUnlock = false;
            try {
                canAlwaysUnlock = context.checkSelfPermission(
                        "android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY")
                        == PackageManager.PERMISSION_GRANTED;
            } catch (Throwable ignored) {
            }
            if (canAlwaysUnlock) {
                alwaysUnlockedFlag = flag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", absent);
                flags |= alwaysUnlockedFlag;
            }
        }
        slot.missingFlags = join(absent);

        VirtualDisplay createdVd = null;
        try {
            createdVd = displayManager.createVirtualDisplay(DISPLAY_NAME, w, h, dpi,
                    slot.reader.getSurface(), flags, displayCallback, mainHandler);
        } catch (SecurityException | IllegalArgumentException denied) {
            rememberError(denied);
            // 阶段 1：先回退独立电源组标志（ownDisplayGroup / alwaysUnlocked）
            if ((flags & (ownDisplayGroupFlag | alwaysUnlockedFlag)) != 0) {
                flags &= ~(ownDisplayGroupFlag | alwaysUnlockedFlag);
                try {
                    createdVd = displayManager.createVirtualDisplay(DISPLAY_NAME, w, h, dpi,
                            slot.reader.getSurface(), flags, displayCallback, mainHandler);
                } catch (SecurityException | IllegalArgumentException denied2) {
                    rememberError(denied2);
                    createdVd = null;
                }
            }
            // 阶段 2：仅丢弃 OWN_FOCUS，尽量保留 TRUSTED（避免连带失去高信任度注入权限）
            if (createdVd == null && ownFocusFlag != 0 && (flags & ownFocusFlag) != 0) {
                flags &= ~ownFocusFlag;
                slot.degradedFallback = true;
                slot.degradedReason = "own_focus_dropped";
                try {
                    createdVd = displayManager.createVirtualDisplay(DISPLAY_NAME, w, h, dpi,
                            slot.reader.getSurface(), flags, displayCallback, mainHandler);
                } catch (SecurityException | IllegalArgumentException denied3) {
                    rememberError(denied3);
                    createdVd = null;
                }
            }
            // 阶段 3：最后才丢弃 TRUSTED 回退到普通 public 显示，并显式标记降级
            if (createdVd == null && trustedFlag != 0 && (flags & trustedFlag) != 0) {
                flags &= ~(trustedFlag | ownFocusFlag);
                slot.degradedFallback = true;
                slot.degradedReason = "trusted_and_own_focus_dropped";
                try {
                    createdVd = displayManager.createVirtualDisplay(DISPLAY_NAME, w, h, dpi,
                            slot.reader.getSurface(), flags, displayCallback, mainHandler);
                } catch (SecurityException | IllegalArgumentException denied4) {
                    releaseSlotResources(slot);
                    throw denied4;
                }
            }
            if (createdVd == null) {
                releaseSlotResources(slot);
                throw denied;
            }
        }

        slot.trustedDisplay = trustedFlag != 0 && (flags & trustedFlag) != 0;
        slot.ownFocus = ownFocusFlag != 0 && (flags & ownFocusFlag) != 0;
        if (trusted && !slot.trustedDisplay && !slot.degradedFallback) {
            slot.degradedFallback = true;
            slot.degradedReason = "trusted_flag_unavailable";
        } else if (trusted && Build.VERSION.SDK_INT >= 34 && !slot.ownFocus
                && !slot.degradedFallback) {
            slot.degradedFallback = true;
            slot.degradedReason = "own_focus_flag_unavailable";
        }

        if (createdVd == null) {
            releaseSlotResources(slot);
            throw new IllegalStateException("DISPLAY_CREATE_NULL");
        }
        slot.virtualDisplay = createdVd;
        Display created = createdVd.getDisplay();
        slot.displayId = created == null ? -1 : created.getDisplayId();
        if (slot.displayId <= 0) {
            releaseSlotResources(slot);
            throw new IllegalStateException("DISPLAY_CREATE_INVALID_ID");
        }

        synchronized (SLOTS_LOCK) {
            if (SLOTS.size() >= maxSlots) {
                releaseSlotResources(slot);
                throw new IllegalStateException("SLOT_LIMIT_REACHED");
            }
            SLOTS.put(slot.displayId, slot);
            if (primaryDisplayId <= 0) {
                primaryDisplayId = slot.displayId;
            }
        }
        return slot;
    }

    private static void releaseSlotResources(DisplaySlot slot) {
        if (slot == null) {
            return;
        }
        slot.destroyed = true;
        try {
            if (slot.virtualDisplay != null) {
                slot.virtualDisplay.release();
                slot.virtualDisplay = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (slot.reader != null) {
                slot.reader.close();
                slot.reader = null;
            }
        } catch (Throwable ignored) {
        }
        synchronized (slot.FRAME_LOCK) {
            if (slot.pendingImage != null) {
                try {
                    slot.pendingImage.close();
                } catch (Throwable ignored) {
                }
                slot.pendingImage = null;
            }
            slot.FRAME_LOCK.notifyAll();
        }
        boolean locked = false;
        try {
            locked = slot.snapshotLock.tryAcquire(1500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            if (locked) {
                try {
                    if (slot.paddedFrame != null && !slot.paddedFrame.isRecycled()) {
                        slot.paddedFrame.recycle();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    if (slot.workBitmap != null && !slot.workBitmap.isRecycled()) {
                        slot.workBitmap.recycle();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    if (slot.dhashBitmap != null && !slot.dhashBitmap.isRecycled()) {
                        slot.dhashBitmap.recycle();
                    }
                } catch (Throwable ignored) {
                }
            }
            slot.paddedFrame = null;
            slot.workBitmap = null;
            slot.workCanvas = null;
            slot.dhashBitmap = null;
            slot.dhashCanvas = null;
            slot.fallbackStaging = null;
            slot.encodedBytes = null;
            slot.encodedCacheKey = null;
        } finally {
            if (locked) {
                slot.snapshotLock.release();
            }
        }
        try {
            if (slot.frameThread != null) {
                slot.frameThread.quitSafely();
                slot.frameThread = null;
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean destroySlot(int targetDisplayId, String reason) {
        DisplaySlot removed;
        boolean emptyNow;
        synchronized (SLOTS_LOCK) {
            removed = SLOTS.remove(targetDisplayId);
            if (removed == null) {
                return false;
            }
            if (targetDisplayId == primaryDisplayId) {
                primaryDisplayId = SLOTS.isEmpty() ? -1 : SLOTS.keySet().iterator().next();
            }
            emptyNow = SLOTS.isEmpty();
        }
        releaseSlotResources(removed);
        if (emptyNow && running) {
            shutdown(reason);
        }
        return true;
    }

    private static DisplaySlot resolveSlot(int requestedDisplayId) {
        synchronized (SLOTS_LOCK) {
            int target = requestedDisplayId > 0 ? requestedDisplayId : primaryDisplayId;
            if (target <= 0) {
                return null;
            }
            return SLOTS.get(target);
        }
    }

    private static int resolveRequestedDisplayId(JSONObject body, Uri uri)
            throws InvalidParameterException {
        int id = intParam(body, uri, "display_id", -1);
        if (id < 0) {
            id = intParam(body, uri, "display", -1);
        }
        return id;
    }

    private static int flag(String name, List<String> absent) {
        try {
            Field field = DisplayManager.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(null);
        } catch (Throwable t) {
            absent.add(name);
            switch (name) {
                case "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH":
                    return 1 << 6;
                case "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL":
                    return 1 << 8;
                case "VIRTUAL_DISPLAY_FLAG_TRUSTED":
                    return 1 << 10;
                case "VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP":
                    return 1 << 11;
                case "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED":
                    return 1 << 12;
                case "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS":
                    return 1 << 14;
                default:
                    return 0;
            }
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

    private static void onImageAvailable(DisplaySlot slot, ImageReader source) {
        Image next = null;
        try {
            next = source.acquireLatestImage();
            if (next == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            Image previous;
            synchronized (slot.FRAME_LOCK) {
                previous = slot.pendingImage;
                slot.pendingImage = next;
                next = null;
                slot.frameSeq++;
                slot.lastFrameAt = now;
                slot.FRAME_LOCK.notifyAll();
            }
            if (previous != null) {
                try {
                    previous.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            rememberError(t);
        } finally {
            if (next != null) {
                try {
                    next.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 复用单一 paddedFrame 把 Image 零/低拷贝更新到内存；
     * 返回 paddedFrame 中实际有效画面像素区（可能是 strideWidth 含右侧 padding）。
     */
    private static void updatePaddedFrame(DisplaySlot slot, Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) {
            throw new IllegalStateException("NO_IMAGE_PLANES");
        }
        Image.Plane plane = planes[0];
        ByteBuffer buffer = plane.getBuffer();
        if (buffer == null) {
            throw new IllegalStateException("NO_IMAGE_BUFFER");
        }
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int rowBytes = slot.slotWidth * 4;
        if (pixelStride != 4 || rowStride < rowBytes) {
            throw new IllegalStateException("INVALID_STRIDE pixel=" + pixelStride
                    + " row=" + rowStride + " width=" + slot.slotWidth);
        }

        int stridePixels = (rowStride % 4 == 0) ? (rowStride / 4) : slot.slotWidth;
        int fullNeeded = rowStride * slot.slotHeight;
        int minNeeded = (slot.slotHeight - 1) * rowStride + rowBytes;
        buffer.rewind();
        if (buffer.capacity() < minNeeded) {
            throw new IllegalStateException("BUFFER_TOO_SMALL capacity="
                    + buffer.capacity() + " needed=" + minNeeded);
        }

        boolean directStrideCopy = (rowStride % 4 == 0) && (buffer.capacity() >= fullNeeded);
        int targetBmpWidth = directStrideCopy ? stridePixels : slot.slotWidth;
        if (slot.paddedFrame == null
                || slot.paddedFrame.isRecycled()
                || slot.paddedFrame.getWidth() != targetBmpWidth
                || slot.paddedFrame.getHeight() != slot.slotHeight) {
            if (slot.paddedFrame != null && !slot.paddedFrame.isRecycled()) {
                slot.paddedFrame.recycle();
            }
            slot.paddedFrame = Bitmap.createBitmap(
                    targetBmpWidth, slot.slotHeight, Bitmap.Config.ARGB_8888);
            slot.paddedFrameStrideWidth = targetBmpWidth;
        }

        if (directStrideCopy) {
            if (buffer.remaining() < fullNeeded) {
                buffer.limit(fullNeeded);
            }
            slot.paddedFrame.copyPixelsFromBuffer(buffer);
        } else {
            int packedSize = rowBytes * slot.slotHeight;
            if (slot.fallbackStaging == null || slot.fallbackStaging.length != packedSize) {
                slot.fallbackStaging = new byte[packedSize];
            }
            for (int y = 0; y < slot.slotHeight; y++) {
                buffer.position(y * rowStride);
                buffer.get(slot.fallbackStaging, y * rowBytes, rowBytes);
            }
            slot.paddedFrame.copyPixelsFromBuffer(ByteBuffer.wrap(slot.fallbackStaging));
        }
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
                    try {
                        socket.setTcpNoDelay(true);
                    } catch (Throwable ignored) {
                    }
                } catch (Throwable t) {
                    if (!running) {
                        break;
                    }
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ie) {
                        break;
                    }
                    continue;
                }
                ThreadPoolExecutor pool = clientPool;
                if (pool == null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                    break;
                }
                try {
                    pool.execute(() -> handle(socket));
                } catch (RejectedExecutionException rejected) {
                    try (Socket s = socket) {
                        s.setSoTimeout(500);
                        sendJson(s.getOutputStream(), 503, error("server_busy"));
                    } catch (Throwable ignored) {
                    }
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
                long sleepMs = 1000L;
                if (idleExitSeconds > 0) {
                    long idleLimitMs = idleExitSeconds * 1000L;
                    long elapsedMs = SystemClock.elapsedRealtime() - lastActivityAt;
                    long remainingMs = idleLimitMs - elapsedMs;
                    if (remainingMs <= 0L) {
                        if (inFlight.get() == 0) {
                            shutdown("idle_timeout");
                            return;
                        }
                        sleepMs = 100L;
                    } else {
                        sleepMs = Math.max(50L, Math.min(2000L, remainingMs));
                    }
                }
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "droidhand-vscreen-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private static final class InvalidParameterException extends Exception {
        InvalidParameterException(String message) {
            super(message);
        }
    }

    private static final class LineTooLongException extends IOException {
        LineTooLongException() {
            super("line_too_long");
        }
    }

    private static int remainingMs(long deadlineMs) {
        long rem = deadlineMs - SystemClock.elapsedRealtime();
        if (rem <= 0L) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE, rem);
    }

    private static boolean shouldKeepAlive(boolean isHttp11, Map<String, String> headers, int reqCount) {
        if (!isHttp11 || !running || reqCount + 1 >= MAX_KEEPALIVE_REQUESTS) {
            return false;
        }
        String conn = headers.get("connection");
        if (conn != null && "close".equalsIgnoreCase(conn.trim())) {
            return false;
        }
        ThreadPoolExecutor pool = clientPool;
        return pool != null && pool.getQueue().isEmpty() && pool.getActiveCount() < 12;
    }

    private static void handle(Socket socket) {
        inFlight.incrementAndGet();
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
                long firstReadTimeout = reqCount == 0 ? HEADER_TIMEOUT_MS : KEEPALIVE_IDLE_MS;
                client.setSoTimeout((int) firstReadTimeout);

                String requestLine;
                try {
                    requestLine = readLine(in);
                } catch (LineTooLongException e) {
                    sendJson(out, 400, error("bad_request"));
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
                    sendJson(out, 400, error("bad_request"));
                    return;
                }
                String method = parts[0].toUpperCase(Locale.ROOT);
                String target = parts[1];
                String httpVersion = parts.length == 3 ? parts[2].toUpperCase(Locale.ROOT) : "HTTP/1.0";
                boolean isHttp11 = "HTTP/1.1".equals(httpVersion);

                Map<String, String> headers = new HashMap<>();
                int headerBytes = requestLine.length();
                while (true) {
                    int rem = remainingMs(headerDeadline);
                    if (rem <= 0) {
                        throw new SocketTimeoutException("header_timeout");
                    }
                    client.setSoTimeout(rem);
                    String line;
                    try {
                        line = readLine(in);
                    } catch (LineTooLongException e) {
                        sendJson(out, 431, error("headers_too_large"));
                        return;
                    }
                    if (line == null || line.isEmpty()) {
                        break;
                    }
                    headerBytes += line.length();
                    if (headerBytes > 4 * MAX_LINE) {
                        sendJson(out, 431, error("headers_too_large"));
                        return;
                    }
                    int colon = line.indexOf(':');
                    if (colon <= 0) {
                        sendJson(out, 400, error("bad_request"));
                        return;
                    }
                    String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String val = line.substring(colon + 1).trim();
                    if (("host".equals(key)
                            || "content-length".equals(key)
                            || "transfer-encoding".equals(key)
                            || "x-droidhand-vscreen".equals(key))
                            && headers.containsKey(key)) {
                        sendJson(out, 400, error("duplicate_header"));
                        return;
                    }
                    headers.put(key, val);
                }

                if (headers.containsKey("origin")) {
                    sendJson(out, 403, error("origin_forbidden"));
                    return;
                }
                if (headers.containsKey("referer") || hasSecFetchHeader(headers)) {
                    sendJson(out, 403, error("browser_request_forbidden"));
                    return;
                }

                String host = headers.get("host");
                if (host == null || host.isEmpty()) {
                    sendJson(out, 400, error("missing_host"));
                    return;
                }
                if (!isAllowedHost(host)) {
                    sendJson(out, 403, error("invalid_host"));
                    return;
                }

                String transferEncoding = headers.get("transfer-encoding");
                if (transferEncoding != null && !transferEncoding.isEmpty()) {
                    sendJson(out, 501, error("transfer_encoding_unsupported"));
                    return;
                }

                Uri uri;
                try {
                    uri = Uri.parse(target);
                } catch (Throwable t) {
                    sendJson(out, 400, error("bad_request"));
                    return;
                }
                String path = uri.getPath();
                if (path == null || path.isEmpty()) {
                    path = "/";
                }

                boolean isPublicPing = "/ping".equals(path) && "GET".equals(method);
                if (!isPublicPing && !authorized(headers)) {
                    sendJson(out, 401, error("unauthorized"));
                    return;
                }

                String requiredMethod = requiredMethod(path);
                if (requiredMethod == null) {
                    JSONObject missing = error("not_found");
                    missing.put("path", path);
                    sendJson(out, 404, missing);
                    return;
                }
                if ("GET_OR_POST".equals(requiredMethod)) {
                    if (!"GET".equals(method) && !"POST".equals(method)) {
                        JSONObject wrongMethod = error("method_not_allowed");
                        wrongMethod.put("allowed", "GET, POST");
                        sendJson(out, 405, wrongMethod);
                        return;
                    }
                } else if (!requiredMethod.equals(method)) {
                    JSONObject wrongMethod = error("method_not_allowed");
                    wrongMethod.put("allowed", requiredMethod);
                    sendJson(out, 405, wrongMethod);
                    return;
                }

                int contentLength = 0;
                String rawLength = headers.get("content-length");
                if (rawLength != null) {
                    if (!rawLength.matches("\\d+")) {
                        sendJson(out, 400, error("invalid_content_length"));
                        return;
                    }
                    long parsedLength;
                    try {
                        parsedLength = Long.parseLong(rawLength);
                    } catch (NumberFormatException e) {
                        sendJson(out, 413, error("body_too_large"));
                        return;
                    }
                    if (parsedLength < 0L) {
                        sendJson(out, 400, error("invalid_content_length"));
                        return;
                    }
                    if (parsedLength > MAX_BODY) {
                        sendJson(out, 413, error("body_too_large"));
                        return;
                    }
                    contentLength = (int) parsedLength;
                }

                byte[] bodyBytes = new byte[contentLength];
                int read = 0;
                if (contentLength > 0) {
                    long bodyDeadline = Math.min(totalDeadline,
                            SystemClock.elapsedRealtime() + BODY_TIMEOUT_MS);
                    while (read < contentLength) {
                        int rem = remainingMs(bodyDeadline);
                        if (rem <= 0) {
                            throw new SocketTimeoutException("body_timeout");
                        }
                        client.setSoTimeout(rem);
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
                }

                JSONObject body = new JSONObject();
                if (contentLength > 0) {
                    String text = new String(bodyBytes, StandardCharsets.UTF_8).trim();
                    if (!text.startsWith("{") || !text.endsWith("}")) {
                        sendJson(out, 400, error("invalid_json"));
                        return;
                    }
                    try {
                        body = new JSONObject(text);
                    } catch (Throwable t) {
                        sendJson(out, 400, error("invalid_json"));
                        return;
                    }
                }

                int routeRem = remainingMs(totalDeadline);
                if (routeRem <= 0) {
                    throw new SocketTimeoutException("request_timeout");
                }
                client.setSoTimeout(routeRem);

                boolean keepAlive = shouldKeepAlive(isHttp11, headers, reqCount);
                boolean continueLoop;
                try {
                    continueLoop = route(method, path, uri, headers, body, out, keepAlive);
                } catch (InvalidParameterException invalidParam) {
                    JSONObject err = error("invalid_parameter");
                    err.put("detail", invalidParam.getMessage());
                    sendJson(out, 400, err);
                    return;
                }
                if (!continueLoop) {
                    return;
                }
            }
        } catch (SocketTimeoutException timeout) {
            rememberError(timeout);
            sendJsonSafe(out, 408, error("request_timeout"));
        } catch (Throwable t) {
            if (reqCount == 0 || running) {
                rememberError(t);
            }
            sendJsonSafe(out, 500, error("internal_error"));
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private static boolean route(String method, String path, Uri uri, Map<String, String> headers,
                                 JSONObject body, OutputStream out, boolean keepAlive)
            throws Exception {
        switch (path) {
            case "/ping": {
                JSONObject ping = ok();
                ping.put("service", "droidhand-vscreen");
                ping.put("display_id", primaryDisplayId);
                synchronized (SLOTS_LOCK) {
                    ping.put("slots_count", SLOTS.size());
                }
                return sendJsonKeepAlive(out, 200, ping, keepAlive);
            }
            case "/status": {
                int reqDisplay = resolveRequestedDisplayId(body, uri);
                return sendJsonKeepAlive(out, 200, statusJson(reqDisplay), keepAlive);
            }
            case "/touch": {
                touchActivity();
                JSONObject touched = ok();
                touched.put("idle_remaining_s", idleRemainingSeconds());
                return sendJsonKeepAlive(out, 200, touched, keepAlive);
            }
            case "/snapshot":
                touchActivity();
                return snapshot(uri, headers, body, out, keepAlive);
            case "/wait_settle": {
                touchActivity();
                JSONObject res = waitSettle(uri, body);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/launch": {
                touchActivity();
                JSONObject res = launchPackage(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/start_activity": {
                touchActivity();
                JSONObject res = startActivityEndpoint(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/input": {
                touchActivity();
                JSONObject res = inject(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/clipboard": {
                touchActivity();
                JSONObject res = "GET".equals(method)
                        ? clipboardGet()
                        : clipboardSet(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/shortcuts": {
                touchActivity();
                JSONObject res = getShortcuts(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/ime/switch": {
                touchActivity();
                JSONObject res = imeSwitch(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/ime/restore": {
                touchActivity();
                JSONObject res = imeRestore();
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/ime/status": {
                JSONObject res = imeStatusJson();
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/policy": {
                JSONObject res = ProtectedPackages.exportPolicyJson(null);
                return sendJsonKeepAlive(out, 200, res, keepAlive);
            }
            case "/policy/sync": {
                touchActivity();
                JSONObject res = syncPolicyEndpoint(body);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/slots": {
                JSONObject res = slotsListJson();
                return sendJsonKeepAlive(out, 200, res, keepAlive);
            }
            case "/slot/create": {
                touchActivity();
                JSONObject res = slotCreate(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/slot/destroy": {
                touchActivity();
                JSONObject res = slotDestroy(body, uri);
                boolean hasMore;
                synchronized (SLOTS_LOCK) {
                    hasMore = !SLOTS.isEmpty();
                }
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive && hasMore);
            }
            case "/slot/idle": {
                touchActivity();
                JSONObject res = slotIdle(body, uri);
                return sendJsonKeepAlive(out, statusForResponse(res), res, keepAlive);
            }
            case "/destroy": {
                JSONObject destroyed = ok();
                destroyed.put("display_id", primaryDisplayId);
                destroyed.put("core_id", coreId);
                destroyed.put("destroyed", true);
                sendJson(out, 200, destroyed);
                scheduleShutdown("destroy_requested");
                return false;
            }
            default: {
                JSONObject missing = error("not_found");
                missing.put("path", path);
                sendJson(out, 404, missing);
                return false;
            }
        }
    }

    private static boolean hasSecFetchHeader(Map<String, String> headers) {
        for (String key : headers.keySet()) {
            if (key.startsWith("sec-fetch-")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllowedHost(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        if ("127.0.0.1".equals(h)) {
            return true;
        }
        return port > 0 && ("127.0.0.1:" + port).equals(h);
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
            case "missing_package":
            case "invalid_package":
                return 400;
            case "unauthorized":
                return 401;
            case "origin_forbidden":
            case "browser_request_forbidden":
            case "invalid_host":
            case "protected_package_blocked":
            case "uri_scheme_forbidden":
            case "action_forbidden":
            case "vscreen_app_not_allowed":
            case "main_display_input_forbidden":
                return 403;
            case "not_found":
            case "display_not_found":
                return 404;
            case "method_not_allowed":
                return 405;
            case "request_timeout":
                return 408;
            case "slot_limit_reached":
            case "app_active_on_main_display":
            case "launched_on_wrong_display":
                return 409;
            case "body_too_large":
            case "clipboard_too_large":
                return 413;
            case "headers_too_large":
                return 431;
            case "internal_error":
                return 500;
            case "transfer_encoding_unsupported":
                return 501;
            case "server_busy":
            case "screenshot_busy":
            case "accessibility_service_not_connected":
                return 503;
            default:
                return 200;
        }
    }

    private static void rememberError(Throwable t) {
        if (t == null) {
            return;
        }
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
        if (token == null || token.isEmpty()) {
            return false;
        }
        String provided = headers.get("x-droidhand-vscreen");
        if (provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    /** 查询/截图用 GET，动作/销毁/续命/策略同步用 POST；未知路径返回 null。 */
    private static String requiredMethod(String path) {
        switch (path) {
            case "/ping":
            case "/status":
            case "/snapshot":
            case "/wait_settle":
            case "/shortcuts":
            case "/ime/status":
            case "/policy":
            case "/slots":
                return "GET";
            case "/clipboard":
                return "GET_OR_POST";
            case "/launch":
            case "/start_activity":
            case "/input":
            case "/destroy":
            case "/touch":
            case "/ime/switch":
            case "/ime/restore":
            case "/policy/sync":
            case "/slot/create":
            case "/slot/destroy":
            case "/slot/idle":
                return "POST";
            default:
                return null;
        }
    }

    private static JSONObject syncPolicyEndpoint(JSONObject body) {
        boolean allowlistMode = body != null && body.optBoolean("vscreen_allowlist_mode", false);
        List<String> allowlist = readStringArray(body, "vscreen_allowlist");
        List<String> extraProtected = readStringArray(body, "extra_protected");
        List<String> extraBlocked = readStringArray(body, "extra_blocked");
        ProtectedPackages.applyRuntimePolicy(allowlistMode, allowlist, extraProtected, extraBlocked);
        return ProtectedPackages.exportPolicyJson(null);
    }

    private static List<String> readStringArray(JSONObject body, String key) {
        List<String> out = new ArrayList<>();
        if (body == null || key == null) {
            return out;
        }
        JSONArray arr = body.optJSONArray(key);
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            String item = arr.optString(i, "").trim();
            if (!item.isEmpty()) {
                out.add(item);
            }
        }
        return out;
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

    private static JSONObject slotSummaryJson(DisplaySlot slot) throws JSONException {
        JSONObject item = new JSONObject();
        item.put("display_id", slot.displayId);
        item.put("width", slot.slotWidth);
        item.put("height", slot.slotHeight);
        item.put("density", slot.slotDensity);
        item.put("independent_power", slot.independentPower);
        item.put("paused", slot.displayPaused);
        item.put("idle_surface", slot.idleSurface);
        item.put("display_state", displayState(slot));
        boolean hasFrame;
        long frameAt;
        long seq;
        synchronized (slot.FRAME_LOCK) {
            hasFrame = slot.pendingImage != null || slot.paddedFrame != null;
            frameAt = slot.lastFrameAt;
            seq = slot.frameSeq;
        }
        item.put("frame_seq", seq);
        item.put("has_frame", hasFrame);
        item.put("frame_age_ms", hasFrame ? SystemClock.elapsedRealtime() - frameAt : -1);
        item.put("missing_display_flags", slot.missingFlags);
        item.put("trusted_display", slot.trustedDisplay);
        item.put("own_focus", slot.ownFocus);
        item.put("degraded_fallback", slot.degradedFallback);
        item.put("degraded_reason", slot.degradedReason);
        return item;
    }

    private static JSONObject slotsListJson() throws JSONException {
        JSONObject res = ok();
        res.put("max_slots", maxSlots);
        res.put("primary_display_id", primaryDisplayId);
        JSONArray arr = new JSONArray();
        synchronized (SLOTS_LOCK) {
            for (DisplaySlot slot : SLOTS.values()) {
                arr.put(slotSummaryJson(slot));
            }
        }
        res.put("count", arr.length());
        res.put("slots", arr);
        return res;
    }

    private static JSONObject statusJson(int requestedDisplayId) throws JSONException {
        JSONObject result = ok();
        result.put("service", "droidhand-vscreen");
        result.put("active", running);
        DisplaySlot slot = resolveSlot(requestedDisplayId);
        if (slot != null) {
            result.put("display_id", slot.displayId);
            result.put("width", slot.slotWidth);
            result.put("height", slot.slotHeight);
            result.put("density", slot.slotDensity);
            boolean hasFrame;
            long frameAt;
            long seq;
            synchronized (slot.FRAME_LOCK) {
                hasFrame = slot.pendingImage != null || slot.paddedFrame != null;
                frameAt = slot.lastFrameAt;
                seq = slot.frameSeq;
            }
            result.put("frame_seq", seq);
            result.put("has_frame", hasFrame);
            result.put("frame_age_ms", hasFrame ? SystemClock.elapsedRealtime() - frameAt : -1);
            result.put("missing_display_flags", slot.missingFlags);
            result.put("trusted_display", slot.trustedDisplay);
            result.put("own_focus", slot.ownFocus);
            result.put("degraded_fallback", slot.degradedFallback);
            result.put("degraded_reason", slot.degradedReason);
            result.put("display_paused", slot.displayPaused);
            result.put("idle_surface", slot.idleSurface);
            result.put("display_state", displayState(slot));
        } else {
            result.put("display_id", primaryDisplayId);
            result.put("width", defaultWidth);
            result.put("height", defaultHeight);
            result.put("density", defaultDensity);
            result.put("frame_seq", 0);
            result.put("has_frame", false);
            result.put("frame_age_ms", -1);
            result.put("missing_display_flags", "");
            result.put("trusted_display", false);
            result.put("own_focus", false);
            result.put("degraded_fallback", false);
            result.put("degraded_reason", "");
            result.put("display_paused", false);
            result.put("idle_surface", false);
            result.put("display_state", "unknown");
        }
        result.put("port", port);
        result.put("pid", android.os.Process.myPid());
        result.put("uid", android.os.Process.myUid());
        result.put("core_id", coreId);
        result.put("started_at", startedAt);
        result.put("uptime_ms", startedAt == 0 ? 0 : System.currentTimeMillis() - startedAt);
        result.put("idle_exit_s", idleExitSeconds);
        result.put("idle_remaining_s", idleRemainingSeconds());
        result.put("last_error", lastError);
        result.put("last_error_at", lastErrorAt);
        result.put("interactive", isInteractive());
        result.put("max_slots", maxSlots);
        result.put("preset", defaultPreset);
        result.put("independent_power", defaultIndependentPower);
        JSONArray slotsArr = new JSONArray();
        synchronized (SLOTS_LOCK) {
            for (DisplaySlot s : SLOTS.values()) {
                slotsArr.put(slotSummaryJson(s));
            }
        }
        result.put("slots", slotsArr);
        synchronized (IME_LOCK) {
            long rem = imeLeaseExpiresAt > 0L
                    ? Math.max(0L, imeLeaseExpiresAt - SystemClock.elapsedRealtime())
                    : 0L;
            result.put("ime_lease_remaining_ms", rem);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // 多槽位管理
    // ------------------------------------------------------------------

    private static JSONObject slotCreate(JSONObject body, Uri uri) throws Exception {
        String preset = param(body, uri, "preset").trim().toLowerCase(Locale.ROOT);
        boolean fast = "fast".equals(preset);
        int baseW = fast ? FAST_WIDTH : defaultWidth;
        int baseH = fast ? FAST_HEIGHT : defaultHeight;
        int baseDpi = fast ? FAST_DPI : defaultDensity;
        int w = hasParam(body, uri, "width") ? intParam(body, uri, "width", baseW) : baseW;
        int h = hasParam(body, uri, "height") ? intParam(body, uri, "height", baseH) : baseH;
        int dpi = hasParam(body, uri, "dpi") ? intParam(body, uri, "dpi", baseDpi) : baseDpi;
        boolean indep = boolParam(body, uri, "independent_power", defaultIndependentPower);
        try {
            validateDisplayParams(w, h, dpi);
        } catch (IllegalArgumentException e) {
            throw new InvalidParameterException(e.getMessage());
        }
        try {
            DisplaySlot created = createDisplaySlot(w, h, dpi, indep);
            JSONObject res = ok();
            res.put("created", true);
            res.put("port", port);
            res.put("pid", android.os.Process.myPid());
            res.put("core_id", coreId);
            res.put("display_id", created.displayId);
            res.put("width", created.slotWidth);
            res.put("height", created.slotHeight);
            res.put("density", created.slotDensity);
            res.put("independent_power", created.independentPower);
            synchronized (SLOTS_LOCK) {
                res.put("slots_count", SLOTS.size());
            }
            return res;
        } catch (IllegalStateException e) {
            if ("SLOT_LIMIT_REACHED".equals(e.getMessage())) {
                JSONObject err = error("slot_limit_reached");
                err.put("max_slots", maxSlots);
                return err;
            }
            throw e;
        }
    }

    private static JSONObject slotDestroy(JSONObject body, Uri uri) throws Exception {
        int requested = resolveRequestedDisplayId(body, uri);
        int targetId = requested > 0 ? requested : primaryDisplayId;
        if (targetId <= 0) {
            return error("display_not_found");
        }
        DisplaySlot removed;
        int remaining;
        synchronized (SLOTS_LOCK) {
            removed = SLOTS.remove(targetId);
            if (removed == null) {
                JSONObject err = error("display_not_found");
                err.put("display_id", targetId);
                return err;
            }
            if (targetId == primaryDisplayId) {
                primaryDisplayId = SLOTS.isEmpty() ? -1 : SLOTS.keySet().iterator().next();
            }
            remaining = SLOTS.size();
        }
        releaseSlotResources(removed);
        JSONObject res = ok();
        res.put("display_id", targetId);
        res.put("destroyed", true);
        res.put("remaining_slots", remaining);
        res.put("primary_display_id", primaryDisplayId);
        if (remaining == 0) {
            scheduleShutdown("last_slot_destroyed");
        }
        return res;
    }

    private static JSONObject slotIdle(JSONObject body, Uri uri) throws Exception {
        int requested = resolveRequestedDisplayId(body, uri);
        DisplaySlot slot = resolveSlot(requested);
        if (slot == null) {
            JSONObject err = error("display_not_found");
            err.put("display_id", requested);
            return err;
        }
        boolean idle = boolParam(body, uri, "idle", true);
        if (slot.virtualDisplay == null) {
            return error("display_not_found");
        }
        slot.virtualDisplay.setSurface(idle ? null : slot.reader.getSurface());
        slot.idleSurface = idle;
        JSONObject res = ok();
        res.put("display_id", slot.displayId);
        res.put("idle_surface", idle);
        return res;
    }

    // ------------------------------------------------------------------
    // 截图与帧等待
    // ------------------------------------------------------------------

    private static JSONObject waitSettle(Uri uri, JSONObject body) throws Exception {
        int requested = resolveRequestedDisplayId(body, uri);
        DisplaySlot slot = resolveSlot(requested);
        if (slot == null) {
            return error("display_not_found");
        }
        int quietMs = Math.max(0, Math.min(intParam(body, uri, "quiet_ms", 180), 5000));
        int timeoutMs = Math.max(50, Math.min(intParam(body, uri, "timeout_ms", 1500), 25000));
        long afterSeq = longParam(body, uri, "after_seq", 0L);

        long start = SystemClock.elapsedRealtime();
        long deadline = start + timeoutMs;
        boolean settled = false;
        long seq;
        long frameAt;
        synchronized (slot.FRAME_LOCK) {
            while (running) {
                long now = SystemClock.elapsedRealtime();
                seq = slot.frameSeq;
                frameAt = slot.lastFrameAt;
                long quietFor = frameAt > 0L ? (now - frameAt) : 0L;
                boolean seqOk = afterSeq <= 0L || seq > afterSeq;
                if (seqOk && frameAt > 0L && quietFor >= quietMs) {
                    settled = true;
                    break;
                }
                long remTotal = deadline - now;
                if (remTotal <= 0L) {
                    break;
                }
                long waitFor = remTotal;
                if (seqOk && frameAt > 0L) {
                    waitFor = Math.min(remTotal, Math.max(1L, quietMs - quietFor));
                }
                try {
                    slot.FRAME_LOCK.wait(waitFor);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            seq = slot.frameSeq;
            frameAt = slot.lastFrameAt;
        }
        long elapsed = SystemClock.elapsedRealtime() - start;
        JSONObject res = ok();
        res.put("display_id", slot.displayId);
        res.put("settled", settled);
        res.put("timed_out", !settled);
        res.put("frame_seq", seq);
        res.put("quiet_ms", quietMs);
        res.put("elapsed_ms", elapsed);
        res.put("frame_age_ms", frameAt > 0L ? SystemClock.elapsedRealtime() - frameAt : -1L);
        return res;
    }

    private static Rect parseCrop(String cropStr, int maxW, int maxH) throws InvalidParameterException {
        if (cropStr == null || cropStr.isEmpty()) {
            return new Rect(0, 0, maxW, maxH);
        }
        String[] parts = cropStr.split(",");
        if (parts.length != 4) {
            throw new InvalidParameterException("crop must be x1,y1,x2,y2");
        }
        try {
            int x1 = Math.max(0, Math.min(Integer.parseInt(parts[0].trim()), maxW));
            int y1 = Math.max(0, Math.min(Integer.parseInt(parts[1].trim()), maxH));
            int x2 = Math.max(0, Math.min(Integer.parseInt(parts[2].trim()), maxW));
            int y2 = Math.max(0, Math.min(Integer.parseInt(parts[3].trim()), maxH));
            if (x1 >= x2 || y1 >= y2) {
                throw new InvalidParameterException("crop rectangle is empty");
            }
            return new Rect(x1, y1, x2, y2);
        } catch (NumberFormatException e) {
            throw new InvalidParameterException("crop coordinates must be integers");
        }
    }

    private static String computeDHash(DisplaySlot slot, Bitmap src) {
        if (src == null || src.isRecycled()) {
            return "";
        }
        if (slot.dhashBitmap == null || slot.dhashBitmap.isRecycled()) {
            slot.dhashBitmap = Bitmap.createBitmap(9, 8, Bitmap.Config.ARGB_8888);
            slot.dhashCanvas = new Canvas(slot.dhashBitmap);
            slot.dhashPixels = new int[72];
        }
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        slot.dhashCanvas.drawBitmap(src,
                new Rect(0, 0, src.getWidth(), src.getHeight()),
                new Rect(0, 0, 9, 8), paint);
        slot.dhashBitmap.getPixels(slot.dhashPixels, 0, 9, 0, 0, 9, 8);
        long hash = 0L;
        int bit = 0;
        for (int y = 0; y < 8; y++) {
            int rowOffset = y * 9;
            for (int x = 0; x < 8; x++) {
                int p1 = slot.dhashPixels[rowOffset + x];
                int p2 = slot.dhashPixels[rowOffset + x + 1];
                int l1 = (((p1 >> 16) & 0xff) * 77 + ((p1 >> 8) & 0xff) * 150 + (p1 & 0xff) * 29) >> 8;
                int l2 = (((p2 >> 16) & 0xff) * 77 + ((p2 >> 8) & 0xff) * 150 + (p2 & 0xff) * 29) >> 8;
                if (l1 > l2) {
                    hash |= (1L << bit);
                }
                bit++;
            }
        }
        return String.format(Locale.ROOT, "%016x", hash);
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

    private static boolean snapshot(Uri uri, Map<String, String> headers, JSONObject body,
                                    OutputStream out, boolean keepAlive) throws Exception {
        int requestedDisplay = resolveRequestedDisplayId(body, uri);
        DisplaySlot slot = resolveSlot(requestedDisplay);
        if (slot == null) {
            return sendJsonKeepAlive(out, 404, error("display_not_found"), keepAlive);
        }

        int max = intParam(body, uri, "max", 0);
        if (max < 0) {
            throw new InvalidParameterException("max must be >= 0");
        }
        boolean grid = boolParam(body, uri, "grid", false);
        String format = param(body, uri, "format");
        boolean jpeg = "jpg".equalsIgnoreCase(format) || "jpeg".equalsIgnoreCase(format);
        if (format.isEmpty()) {
            jpeg = true;
        }
        int quality = Math.max(30, Math.min(intParam(body, uri, "quality", 85), 100));
        boolean b64 = boolParam(body, uri, "b64", false);
        String cropParam = param(body, uri, "crop").trim();
        Rect cropRect = parseCrop(cropParam, slot.slotWidth, slot.slotHeight);
        long sinceSeq = longParam(body, uri, "since_seq", 0L);
        String ifNoneMatch = headers == null ? "" : headers.get("if-none-match");

        if (!slot.snapshotLock.tryAcquire(SNAPSHOT_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            sendJson(out, 503, error("screenshot_busy"));
            return false;
        }
        try {
            if (slot.destroyed) {
                return sendJsonKeepAlive(out, 404, error("display_not_found"), keepAlive);
            }
            Image imageToConsume = null;
            long activeSeq;
            synchronized (slot.FRAME_LOCK) {
                long deadline = SystemClock.elapsedRealtime() + FIRST_FRAME_WAIT_MS;
                while (slot.frameSeq == 0 && running && !slot.destroyed) {
                    long remaining = deadline - SystemClock.elapsedRealtime();
                    if (remaining <= 0L) {
                        break;
                    }
                    try {
                        slot.FRAME_LOCK.wait(remaining);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (slot.destroyed) {
                    return sendJsonKeepAlive(out, 404, error("display_not_found"), keepAlive);
                }
                activeSeq = slot.frameSeq;
                if (slot.pendingImage != null) {
                    imageToConsume = slot.pendingImage;
                    slot.pendingImage = null;
                } else if (slot.paddedFrame == null || slot.paddedFrame.isRecycled()) {
                    return sendJsonKeepAlive(out, 200, error("frame_not_ready"), keepAlive);
                }
            }

            String paramsKey = slot.displayId + ":" + cropRect.left + "," + cropRect.top + ","
                    + cropRect.right + "," + cropRect.bottom + ":" + max + ":" + grid + ":"
                    + (jpeg ? "jpg" : "png") + ":" + quality;
            String fullCacheKey = activeSeq + ":" + paramsKey;

            // 若无待消费新帧，先检查编码缓存与 304
            if (imageToConsume == null && fullCacheKey.equals(slot.encodedCacheKey)
                    && slot.encodedBytes != null) {
                if (etagMatches(ifNoneMatch, slot.encodedETag)
                        || (sinceSeq > 0L && sinceSeq == activeSeq)) {
                    Map<String, String> h304 = snapshotHeaders(
                            slot, slot.encodedOutWidth, slot.encodedOutHeight,
                            activeSeq, slot.encodedETag, slot.encodedDHash);
                    return sendNotModified(out, h304, keepAlive);
                }
                if (b64) {
                    JSONObject result = ok();
                    result.put("mime", slot.encodedMime);
                    result.put("width", slot.encodedOutWidth);
                    result.put("height", slot.encodedOutHeight);
                    result.put("screen_width", slot.slotWidth);
                    result.put("screen_height", slot.slotHeight);
                    result.put("display_id", slot.displayId);
                    result.put("frame_seq", activeSeq);
                    result.put("etag", stripTag(slot.encodedETag));
                    result.put("dhash", slot.encodedDHash);
                    result.put("bytes", slot.encodedBytes.length);
                    result.put("base64", Base64.encodeToString(slot.encodedBytes, Base64.NO_WRAP));
                    return sendJsonKeepAlive(out, 200, result, keepAlive);
                }
                Map<String, String> h200 = snapshotHeaders(
                        slot, slot.encodedOutWidth, slot.encodedOutHeight,
                        activeSeq, slot.encodedETag, slot.encodedDHash);
                return sendBytes(out, 200, slot.encodedMime, slot.encodedBytes, h200, keepAlive);
            }

            if (imageToConsume != null) {
                try {
                    updatePaddedFrame(slot, imageToConsume);
                } catch (Throwable t) {
                    rememberError(t);
                    return sendJsonKeepAlive(out, 200, error("frame_copy_failed"), keepAlive);
                } finally {
                    try {
                        imageToConsume.close();
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (slot.paddedFrame == null || slot.paddedFrame.isRecycled()) {
                return sendJsonKeepAlive(out, 200, error("frame_copy_failed"), keepAlive);
            }

            int srcW = cropRect.width();
            int srcH = cropRect.height();
            int outWidth = srcW;
            int outHeight = srcH;
            if (max > 0 && Math.max(srcW, srcH) > max) {
                float scale = max / (float) Math.max(srcW, srcH);
                outWidth = Math.max(1, Math.round(srcW * scale));
                outHeight = Math.max(1, Math.round(srcH * scale));
            }

            if (slot.workBitmap == null
                    || slot.workBitmap.isRecycled()
                    || slot.workBitmap.getWidth() != outWidth
                    || slot.workBitmap.getHeight() != outHeight) {
                if (slot.workBitmap != null && !slot.workBitmap.isRecycled()) {
                    slot.workBitmap.recycle();
                }
                slot.workBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
                slot.workCanvas = new Canvas(slot.workBitmap);
            }

            Paint drawPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
            drawPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
            slot.workCanvas.drawBitmap(slot.paddedFrame, cropRect,
                    new Rect(0, 0, outWidth, outHeight), drawPaint);

            Bitmap encodeSource = slot.workBitmap;
            if (grid) {
                try {
                    Bitmap gridded = ScreenGrid.draw(slot.workBitmap);
                    if (gridded != null) {
                        encodeSource = gridded;
                    }
                } catch (Throwable t) {
                    rememberError(t);
                    JSONObject err = error("grid_failed");
                    err.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
                    return sendJsonKeepAlive(out, 200, err, keepAlive);
                }
            }

            try {
                String dhash = computeDHash(slot, encodeSource);
                ByteArrayOutputStream buffer = new ByteArrayOutputStream(32 * 1024);
                boolean compressed = jpeg
                        ? encodeSource.compress(Bitmap.CompressFormat.JPEG, quality, buffer)
                        : encodeSource.compress(Bitmap.CompressFormat.PNG, 100, buffer);
                if (!compressed) {
                    return sendJsonKeepAlive(out, 200, error("encode_failed"), keepAlive);
                }
                byte[] bytes = buffer.toByteArray();
                String mime = jpeg ? "image/jpeg" : "image/png";
                String etag = "\"" + slot.displayId + "-" + activeSeq + "-"
                        + Integer.toHexString(paramsKey.hashCode()) + "\"";

                slot.encodedCacheKey = fullCacheKey;
                slot.encodedBytes = bytes;
                slot.encodedMime = mime;
                slot.encodedETag = etag;
                slot.encodedDHash = dhash;
                slot.encodedOutWidth = outWidth;
                slot.encodedOutHeight = outHeight;

                if (etagMatches(ifNoneMatch, etag) || (sinceSeq > 0L && sinceSeq == activeSeq)) {
                    Map<String, String> h304 = snapshotHeaders(
                            slot, outWidth, outHeight, activeSeq, etag, dhash);
                    return sendNotModified(out, h304, keepAlive);
                }
                if (b64) {
                    JSONObject result = ok();
                    result.put("mime", mime);
                    result.put("width", outWidth);
                    result.put("height", outHeight);
                    result.put("screen_width", slot.slotWidth);
                    result.put("screen_height", slot.slotHeight);
                    result.put("display_id", slot.displayId);
                    result.put("frame_seq", activeSeq);
                    result.put("etag", stripTag(etag));
                    result.put("dhash", dhash);
                    result.put("bytes", bytes.length);
                    result.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                    return sendJsonKeepAlive(out, 200, result, keepAlive);
                }
                Map<String, String> h200 = snapshotHeaders(
                        slot, outWidth, outHeight, activeSeq, etag, dhash);
                return sendBytes(out, 200, mime, bytes, h200, keepAlive);
            } finally {
                if (encodeSource != slot.workBitmap && !encodeSource.isRecycled()) {
                    encodeSource.recycle();
                }
            }
        } finally {
            slot.snapshotLock.release();
        }
    }

    private static Map<String, String> snapshotHeaders(DisplaySlot slot, int outW, int outH,
                                                       long seq, String etag, String dhash) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-DroidHand-Width", String.valueOf(outW));
        h.put("X-DroidHand-Height", String.valueOf(outH));
        h.put("X-DroidHand-Screen-Width", String.valueOf(slot.slotWidth));
        h.put("X-DroidHand-Screen-Height", String.valueOf(slot.slotHeight));
        h.put("X-Frame-Seq", String.valueOf(seq));
        if (dhash != null && !dhash.isEmpty()) {
            h.put("X-DroidHand-DHash", dhash);
        }
        if (etag != null && !etag.isEmpty()) {
            h.put("ETag", etag);
        }
        return h;
    }

    // ------------------------------------------------------------------
    // 应用启动与快捷方式（IActivityManager 反射 + am start 兜底）
    // ------------------------------------------------------------------

    private static JSONObject launchPackage(JSONObject body, Uri uri) throws Exception {
        int requestedDisplay = resolveRequestedDisplayId(body, uri);
        DisplaySlot slot = resolveSlot(requestedDisplay);
        if (slot == null) {
            return error("display_not_found");
        }
        String component = param(body, uri, "component");
        String pkg = param(body, uri, "package");
        if (!pkg.isEmpty() && ProtectedPackages.isBlockedOrProtected(pkg)) {
            JSONObject blocked = error("protected_package_blocked");
            blocked.put("package", pkg);
            return blocked;
        }
        if (component.isEmpty() && !pkg.isEmpty()) {
            component = resolveComponent(pkg);
        }
        if (component.isEmpty()) {
            return error("missing_component");
        }
        if (!component.matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")) {
            return error("invalid_component");
        }
        int slash = component.indexOf('/');
        String targetPkg = slash > 0 ? component.substring(0, slash) : pkg;
        if (ProtectedPackages.isBlockedOrProtected(targetPkg)) {
            JSONObject blocked = error("protected_package_blocked");
            blocked.put("package", targetPkg);
            blocked.put("component", component);
            return blocked;
        }
        if (!ProtectedPackages.isVscreenAppAllowed(targetPkg)) {
            JSONObject denied = error("vscreen_app_not_allowed");
            denied.put("package", targetPkg);
            denied.put("component", component);
            denied.put("allowlist_mode", ProtectedPackages.isVscreenAllowlistMode(null));
            denied.put("hint", "目标应用不在虚拟屏白名单内（或已被用户加入黑名单），请在 DroidHand 主界面调整应用管控策略");
            return denied;
        }

        boolean multipleTask = boolParam(body, uri, "multiple_task", false);
        boolean forceRelaunch = boolParam(body, uri, "force_relaunch", false);
        boolean allowMainConflict = boolParam(body, uri, "allow_main_conflict", false);
        boolean restarted = false;
        if (!allowMainConflict && isPackageActiveOnMainDisplay(targetPkg)) {
            if (forceRelaunch) {
                forceStopPackage(targetPkg);
                restarted = true;
            } else {
                JSONObject conflict = error("app_active_on_main_display");
                conflict.put("package", targetPkg);
                conflict.put("component", component);
                conflict.put("display_id", slot.displayId);
                conflict.put("active_on_display", 0);
                conflict.put("hint", "目标应用正在主屏前台运行，已拦截以防抢走用户窗口；请先在主屏切走该应用，或在用户开启自动重启授权后传 force_relaunch=true");
                return conflict;
            }
        }

        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        intent.setComponent(ComponentName.unflattenFromString(component));
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | (multipleTask ? Intent.FLAG_ACTIVITY_MULTIPLE_TASK : 0));

        LaunchResult lr = launchIntentWithFallback(intent, slot.displayId, component, multipleTask);
        if (lr.ok) {
            int verifiedDisplay = verifyLaunchedDisplay(targetPkg, slot.displayId);
            if (verifiedDisplay == 0) {
                JSONObject bounced = error("launched_on_wrong_display");
                bounced.put("display_id", slot.displayId);
                bounced.put("actual_display_id", 0);
                bounced.put("component", component);
                bounced.put("method", lr.method);
                bounced.put("exit", lr.exit);
                bounced.put("output", trim(lr.output, 1200));
                bounced.put("hint", "目标应用已路由到主屏(display 0)；可尝试 multiple_task=true 或在用户授权后传 force_relaunch=true");
                return bounced;
            }
        }
        JSONObject response = lr.ok ? ok() : error("launch_failed");
        response.put("display_id", slot.displayId);
        response.put("component", component);
        response.put("restarted", restarted);
        response.put("method", lr.method);
        response.put("exit", lr.exit);
        response.put("output", trim(lr.output, 1200));
        return response;
    }

    private static JSONObject startActivityEndpoint(JSONObject body, Uri uri) throws Exception {
        int requestedDisplay = resolveRequestedDisplayId(body, uri);
        int targetDisplayId = requestedDisplay >= 0 ? requestedDisplay : primaryDisplayId;
        if (targetDisplayId == 0 && !boolParam(body, uri, "allow_display_zero", false)) {
            JSONObject denied = error("main_display_input_forbidden");
            denied.put("display_id", 0);
            denied.put("hint", "VsCore 禁止默认向主屏(display 0)拉起 Activity，须显式传 allow_display_zero=true");
            return denied;
        }
        if (targetDisplayId > 0 && resolveSlot(targetDisplayId) == null) {
            return error("display_not_found");
        }

        String uriStr = param(body, uri, "uri").trim();
        String action = param(body, uri, "action").trim();
        String componentStr = param(body, uri, "component").trim();
        String pkg = param(body, uri, "package").trim();
        String mime = param(body, uri, "mime").trim();
        boolean multipleTask = boolParam(body, uri, "multiple_task", false);
        boolean forceRelaunch = boolParam(body, uri, "force_relaunch", false);
        boolean allowMainConflict = boolParam(body, uri, "allow_main_conflict", false);

        Uri parsedUri = null;
        if (!uriStr.isEmpty()) {
            parsedUri = Uri.parse(uriStr);
            String scheme = parsedUri.getScheme() == null
                    ? "" : parsedUri.getScheme().trim().toLowerCase(Locale.ROOT);
            String lowerRaw = uriStr.toLowerCase(Locale.ROOT);
            if ("file".equals(scheme)
                    || "intent".equals(scheme)
                    || "android-app".equals(scheme)
                    || lowerRaw.startsWith("file:")
                    || lowerRaw.startsWith("intent:")
                    || lowerRaw.startsWith("android-app:")) {
                return error("uri_scheme_forbidden");
            }
            if ("content".equals(scheme) || lowerRaw.startsWith("content:")) {
                String auth = parsedUri.getAuthority();
                if (auth != null) {
                    int at = auth.lastIndexOf('@');
                    if (at >= 0) {
                        auth = auth.substring(at + 1);
                    }
                } else {
                    auth = "";
                }
                String authLower = auth.trim().toLowerCase(Locale.ROOT);
                String hostLower = parsedUri.getHost() == null
                        ? "" : parsedUri.getHost().trim().toLowerCase(Locale.ROOT);
                if (authLower.startsWith("com.local.droidhand")
                        || hostLower.startsWith("com.local.droidhand")) {
                    return error("uri_scheme_forbidden");
                }
            }
        }
        if ("android.intent.action.CALL".equalsIgnoreCase(action)) {
            return error("action_forbidden");
        }
        if (!pkg.isEmpty() && ProtectedPackages.isBlockedOrProtected(pkg)) {
            JSONObject blocked = error("protected_package_blocked");
            blocked.put("package", pkg);
            return blocked;
        }
        if (!componentStr.isEmpty()) {
            ComponentName cn = ComponentName.unflattenFromString(componentStr);
            if (cn == null) {
                return error("invalid_component");
            }
            if (ProtectedPackages.isBlockedOrProtected(cn.getPackageName())) {
                JSONObject blocked = error("protected_package_blocked");
                blocked.put("package", cn.getPackageName());
                blocked.put("component", componentStr);
                return blocked;
            }
        }

        Intent intent = new Intent();
        if (!action.isEmpty()) {
            intent.setAction(action);
        } else if (!uriStr.isEmpty()) {
            intent.setAction(Intent.ACTION_VIEW);
        } else if (!componentStr.isEmpty()) {
            intent.setAction(Intent.ACTION_MAIN);
        }

        if (parsedUri != null) {
            if (!mime.isEmpty()) {
                intent.setDataAndType(parsedUri, mime);
            } else {
                intent.setData(parsedUri);
            }
        } else if (!mime.isEmpty()) {
            intent.setType(mime);
        }

        if (!componentStr.isEmpty()) {
            intent.setComponent(ComponentName.unflattenFromString(componentStr));
        } else if (!pkg.isEmpty()) {
            intent.setPackage(pkg);
        }

        JSONObject extrasObj = body != null ? body.optJSONObject("extras") : null;
        if (extrasObj != null) {
            JSONArray keys = extrasObj.names();
            if (keys != null) {
                for (int i = 0; i < keys.length(); i++) {
                    String k = keys.optString(i, "");
                    if (k.isEmpty()) {
                        continue;
                    }
                    Object v = extrasObj.opt(k);
                    if (v instanceof Boolean) {
                        intent.putExtra(k, (Boolean) v);
                    } else if (v instanceof Integer) {
                        intent.putExtra(k, (Integer) v);
                    } else if (v instanceof Long) {
                        intent.putExtra(k, (Long) v);
                    } else if (v instanceof Double) {
                        intent.putExtra(k, (Double) v);
                    } else if (v != null && v != JSONObject.NULL) {
                        intent.putExtra(k, String.valueOf(v));
                    }
                }
            }
        }

        int intentFlags = Intent.FLAG_ACTIVITY_NEW_TASK
                | (multipleTask ? Intent.FLAG_ACTIVITY_MULTIPLE_TASK : 0);
        intent.setFlags(intentFlags);
        intent.setSelector(null);
        intent.removeFlags(GRANT_FLAGS_MASK);

        // 在启动前通过 PackageManager 解析所有匹配组件并校验受保护名单
        String resolvedPkg = pkg;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                List<ResolveInfo> resolvedList = pm.queryIntentActivities(intent, 0);
                if (resolvedList != null) {
                    for (ResolveInfo ri : resolvedList) {
                        if (ri != null && ri.activityInfo != null) {
                            String rPkg = ri.activityInfo.packageName;
                            if (ProtectedPackages.isBlockedOrProtected(rPkg)) {
                                JSONObject blocked = error("protected_package_blocked");
                                blocked.put("package", rPkg);
                                return blocked;
                            }
                            if (resolvedPkg.isEmpty()) {
                                resolvedPkg = rPkg;
                            }
                        }
                    }
                }
                ResolveInfo single = pm.resolveActivity(intent, 0);
                if (single != null && single.activityInfo != null) {
                    String rPkg = single.activityInfo.packageName;
                    if (ProtectedPackages.isBlockedOrProtected(rPkg)) {
                        JSONObject blocked = error("protected_package_blocked");
                        blocked.put("package", rPkg);
                        return blocked;
                    }
                    if (resolvedPkg.isEmpty()) {
                        resolvedPkg = rPkg;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (targetDisplayId > 0 && !resolvedPkg.isEmpty()
                && !ProtectedPackages.isVscreenAppAllowed(resolvedPkg)) {
            JSONObject denied = error("vscreen_app_not_allowed");
            denied.put("package", resolvedPkg);
            denied.put("allowlist_mode", ProtectedPackages.isVscreenAllowlistMode(null));
            denied.put("hint", "目标应用不在虚拟屏白名单内（或已被用户加入黑名单）");
            return denied;
        }
        boolean restarted = false;
        if (targetDisplayId > 0 && !resolvedPkg.isEmpty() && !allowMainConflict
                && isPackageActiveOnMainDisplay(resolvedPkg)) {
            if (forceRelaunch) {
                forceStopPackage(resolvedPkg);
                restarted = true;
            } else {
                JSONObject conflict = error("app_active_on_main_display");
                conflict.put("package", resolvedPkg);
                conflict.put("display_id", targetDisplayId);
                conflict.put("active_on_display", 0);
                conflict.put("hint", "目标应用正在主屏前台运行，已拦截以防抢走用户窗口；请先在主屏退出该应用，或在用户授权后传 force_relaunch=true");
                return conflict;
            }
        }

        LaunchResult lr = launchIntentWithFallback(intent, targetDisplayId, componentStr, multipleTask);
        if (lr.ok && targetDisplayId > 0 && !resolvedPkg.isEmpty()) {
            int verifiedDisplay = verifyLaunchedDisplay(resolvedPkg, targetDisplayId);
            if (verifiedDisplay == 0) {
                JSONObject bounced = error("launched_on_wrong_display");
                bounced.put("display_id", targetDisplayId);
                bounced.put("actual_display_id", 0);
                bounced.put("package", resolvedPkg);
                bounced.put("method", lr.method);
                bounced.put("exit", lr.exit);
                bounced.put("output", trim(lr.output, 1200));
                bounced.put("hint", "目标 Intent 被系统回弹到了主屏(display 0)；可尝试 multiple_task=true 或在用户授权后传 force_relaunch=true");
                return bounced;
            }
        }
        JSONObject res = lr.ok ? ok() : error("start_activity_failed");
        res.put("display_id", targetDisplayId);
        res.put("package", resolvedPkg);
        res.put("restarted", restarted);
        res.put("method", lr.method);
        res.put("exit", lr.exit);
        res.put("output", trim(lr.output, 1200));
        return res;
    }

    private static final class LaunchResult {
        final boolean ok;
        final String method;
        final int exit;
        final String output;

        LaunchResult(boolean ok, String method, int exit, String output) {
            this.ok = ok;
            this.method = method;
            this.exit = exit;
            this.output = output;
        }
    }

    private static LaunchResult launchIntentWithFallback(Intent intent, int targetDisplayId,
                                                         String componentStr, boolean multipleTask) {
        // 1. 优先通过 IActivityManager.startActivityAsUser 进程内反射直启动
        try {
            int code = invokeStartActivityAsUser(intent, targetDisplayId);
            if (code >= 0) {
                return new LaunchResult(true, "iam_reflection", code, "START_CODE=" + code);
            }
        } catch (Throwable t) {
            rememberError(t);
        }

        // 2. 兜底 /system/bin/am start --display
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("--user");
            cmd.add("current");
            if (targetDisplayId >= 0) {
                cmd.add("--display");
                cmd.add(String.valueOf(targetDisplayId));
            }
            if (intent.getAction() != null && !intent.getAction().isEmpty()) {
                cmd.add("-a");
                cmd.add(intent.getAction());
            }
            if (intent.getDataString() != null && !intent.getDataString().isEmpty()) {
                cmd.add("-d");
                cmd.add(intent.getDataString());
            }
            if (intent.getType() != null && !intent.getType().isEmpty()) {
                cmd.add("-t");
                cmd.add(intent.getType());
            }
            if (!componentStr.isEmpty()) {
                cmd.add("-n");
                cmd.add(componentStr);
            } else if (intent.getPackage() != null && !intent.getPackage().isEmpty()) {
                cmd.add("-p");
                cmd.add(intent.getPackage());
            }
            cmd.add("-f");
            cmd.add(multipleTask ? "0x18000000" : "0x10000000");
            ExecResult er = exec(8000L, cmd.toArray(new String[0]));
            boolean ok = er.exit == 0 && !er.output.contains("Error")
                    && !er.output.contains("Exception");
            return new LaunchResult(ok, "am_start", er.exit, er.output);
        } catch (Throwable t) {
            return new LaunchResult(false, "am_start", -1,
                    t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static int invokeStartActivityAsUser(Intent intent, int targetDisplayId) throws Exception {
        Object am = null;
        try {
            Class<?> amClass = Class.forName("android.app.ActivityManager");
            am = amClass.getMethod("getService").invoke(null);
        } catch (Throwable ignored) {
        }
        if (am == null) {
            Class<?> amn = Class.forName("android.app.ActivityManagerNative");
            am = amn.getMethod("getDefault").invoke(null);
        }
        if (am == null) {
            throw new IllegalStateException("IActivityManager unavailable");
        }

        ActivityOptions opts = ActivityOptions.makeBasic();
        if (targetDisplayId >= 0) {
            opts.setLaunchDisplayId(targetDisplayId);
        }
        Bundle optsBundle = opts.toBundle();
        String callingPkg = context != null ? context.getPackageName() : "com.android.shell";

        Method targetMethod = null;
        for (String methodName : new String[]{"startActivityAsUserWithFeature", "startActivityAsUser"}) {
            for (Method m : am.getClass().getMethods()) {
                if (!methodName.equals(m.getName())) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                if (p.length >= 11 && p[p.length - 1] == int.class && p[p.length - 2] == Bundle.class) {
                    targetMethod = m;
                    break;
                }
            }
            if (targetMethod != null) {
                break;
            }
        }
        if (targetMethod == null) {
            throw new NoSuchMethodException("startActivityAsUser");
        }

        Class<?>[] p = targetMethod.getParameterTypes();
        Object[] args = new Object[p.length];
        int intentIdx = -1;
        for (int i = 0; i < p.length; i++) {
            if (p[i] == Intent.class) {
                intentIdx = i;
                break;
            }
        }
        if (intentIdx < 2) {
            throw new IllegalStateException("unexpected startActivityAsUser signature");
        }
        args[0] = null; // IApplicationThread caller
        args[1] = callingPkg;
        for (int i = 2; i < intentIdx; i++) {
            args[i] = null; // callingFeatureId
        }
        args[intentIdx] = intent;
        args[intentIdx + 1] = intent.getType();
        args[intentIdx + 2] = null; // resultTo
        args[intentIdx + 3] = null; // resultWho
        args[intentIdx + 4] = 0; // requestCode
        args[intentIdx + 5] = 0; // start flags
        args[intentIdx + 6] = null; // ProfilerInfo
        args[p.length - 2] = optsBundle;
        args[p.length - 1] = -2; // UserHandle.USER_CURRENT

        targetMethod.setAccessible(true);
        Object res = targetMethod.invoke(am, args);
        return res instanceof Number ? ((Number) res).intValue() : -1;
    }

    /**
     * 检查目标包是否正在主屏（Display #0）前台处于 Resumed / Focused 状态，
     * 防止在虚拟屏拉起同一 App 时把用户主屏正在用的页面偷偷拽走或回弹污染主屏。
     */
    private static boolean isPackageActiveOnMainDisplay(String targetPkg) {
        if (targetPkg == null || targetPkg.isEmpty()) {
            return false;
        }
        try {
            ExecResult dump = exec(2500L, "/system/bin/dumpsys", "activity", "activities");
            if (dump.exit != 0 || dump.output.isEmpty()) {
                return false;
            }
            int currentDisplay = -1;
            String needle = targetPkg + "/";
            for (String rawLine : dump.output.split("\\r?\\n")) {
                String trimmed = rawLine.trim();
                Matcher m = DISPLAY_HEADER_PATTERN.matcher(trimmed);
                if (m.find()) {
                    try {
                        currentDisplay = Integer.parseInt(m.group(1));
                    } catch (NumberFormatException ignored) {
                        currentDisplay = -1;
                    }
                    continue;
                }
                if (currentDisplay != 0 || !trimmed.contains(needle)) {
                    continue;
                }
                if (trimmed.contains("ResumedActivity")
                        || trimmed.contains("topResumedActivity")
                        || trimmed.contains("mResumedActivity")
                        || trimmed.contains("mFocusedApp")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void forceStopPackage(String targetPkg) {
        if (targetPkg == null || targetPkg.isEmpty()
                || !targetPkg.matches("[A-Za-z0-9_.]+")
                || ProtectedPackages.isBlockedOrProtected(targetPkg)) {
            return;
        }
        try {
            exec(3000L, "/system/bin/am", "force-stop", targetPkg);
            Thread.sleep(200L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 检查目标包是否被系统回弹到 display 0。返回 targetDisplayId 表示确认在目标屏，
     * 返回 0 表示确认主屏出现且目标屏未出现，返回 -1 表示无法确定（不误报失败）。
     */
    private static int verifyLaunchedDisplay(String targetPkg, int expectedDisplayId) {
        if (targetPkg == null || targetPkg.isEmpty() || expectedDisplayId <= 0) {
            return -1;
        }
        try {
            Thread.sleep(150L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
        try {
            ExecResult dump = exec(3000L, "/system/bin/dumpsys", "activity", "activities");
            if (dump.exit != 0 || dump.output.isEmpty()) {
                return -1;
            }
            int currentDisplay = -1;
            boolean foundOnExpected = false;
            boolean foundResumedOnZero = false;
            String needle = targetPkg + "/";
            for (String rawLine : dump.output.split("\\r?\\n")) {
                String trimmed = rawLine.trim();
                Matcher m = DISPLAY_HEADER_PATTERN.matcher(trimmed);
                if (m.find()) {
                    try {
                        currentDisplay = Integer.parseInt(m.group(1));
                    } catch (NumberFormatException ignored) {
                        currentDisplay = -1;
                    }
                    continue;
                }
                if (currentDisplay < 0 || !trimmed.contains(needle)) {
                    continue;
                }
                if (currentDisplay == expectedDisplayId) {
                    if (trimmed.contains("ActivityRecord{")
                            || trimmed.contains("ResumedActivity")) {
                        foundOnExpected = true;
                    }
                } else if (currentDisplay == 0) {
                    if (trimmed.contains("ResumedActivity")
                            || trimmed.contains("topResumedActivity")
                            || trimmed.contains("mResumedActivity")) {
                        foundResumedOnZero = true;
                    }
                }
            }
            if (foundOnExpected) {
                return expectedDisplayId;
            }
            if (foundResumedOnZero) {
                return 0;
            }
        } catch (Throwable ignored) {
        }
        return -1;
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

    private static JSONObject getShortcuts(JSONObject body, Uri uri) throws Exception {
        String pkg = param(body, uri, "package").trim();
        if (pkg.isEmpty()) {
            return error("missing_package");
        }
        if (!pkg.matches("[A-Za-z0-9_.]+")) {
            return error("invalid_package");
        }
        if (ProtectedPackages.isBlockedOrProtected(pkg)) {
            JSONObject blocked = error("protected_package_blocked");
            blocked.put("package", pkg);
            return blocked;
        }
        ExecResult er = exec(5000L, "/system/bin/cmd", "shortcut",
                "get-shortcuts", "--user", "0", pkg);
        if (er.exit != 0 || er.output.contains("Unknown option")) {
            er = exec(5000L, "/system/bin/cmd", "shortcut", "get-shortcuts", pkg);
        }
        JSONArray list = new JSONArray();
        if (er.exit == 0 && !er.output.isEmpty()) {
            for (String rawLine : er.output.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (!line.contains("ShortcutInfo")) {
                    continue;
                }
                String id = extractField(line, "id=");
                if (id.isEmpty()) {
                    continue;
                }
                String shortLabel = extractField(line, "shortLabel=");
                String longLabel = extractField(line, "longLabel=");
                String label = !shortLabel.isEmpty() ? shortLabel : longLabel;
                boolean disabled = line.contains("Disabled") || line.contains("flags=0x") && line.contains("DISABLED");
                boolean blocked = PAYMENT_SHORTCUT_PATTERN.matcher(label + " " + id).find();
                JSONObject item = new JSONObject();
                item.put("id", id);
                item.put("label", label);
                if (!shortLabel.isEmpty()) {
                    item.put("short_label", shortLabel);
                }
                if (!longLabel.isEmpty()) {
                    item.put("long_label", longLabel);
                }
                item.put("enabled", !disabled);
                item.put("blocked", blocked);
                list.put(item);
            }
        }
        JSONObject res = ok();
        res.put("package", pkg);
        res.put("count", list.length());
        res.put("shortcuts", list);
        return res;
    }

    private static String extractField(String line, String key) {
        int idx = line.indexOf(key);
        if (idx < 0) {
            return "";
        }
        int start = idx + key.length();
        int end = start;
        while (end < line.length()) {
            char c = line.charAt(end);
            if (c == ',' || c == '}' || c == '\n' || c == '\r') {
                break;
            }
            end++;
        }
        String val = line.substring(start, end).trim();
        return "null".equals(val) ? "" : val;
    }

    // ------------------------------------------------------------------
    // 剪贴板读写（uid 2000，严禁记录任何剪贴板文本）
    // ------------------------------------------------------------------

    private static ClipboardManager getClipboardManagerOnMain() {
        if (context == null || mainHandler == null) {
            return null;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        }
        final AtomicReference<ClipboardManager> ref = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                ref.set((ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE));
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    private static JSONObject clipboardGet() throws JSONException {
        try {
            ClipboardManager cm = getClipboardManagerOnMain();
            if (cm == null) {
                return error("clipboard_unavailable");
            }
            ClipData clip = cm.getPrimaryClip();
            ClipDescription desc = cm.getPrimaryClipDescription();
            boolean sensitive = false;
            if (Build.VERSION.SDK_INT >= 33 && desc != null && desc.getExtras() != null) {
                sensitive = desc.getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false);
            }
            String text = "";
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence cs = clip.getItemAt(0).coerceToText(context);
                if (cs != null) {
                    text = cs.toString();
                }
            }
            if (text.length() > MAX_CLIPBOARD_CHARS) {
                return error("clipboard_too_large");
            }
            JSONObject res = ok();
            res.put("text", text);
            res.put("chars", text.length());
            res.put("sensitive", sensitive);
            return res;
        } catch (Throwable t) {
            return error("clipboard_read_failed");
        }
    }

    private static JSONObject clipboardSet(JSONObject body, Uri uri) throws JSONException {
        boolean hasText = (body != null && body.has("text"))
                || uri.getQueryParameter("text") != null;
        if (!hasText) {
            return error("missing_text");
        }
        String text = param(body, uri, "text");
        if (text.length() > MAX_CLIPBOARD_CHARS) {
            return error("clipboard_too_large");
        }
        boolean sensitive = boolParam(body, uri, "sensitive", false);
        try {
            ClipboardManager cm = getClipboardManagerOnMain();
            if (cm == null) {
                return error("clipboard_unavailable");
            }
            if (text.isEmpty()) {
                try {
                    cm.clearPrimaryClip();
                } catch (Throwable ignored) {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""));
                }
            } else {
                ClipData clip = ClipData.newPlainText("DroidHand", text);
                if (sensitive && Build.VERSION.SDK_INT >= 33) {
                    PersistableBundle extras = new PersistableBundle();
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                    clip.getDescription().setExtras(extras);
                }
                cm.setPrimaryClip(clip);
            }
            JSONObject res = ok();
            res.put("chars", text.length());
            res.put("cleared", text.isEmpty());
            res.put("sensitive", sensitive);
            return res;
        } catch (Throwable t) {
            return error("clipboard_write_failed");
        }
    }

    // ------------------------------------------------------------------
    // 专用无障碍 IME 租约切换与自动恢复
    // ------------------------------------------------------------------

    private static String readActiveIme() {
        try {
            if (context != null) {
                String v = Settings.Secure.getString(
                        context.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
                if (v != null && !v.trim().isEmpty()) {
                    return v.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            ExecResult er = exec(2000L, "/system/bin/settings",
                    "get", "secure", "default_input_method");
            if (er.exit == 0 && !er.output.isEmpty() && !"null".equalsIgnoreCase(er.output.trim())) {
                return er.output.trim();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static void loadPersistedPreviousIme() {
        File file = new File(PREV_IME_FILE);
        if (!file.isFile()) {
            return;
        }
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[256];
            int n = fis.read(buf);
            if (n > 0) {
                String saved = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                if (!saved.isEmpty() && !DROIDHAND_IME_ID.equals(saved)) {
                    previousIme = saved;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void persistPreviousIme(String imeId) {
        if (imeId == null || imeId.isEmpty() || DROIDHAND_IME_ID.equals(imeId)) {
            return;
        }
        try (FileOutputStream fos = new FileOutputStream(PREV_IME_FILE)) {
            fos.write(imeId.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                Os.chmod(PREV_IME_FILE, 0600);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    private static void clearPersistedPreviousIme() {
        try {
            new File(PREV_IME_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject imeSwitch(JSONObject body, Uri uri) throws Exception {
        long leaseMs = Math.max(1000L, Math.min(longParam(body, uri, "lease_ms", 8000L), 30000L));
        synchronized (IME_LOCK) {
            String current = readActiveIme();
            if (!current.isEmpty() && !DROIDHAND_IME_ID.equals(current)) {
                previousIme = current;
                persistPreviousIme(current);
            } else if (previousIme.isEmpty()) {
                loadPersistedPreviousIme();
            }

            ExecResult enableRes = exec(3000L, "/system/bin/ime", "enable", DROIDHAND_IME_ID);
            ExecResult setRes = exec(3000L, "/system/bin/ime", "set", DROIDHAND_IME_ID);
            if (setRes.exit != 0) {
                JSONObject err = error("ime_switch_failed");
                err.put("enable_exit", enableRes.exit);
                err.put("set_exit", setRes.exit);
                err.put("output", trim(setRes.output, 400));
                return err;
            }

            imeLeaseExpiresAt = SystemClock.elapsedRealtime() + leaseMs;
            scheduleImeAutoRestore(leaseMs);

            JSONObject res = ok();
            res.put("active_ime", DROIDHAND_IME_ID);
            res.put("previous_ime", previousIme);
            res.put("lease_remaining_ms", leaseMs);
            return res;
        }
    }

    private static void scheduleImeAutoRestore(long delayMs) {
        if (imeRestoreFuture != null) {
            imeRestoreFuture.cancel(false);
            imeRestoreFuture = null;
        }
        if (imeWatchdog == null || imeWatchdog.isShutdown()) {
            return;
        }
        imeRestoreFuture = imeWatchdog.schedule(() -> {
            synchronized (IME_LOCK) {
                if (imeLeaseExpiresAt > 0L
                        && SystemClock.elapsedRealtime() >= imeLeaseExpiresAt - 20L) {
                    restoreImeLocked();
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static JSONObject imeRestore() throws Exception {
        synchronized (IME_LOCK) {
            boolean restored = restoreImeLocked();
            String current = readActiveIme();
            JSONObject res = ok();
            res.put("restored", restored);
            res.put("active_ime", current);
            res.put("previous_ime", previousIme);
            res.put("lease_remaining_ms", 0L);
            return res;
        }
    }

    private static void restoreImeIfNeeded() {
        synchronized (IME_LOCK) {
            restoreImeLocked();
        }
    }

    private static boolean restoreImeLocked() {
        imeLeaseExpiresAt = 0L;
        if (imeRestoreFuture != null) {
            imeRestoreFuture.cancel(false);
            imeRestoreFuture = null;
        }
        if (previousIme.isEmpty()) {
            loadPersistedPreviousIme();
        }
        if (previousIme.isEmpty() || DROIDHAND_IME_ID.equals(previousIme)) {
            return false;
        }
        String current = readActiveIme();
        if (previousIme.equals(current)) {
            clearPersistedPreviousIme();
            return true;
        }
        try {
            ExecResult er = exec(3000L, "/system/bin/ime", "set", previousIme);
            if (er.exit == 0) {
                clearPersistedPreviousIme();
                return true;
            }
        } catch (Throwable t) {
            rememberError(t);
        }
        return false;
    }

    private static JSONObject imeStatusJson() throws JSONException {
        synchronized (IME_LOCK) {
            String active = readActiveIme();
            long rem = imeLeaseExpiresAt > 0L
                    ? Math.max(0L, imeLeaseExpiresAt - SystemClock.elapsedRealtime())
                    : 0L;
            JSONObject res = ok();
            res.put("active_ime", active);
            res.put("previous_ime", previousIme);
            res.put("lease_remaining_ms", rem);
            res.put("droidhand_ime_active", DROIDHAND_IME_ID.equals(active));
            return res;
        }
    }

    // ------------------------------------------------------------------
    // 输入注入（tap/longpress/swipe/curve/pinch/drag/key/meta/text）
    // ------------------------------------------------------------------

    private static JSONObject inject(JSONObject body, Uri uri) throws Exception {
        int requestedDisplay = resolveRequestedDisplayId(body, uri);
        String action = param(body, uri, "action").toLowerCase(Locale.ROOT);
        if (action.isEmpty()) {
            action = param(body, uri, "command").toLowerCase(Locale.ROOT);
        }

        // 仅当调用方显式传 allow_display_zero=true 且动作为 key/text 时才允许注入 display 0，
        // 其余任何 display_id=0 请求一律硬拦截，防止虚拟屏输入意外漏回主屏。
        boolean allowDisplayZero = ("key".equals(action) || "text".equals(action))
                && boolParam(body, uri, "allow_display_zero", false);
        int targetDisplayId;
        DisplaySlot slot = null;
        if (requestedDisplay == 0) {
            if (!allowDisplayZero) {
                JSONObject denied = error("main_display_input_forbidden");
                denied.put("display_id", 0);
                denied.put("action", action);
                denied.put("hint", "VsCore 默认锁死在虚拟屏；仅显式携带 allow_display_zero=true 的 key/text 允许注入主屏");
                return denied;
            }
            targetDisplayId = 0;
        } else {
            slot = resolveSlot(requestedDisplay);
            if (slot == null) {
                return error("display_not_found");
            }
            targetDisplayId = slot.displayId;
        }

        ExecResult result;
        String method = "input_cli";
        if ("tap".equals(action)) {
            int x = intParam(body, uri, "x", Integer.MIN_VALUE);
            int y = intParam(body, uri, "y", Integer.MIN_VALUE);
            if (!validPoint(slot, x, y)) {
                return error("invalid_coordinates");
            }
            synchronized (INPUT_LOCK) {
                if (InputInjector.tap(targetDisplayId, x, y)) {
                    result = new ExecResult(0, "");
                    method = "input_manager";
                } else {
                    result = exec(6000L, "/system/bin/input", "-d", String.valueOf(targetDisplayId),
                            "tap", String.valueOf(x), String.valueOf(y));
                }
            }
        } else if ("longpress".equals(action) || "long_press".equals(action)) {
            int x = intParam(body, uri, "x", Integer.MIN_VALUE);
            int y = intParam(body, uri, "y", Integer.MIN_VALUE);
            if (!validPoint(slot, x, y)) {
                return error("invalid_coordinates");
            }
            int duration = Math.max(500, Math.min(intParam(body, uri, "duration", 800), 3000));
            synchronized (INPUT_LOCK) {
                if (InputInjector.longpress(targetDisplayId, x, y, duration)) {
                    result = new ExecResult(0, "");
                    method = "input_manager";
                } else {
                    result = exec(8000L, "/system/bin/input", "-d", String.valueOf(targetDisplayId),
                            "swipe", String.valueOf(x), String.valueOf(y),
                            String.valueOf(x), String.valueOf(y), String.valueOf(duration));
                }
            }
        } else if ("swipe".equals(action)) {
            int x1 = intParam(body, uri, "x1", Integer.MIN_VALUE);
            int y1 = intParam(body, uri, "y1", Integer.MIN_VALUE);
            int x2 = intParam(body, uri, "x2", Integer.MIN_VALUE);
            int y2 = intParam(body, uri, "y2", Integer.MIN_VALUE);
            if (!validPoint(slot, x1, y1) || !validPoint(slot, x2, y2)) {
                return error("invalid_coordinates");
            }
            int duration = Math.max(50, Math.min(intParam(body, uri, "duration", 300), 3000));
            float curve = floatParam(body, uri, "curve", 0f);
            boolean hasCtrlPt = hasParam(body, uri, "cx") && hasParam(body, uri, "cy");
            float cx = floatParam(body, uri, "cx", 0f);
            float cy = floatParam(body, uri, "cy", 0f);
            synchronized (INPUT_LOCK) {
                if (InputInjector.swipe(targetDisplayId, x1, y1, x2, y2, duration,
                        curve, hasCtrlPt, cx, cy)) {
                    result = new ExecResult(0, "");
                    method = "input_manager";
                } else {
                    result = exec(8000L, "/system/bin/input", "-d", String.valueOf(targetDisplayId),
                            "swipe", String.valueOf(x1), String.valueOf(y1),
                            String.valueOf(x2), String.valueOf(y2), String.valueOf(duration));
                }
            }
        } else if ("drag".equals(action)) {
            int x1 = intParam(body, uri, "x1", Integer.MIN_VALUE);
            int y1 = intParam(body, uri, "y1", Integer.MIN_VALUE);
            int x2 = intParam(body, uri, "x2", Integer.MIN_VALUE);
            int y2 = intParam(body, uri, "y2", Integer.MIN_VALUE);
            if (!validPoint(slot, x1, y1) || !validPoint(slot, x2, y2)) {
                return error("invalid_coordinates");
            }
            int holdStart = Math.max(50, Math.min(intParam(body, uri, "hold_start", 300), 2000));
            int dwellEnd = Math.max(0, Math.min(intParam(body, uri, "dwell_end", 150), 2000));
            int duration = Math.max(80, Math.min(intParam(body, uri, "duration", 500), 3000));
            synchronized (INPUT_LOCK) {
                if (InputInjector.drag(targetDisplayId, x1, y1, x2, y2,
                        holdStart, dwellEnd, duration)) {
                    result = new ExecResult(0, "");
                    method = "input_manager";
                } else {
                    result = new ExecResult(-1, "input_manager_drag_unavailable");
                }
            }
        } else if ("pinch".equals(action)) {
            int cx = intParam(body, uri, "cx", Integer.MIN_VALUE);
            int cy = intParam(body, uri, "cy", Integer.MIN_VALUE);
            if (!validPoint(slot, cx, cy)) {
                return error("invalid_coordinates");
            }
            float scale = floatParam(body, uri, "scale", 0f);
            float startDist = floatParam(body, uri, "start_dist", -1f);
            float endDist = floatParam(body, uri, "end_dist", -1f);
            if (startDist <= 0f || endDist <= 0f) {
                if (scale > 0f) {
                    if (scale >= 1.0f) {
                        startDist = 100f;
                        endDist = Math.min(800f, 100f * scale);
                    } else {
                        startDist = 300f;
                        endDist = Math.max(20f, 300f * scale);
                    }
                } else {
                    startDist = 120f;
                    endDist = 260f;
                }
            }
            float angle = floatParam(body, uri, "angle", 0f);
            int duration = Math.max(80, Math.min(intParam(body, uri, "duration", 300), 3000));
            synchronized (INPUT_LOCK) {
                if (InputInjector.pinch(targetDisplayId, cx, cy, startDist, endDist,
                        angle, duration)) {
                    result = new ExecResult(0, "");
                    method = "input_manager";
                } else {
                    result = new ExecResult(-1, "input_manager_pinch_unavailable");
                }
            }
        } else if ("key".equals(action)) {
            String keySpec = param(body, uri, "key");
            int explicitMeta = intParam(body, uri, "meta_state",
                    intParam(body, uri, "meta", 0));
            int[] parsed = parseKeySpec(keySpec, explicitMeta);
            int code = parsed[0];
            int metaState = parsed[1];
            if (code <= 0) {
                JSONObject unknown = error("unknown_key");
                unknown.put("supported",
                        "back,home,recents,enter,delete,tab,escape,paste,up,down,left,right,ctrl+a/c/v/z");
                return unknown;
            }
            synchronized (INPUT_LOCK) {
                if (InputInjector.key(targetDisplayId, code, metaState)) {
                    result = new ExecResult(0, "");
                    method = "input_manager";
                } else if (metaState == 0) {
                    result = exec(6000L, "/system/bin/input", "-d", String.valueOf(targetDisplayId),
                            "keyevent", String.valueOf(code));
                } else {
                    result = new ExecResult(-1, "input_manager_meta_key_unavailable");
                }
            }
        } else if ("text".equals(action)) {
            String text = param(body, uri, "text");
            if (text.isEmpty()) {
                return error("missing_text");
            }
            if (text.length() > 500) {
                return error("text_too_long");
            }
            synchronized (INPUT_LOCK) {
                if (InputInjector.text(targetDisplayId, text)) {
                    result = new ExecResult(0, "");
                    method = "key_character_map";
                } else if (text.matches("[\\x20-\\x7E]{1,500}")) {
                    result = exec(6000L, "/system/bin/input", "-d", String.valueOf(targetDisplayId),
                            "text", text.replace(" ", "%s"));
                } else {
                    return error("text_requires_accessibility");
                }
            }
        } else {
            JSONObject unknown = error("unknown_action");
            unknown.put("supported", "tap,longpress,swipe,drag,pinch,key,text");
            return unknown;
        }
        JSONObject response = result.exit == 0 ? ok() : error("input_failed");
        response.put("action", action);
        response.put("method", method);
        response.put("display_id", targetDisplayId);
        response.put("exit", result.exit);
        response.put("output", trim(result.output, 800));
        return response;
    }

    /**
     * 进程内输入注入器：反射 InputManagerGlobal（API 34+）/ InputManager（API 30-33）
     * 与 InputEvent.setDisplayId(int)，支持单指、多指 pinch、drag、Bezier 曲线、metaState 与 KCM 文本。
     */
    private static final class InputInjector {
        private static final int MODE_WAIT_FOR_FINISH = 2;
        private static final int MODE_ASYNC = 0;
        private static final Object INIT_LOCK = new Object();
        private static boolean initialized;
        private static Object managerInstance;
        private static Method injectMethod;
        private static Method setDisplayIdMethod;
        private static KeyCharacterMap virtualKcm;

        private static boolean ensureReady() {
            synchronized (INIT_LOCK) {
                if (initialized) {
                    return managerInstance != null
                            && injectMethod != null
                            && setDisplayIdMethod != null;
                }
                initialized = true;
                try {
                    setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
                    setDisplayIdMethod.setAccessible(true);

                    Object instance = null;
                    Method inject = null;
                    String[] classes = new String[] {
                            "android.hardware.input.InputManagerGlobal",
                            "android.hardware.input.InputManager"
                    };
                    for (String clsName : classes) {
                        try {
                            Class<?> cls = Class.forName(clsName);
                            Method getInst = cls.getMethod("getInstance");
                            getInst.setAccessible(true);
                            instance = getInst.invoke(null);
                            if (instance != null) {
                                inject = cls.getMethod(
                                        "injectInputEvent", InputEvent.class, int.class);
                                inject.setAccessible(true);
                                break;
                            }
                        } catch (Throwable ignored) {
                            instance = null;
                            inject = null;
                        }
                    }
                    if (instance == null && context != null) {
                        Object svc = context.getSystemService(Context.INPUT_SERVICE);
                        if (svc != null) {
                            inject = svc.getClass().getMethod(
                                    "injectInputEvent", InputEvent.class, int.class);
                            inject.setAccessible(true);
                            instance = svc;
                        }
                    }
                    managerInstance = instance;
                    injectMethod = inject;
                    return managerInstance != null && injectMethod != null;
                } catch (Throwable t) {
                    rememberError(t);
                    managerInstance = null;
                    injectMethod = null;
                    return false;
                }
            }
        }

        static boolean tap(int targetDisplayId, float x, float y) {
            if (!ensureReady()) {
                return false;
            }
            try {
                long downTime = SystemClock.uptimeMillis();
                return injectMotion(targetDisplayId, downTime, downTime,
                        MotionEvent.ACTION_DOWN, x, y, MODE_WAIT_FOR_FINISH)
                        && injectMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP, x, y, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                rememberError(t);
                return false;
            }
        }

        static boolean longpress(int targetDisplayId, float x, float y, int durationMs) {
            if (!ensureReady()) {
                return false;
            }
            try {
                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(targetDisplayId, downTime, downTime,
                        MotionEvent.ACTION_DOWN, x, y, MODE_WAIT_FOR_FINISH)) {
                    return false;
                }
                sleepQuietly(durationMs);
                return injectMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP, x, y, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                rememberError(t);
                return false;
            }
        }

        static boolean swipe(int targetDisplayId, float x1, float y1, float x2, float y2,
                             int durationMs, float curve, boolean hasCtrlPt,
                             float ctrlX, float ctrlY) {
            if (!ensureReady()) {
                return false;
            }
            try {
                boolean curved = hasCtrlPt || Math.abs(curve) > 0.5f;
                float cx = ctrlX;
                float cy = ctrlY;
                if (!hasCtrlPt && curved) {
                    float dx = x2 - x1;
                    float dy = y2 - y1;
                    float len = (float) Math.hypot(dx, dy);
                    if (len > 1f) {
                        cx = (x1 + x2) * 0.5f - (dy / len) * curve;
                        cy = (y1 + y2) * 0.5f + (dx / len) * curve;
                    } else {
                        curved = false;
                    }
                }
                int steps = Math.max(4, Math.min(60, durationMs / 16));
                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(targetDisplayId, downTime, downTime,
                        MotionEvent.ACTION_DOWN, x1, y1, MODE_WAIT_FOR_FINISH)) {
                    return false;
                }
                for (int i = 1; i <= steps; i++) {
                    long targetTime = downTime + (long) durationMs * i / steps;
                    long waitMs = targetTime - SystemClock.uptimeMillis();
                    if (waitMs > 0L) {
                        sleepQuietly(waitMs);
                    }
                    float t = i / (float) steps;
                    float x;
                    float y;
                    if (curved) {
                        float u = 1f - t;
                        x = u * u * x1 + 2f * u * t * cx + t * t * x2;
                        y = u * u * y1 + 2f * u * t * cy + t * t * y2;
                    } else {
                        x = x1 + (x2 - x1) * t;
                        y = y1 + (y2 - y1) * t;
                    }
                    if (!injectMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE, x, y, MODE_ASYNC)) {
                        return false;
                    }
                }
                return injectMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP, x2, y2, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                rememberError(t);
                return false;
            }
        }

        static boolean drag(int targetDisplayId, float x1, float y1, float x2, float y2,
                            int holdStartMs, int dwellEndMs, int durationMs) {
            if (!ensureReady()) {
                return false;
            }
            try {
                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(targetDisplayId, downTime, downTime,
                        MotionEvent.ACTION_DOWN, x1, y1, MODE_WAIT_FOR_FINISH)) {
                    return false;
                }
                sleepQuietly(holdStartMs);
                int steps = Math.max(6, Math.min(60, durationMs / 16));
                long moveStart = SystemClock.uptimeMillis();
                for (int i = 1; i <= steps; i++) {
                    long targetTime = moveStart + (long) durationMs * i / steps;
                    long waitMs = targetTime - SystemClock.uptimeMillis();
                    if (waitMs > 0L) {
                        sleepQuietly(waitMs);
                    }
                    float t = i / (float) steps;
                    // smoothstep 缓入缓出
                    float eased = t * t * (3f - 2f * t);
                    float x = x1 + (x2 - x1) * eased;
                    float y = y1 + (y2 - y1) * eased;
                    if (!injectMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE, x, y, MODE_ASYNC)) {
                        return false;
                    }
                }
                sleepQuietly(dwellEndMs);
                return injectMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP, x2, y2, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                rememberError(t);
                return false;
            }
        }

        static boolean pinch(int targetDisplayId, float cx, float cy,
                             float startDist, float endDist, float angleDeg, int durationMs) {
            if (!ensureReady()) {
                return false;
            }
            try {
                double rad = Math.toRadians(angleDeg);
                float cos = (float) Math.cos(rad);
                float sin = (float) Math.sin(rad);
                float hs = startDist * 0.5f;
                float x0s = cx - hs * cos;
                float y0s = cy - hs * sin;
                float x1s = cx + hs * cos;
                float y1s = cy + hs * sin;

                long downTime = SystemClock.uptimeMillis();
                if (!injectMotion(targetDisplayId, downTime, downTime,
                        MotionEvent.ACTION_DOWN, x0s, y0s, MODE_WAIT_FOR_FINISH)) {
                    return false;
                }
                int pointerDownAction = MotionEvent.ACTION_POINTER_DOWN
                        | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                if (!injectTwoFingerMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        pointerDownAction, x0s, y0s, x1s, y1s, MODE_WAIT_FOR_FINISH)) {
                    return false;
                }

                int steps = Math.max(6, Math.min(60, durationMs / 16));
                long moveStart = SystemClock.uptimeMillis();
                float curX0 = x0s;
                float curY0 = y0s;
                float curX1 = x1s;
                float curY1 = y1s;
                for (int i = 1; i <= steps; i++) {
                    long targetTime = moveStart + (long) durationMs * i / steps;
                    long waitMs = targetTime - SystemClock.uptimeMillis();
                    if (waitMs > 0L) {
                        sleepQuietly(waitMs);
                    }
                    float t = i / (float) steps;
                    float half = (startDist + (endDist - startDist) * t) * 0.5f;
                    curX0 = cx - half * cos;
                    curY0 = cy - half * sin;
                    curX1 = cx + half * cos;
                    curY1 = cy + half * sin;
                    if (!injectTwoFingerMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE, curX0, curY0, curX1, curY1, MODE_ASYNC)) {
                        return false;
                    }
                }

                int pointerUpAction = MotionEvent.ACTION_POINTER_UP
                        | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                if (!injectTwoFingerMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        pointerUpAction, curX0, curY0, curX1, curY1, MODE_WAIT_FOR_FINISH)) {
                    return false;
                }
                return injectMotion(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP, curX0, curY0, MODE_WAIT_FOR_FINISH);
            } catch (Throwable t) {
                rememberError(t);
                return false;
            }
        }

        static boolean key(int targetDisplayId, int keyCode, int metaState) {
            if (!ensureReady()) {
                return false;
            }
            try {
                long downTime = SystemClock.uptimeMillis();
                return injectKey(targetDisplayId, downTime, downTime,
                        KeyEvent.ACTION_DOWN, keyCode, metaState)
                        && injectKey(targetDisplayId, downTime, SystemClock.uptimeMillis(),
                        KeyEvent.ACTION_UP, keyCode, metaState);
            } catch (Throwable t) {
                rememberError(t);
                return false;
            }
        }

        static boolean text(int targetDisplayId, String text) {
            if (!ensureReady() || text == null || text.isEmpty()) {
                return false;
            }
            try {
                if (virtualKcm == null) {
                    virtualKcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
                }
                KeyEvent[] events = virtualKcm.getEvents(text.toCharArray());
                if (events == null || events.length == 0) {
                    return false;
                }
                long baseTime = SystemClock.uptimeMillis();
                for (int i = 0; i < events.length; i++) {
                    KeyEvent src = events[i];
                    KeyEvent ev = new KeyEvent(
                            baseTime, baseTime + i, src.getAction(), src.getKeyCode(),
                            src.getRepeatCount(), src.getMetaState(),
                            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, src.getFlags(),
                            InputDevice.SOURCE_KEYBOARD);
                    setDisplayIdMethod.invoke(ev, targetDisplayId);
                    Object result = injectMethod.invoke(managerInstance, ev, MODE_WAIT_FOR_FINISH);
                    if (!Boolean.TRUE.equals(result)) {
                        return false;
                    }
                }
                return true;
            } catch (Throwable t) {
                rememberError(t);
                return false;
            }
        }

        private static boolean injectMotion(int targetDisplayId, long downTime, long eventTime,
                                            int action, float x, float y, int mode)
                throws Exception {
            float pressure = action == MotionEvent.ACTION_UP ? 0.0f : 1.0f;
            MotionEvent event = MotionEvent.obtain(
                    downTime, eventTime, action, x, y,
                    pressure, 1.0f, 0, 1.0f, 1.0f, 0, 0);
            try {
                event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                setDisplayIdMethod.invoke(event, targetDisplayId);
                Object result = injectMethod.invoke(managerInstance, event, mode);
                return Boolean.TRUE.equals(result);
            } finally {
                event.recycle();
            }
        }

        private static boolean injectTwoFingerMotion(int targetDisplayId, long downTime,
                                                     long eventTime, int action,
                                                     float x0, float y0, float x1, float y1,
                                                     int mode) throws Exception {
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
            props[0] = new MotionEvent.PointerProperties();
            props[0].id = 0;
            props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[1] = new MotionEvent.PointerProperties();
            props[1].id = 1;
            props[1].toolType = MotionEvent.TOOL_TYPE_FINGER;

            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
            coords[0] = new MotionEvent.PointerCoords();
            coords[0].x = x0;
            coords[0].y = y0;
            coords[0].pressure = 1.0f;
            coords[0].size = 1.0f;
            coords[1] = new MotionEvent.PointerCoords();
            coords[1].x = x1;
            coords[1].y = y1;
            coords[1].pressure = 1.0f;
            coords[1].size = 1.0f;

            MotionEvent event = MotionEvent.obtain(
                    downTime, eventTime, action, 2, props, coords,
                    0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                setDisplayIdMethod.invoke(event, targetDisplayId);
                Object result = injectMethod.invoke(managerInstance, event, mode);
                return Boolean.TRUE.equals(result);
            } finally {
                event.recycle();
            }
        }

        private static boolean injectKey(int targetDisplayId, long downTime, long eventTime,
                                         int action, int keyCode, int metaState) throws Exception {
            KeyEvent event = new KeyEvent(
                    downTime, eventTime, action, keyCode, 0, metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                    InputDevice.SOURCE_KEYBOARD);
            setDisplayIdMethod.invoke(event, targetDisplayId);
            Object result = injectMethod.invoke(managerInstance, event, MODE_WAIT_FOR_FINISH);
            return Boolean.TRUE.equals(result);
        }

        private static void sleepQuietly(long ms) {
            if (ms <= 0L) {
                return;
            }
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean validPoint(DisplaySlot slot, int x, int y) {
        if (slot == null) {
            return false;
        }
        return x >= 0 && y >= 0 && x < slot.slotWidth && y < slot.slotHeight;
    }

    private static int[] parseKeySpec(String name, int initialMeta) throws InvalidParameterException {
        String raw = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) {
            return new int[]{-1, initialMeta};
        }
        int meta = initialMeta;
        String base = raw;
        if (raw.contains("+")) {
            String[] parts = raw.split("\\+");
            base = parts[parts.length - 1].trim();
            for (int i = 0; i < parts.length - 1; i++) {
                String mod = parts[i].trim();
                switch (mod) {
                    case "ctrl":
                    case "control":
                        meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
                        break;
                    case "shift":
                        meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
                        break;
                    case "alt":
                        meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
                        break;
                    default:
                        return new int[]{-1, meta};
                }
            }
        }
        return new int[]{keyCode(base), meta};
    }

    private static int keyCode(String name) throws InvalidParameterException {
        String key = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (key.matches("\\d{1,5}")) {
            int parsed = Integer.parseInt(key);
            if (parsed <= 0) {
                throw new InvalidParameterException("key code must be > 0");
            }
            return parsed;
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
            case "up":
                return KeyEvent.KEYCODE_DPAD_UP;
            case "down":
                return KeyEvent.KEYCODE_DPAD_DOWN;
            case "left":
                return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right":
                return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "space":
                return KeyEvent.KEYCODE_SPACE;
            case "move_home":
                return KeyEvent.KEYCODE_MOVE_HOME;
            case "move_end":
            case "end":
                return KeyEvent.KEYCODE_MOVE_END;
            default:
                if (key.length() == 1 && key.charAt(0) >= 'a' && key.charAt(0) <= 'z') {
                    return KeyEvent.KEYCODE_A + (key.charAt(0) - 'a');
                }
                int fromStr = KeyEvent.keyCodeFromString("KEYCODE_" + key.toUpperCase(Locale.ROOT));
                return fromStr > 0 ? fromStr : -1;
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
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread readerThread = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[2048];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    synchronized (output) {
                        if (output.size() < 16384) {
                            output.write(buffer, 0, Math.min(n, 16384 - output.size()));
                        }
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
            process.destroyForcibly();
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
            restoreImeIfNeeded();
        } catch (Throwable ignored) {
        }
        try {
            if (imeWatchdog != null) {
                imeWatchdog.shutdownNow();
                imeWatchdog = null;
            }
        } catch (Throwable ignored) {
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
            if (displayManager != null && displayListener != null) {
                displayManager.unregisterDisplayListener(displayListener);
                displayListener = null;
            }
        } catch (Throwable ignored) {
        }
        List<DisplaySlot> toRelease;
        synchronized (SLOTS_LOCK) {
            toRelease = new ArrayList<>(SLOTS.values());
            SLOTS.clear();
            primaryDisplayId = -1;
        }
        for (DisplaySlot slot : toRelease) {
            releaseSlotResources(slot);
        }
        synchronized (FRAME_LOCK) {
            FRAME_LOCK.notifyAll();
        }
        try {
            ThreadPoolExecutor pool = clientPool;
            clientPool = null;
            if (pool != null) {
                pool.shutdownNow();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (instanceLockSocket != null) {
                instanceLockSocket.close();
                instanceLockSocket = null;
            }
        } catch (Throwable ignored) {
        }
        System.exit(0);
    }

    // ------------------------------------------------------------------
    // 参数与 HTTP 工具
    // ------------------------------------------------------------------

    private static boolean hasFlag(String[] args, String key) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasArg(String[] args, String key) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i]) || args[i].startsWith(key + "=")) {
                return true;
            }
        }
        return false;
    }

    private static String strArg(String[] args, String key, String fallback) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                return i + 1 < args.length ? args[i + 1] : fallback;
            }
            if (args[i].startsWith(key + "=")) {
                return args[i].substring(key.length() + 1);
            }
        }
        return fallback;
    }

    private static int intArg(String[] args, String key, int fallback) {
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                if (i + 1 < args.length) {
                    try {
                        return Integer.parseInt(args[i + 1]);
                    } catch (NumberFormatException e) {
                        return fallback;
                    }
                }
                return fallback;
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
        for (int i = 0; i < args.length; i++) {
            if (key.equals(args[i])) {
                if (i + 1 < args.length) {
                    try {
                        return Long.parseLong(args[i + 1]);
                    } catch (NumberFormatException e) {
                        return fallback;
                    }
                }
                return fallback;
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

    private static String displayState(DisplaySlot slot) {
        try {
            if (slot == null || slot.virtualDisplay == null
                    || slot.virtualDisplay.getDisplay() == null) {
                return "unknown";
            }
            int state = slot.virtualDisplay.getDisplay().getState();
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

    private static boolean hasParam(JSONObject body, Uri uri, String key) {
        if (body != null && body.has(key) && !body.isNull(key)) {
            return true;
        }
        try {
            return uri.getQueryParameter(key) != null;
        } catch (Throwable t) {
            return false;
        }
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

    private static int intParam(JSONObject body, Uri uri, String key, int fallback)
            throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (!Double.isFinite(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                    throw new InvalidParameterException(key + " out of range");
                }
                return (int) d;
            }
        }
        String value = param(body, uri, key).trim();
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            double d = Double.parseDouble(value);
            if (!Double.isFinite(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw new InvalidParameterException(key + " out of range");
            }
            return (int) d;
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key + " is not a valid number");
        }
    }

    private static long longParam(JSONObject body, Uri uri, String key, long fallback)
            throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Number) {
                return ((Number) raw).longValue();
            }
        }
        String value = param(body, uri, key).trim();
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key + " is not a valid long");
        }
    }

    private static float floatParam(JSONObject body, Uri uri, String key, float fallback)
            throws InvalidParameterException {
        if (body != null && body.has(key) && !body.isNull(key)) {
            Object raw = body.opt(key);
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (!Double.isFinite(d)) {
                    throw new InvalidParameterException(key + " out of range");
                }
                return (float) d;
            }
        }
        String value = param(body, uri, key).trim();
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            double d = Double.parseDouble(value);
            if (!Double.isFinite(d)) {
                throw new InvalidParameterException(key + " out of range");
            }
            return (float) d;
        } catch (NumberFormatException e) {
            throw new InvalidParameterException(key + " is not a valid float");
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
        return Json.ok();
    }

    private static JSONObject error(String code) {
        return Json.error(code);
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

    private static void sendJsonSafe(OutputStream out, int code, JSONObject object) {
        if (out == null || object == null) {
            return;
        }
        try {
            sendJson(out, code, object);
        } catch (Throwable ignored) {
        }
    }

    private static void sendJson(OutputStream out, int code, JSONObject object)
            throws IOException {
        sendBytes(out, code, "application/json; charset=utf-8",
                object.toString().getBytes(StandardCharsets.UTF_8), null, false);
    }

    private static boolean sendJsonKeepAlive(OutputStream out, int code, JSONObject object,
                                             boolean keepAlive) throws IOException {
        boolean effectiveKeepAlive = keepAlive && code < 400;
        return sendBytes(out, code, "application/json; charset=utf-8",
                object.toString().getBytes(StandardCharsets.UTF_8), null, effectiveKeepAlive);
    }

    private static boolean sendNotModified(OutputStream out, Map<String, String> extraHeaders,
                                           boolean keepAlive) throws IOException {
        byte[] head = responseHead(304, null, -1, extraHeaders, keepAlive)
                .getBytes(StandardCharsets.ISO_8859_1);
        out.write(head);
        out.flush();
        return keepAlive;
    }

    private static boolean sendBytes(OutputStream out, int code, String contentType, byte[] body,
                                     Map<String, String> extraHeaders, boolean keepAlive)
            throws IOException {
        boolean effectiveKeepAlive = keepAlive && code < 400;
        byte[] head = responseHead(code, contentType, body.length, extraHeaders, effectiveKeepAlive)
                .getBytes(StandardCharsets.ISO_8859_1);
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

    private static String sanitizeHeaderValue(String value) {
        if (value == null || value.isEmpty()) {
            return "application/octet-stream";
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
        return cleaned.isEmpty() ? "application/octet-stream" : cleaned;
    }

    private static String responseHead(int code, String contentType, int length,
                                       Map<String, String> extraHeaders, boolean keepAlive) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        if (contentType != null && !contentType.isEmpty()) {
            sb.append("Content-Type: ").append(sanitizeHeaderValue(contentType)).append("\r\n");
        }
        if (length >= 0) {
            sb.append("Content-Length: ").append(length).append("\r\n");
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k != null && !k.isEmpty() && v != null) {
                    sb.append(sanitizeHeaderValue(k)).append(": ")
                            .append(sanitizeHeaderValue(v)).append("\r\n");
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
            case 413:
                return "Payload Too Large";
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
}
