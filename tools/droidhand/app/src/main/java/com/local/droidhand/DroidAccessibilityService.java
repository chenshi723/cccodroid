package com.local.droidhand;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DroidHand 无障碍服务（Wave 1/2/3 核心调度引擎）：
 * - 多窗口采集与 Z-order 遮挡剪枝（WindowCollector）及请求级快照去重；
 * - 全部树遍历与节点操作脱离主线程，受 TraversalGuard 深度/总量/超时/取消保护；
 * - 动态事件订阅 arm/settle/disarm（闲时仅监听窗口切换，活跃时 50ms 节流订阅内容/文本/焦点事件）；
 * - 按需引用计数开关 FLAG_INCLUDE_NOT_IMPORTANT_VIEWS；
 * - 自适应截屏限频（API 31+ 默认 350ms，仅 errorCode=3 回退 1050ms，成功后恢复）；
 * - 语义紧凑树 + SnapshotCache + observe 分级视觉回退；
 * - 三级输入管线（ACTION_SET_TEXT -> DroidHandImeService -> 敏感剪贴板+ACTION_PASTE）与服务端 /screen/wait。
 */
public class DroidAccessibilityService extends AccessibilityService {

    private static final String TAG = "DroidHand";
    private static final long SCREENSHOT_MIN_INTERVAL_FAST_MS = 350L;
    private static final long SCREENSHOT_MIN_INTERVAL_SLOW_MS = 1050L;
    private static final long LAUNCH_VERIFY_POLL_MS = 800L;
    private static final int EVENT_NOTIFICATION_TIMEOUT_MS = 50;
    private static final int IDLE_EVENT_TYPES = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
    private static final int ARMED_EVENT_TYPES = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            | AccessibilityEvent.TYPE_VIEW_FOCUSED;

    private static volatile DroidAccessibilityService instance;
    private static volatile boolean active;
    private static volatile String lastEventPackage = "";
    private static volatile String lastEventClass = "";

    private static final ThreadLocal<Boolean> IN_A11Y_WORKER = new ThreadLocal<>();
    private static final AtomicLong VSCREEN_CLIPBOARD_SEQ = new AtomicLong(0L);

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService a11yExecutor = new ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8),
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "droidhand-a11y");
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.AbortPolicy());
    private final ExecutorService screenshotExecutor = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "droidhand-shot");
                    t.setDaemon(true);
                    return t;
                }
            });
    private final InputController inputController = new InputController();
    private final Object screenshotRateLock = new Object();
    private final Set<ScreenshotWaiter> activeScreenshotWaiters =
            Collections.synchronizedSet(new HashSet<>());
    private final Object serviceInfoLock = new Object();
    private final Object eventWaitLock = new Object();

    private long lastBridgeAttempt;
    private long lastScreenshotAttemptMs;
    private volatile long currentScreenshotIntervalMs =
            Build.VERSION.SDK_INT >= 31
                    ? SCREENSHOT_MIN_INTERVAL_FAST_MS
                    : SCREENSHOT_MIN_INTERVAL_SLOW_MS;

    private int importantRefCount;
    private int activeWaitRefCount;
    private volatile long lastAnyEventAtMs;
    private volatile long lastFocusEventAtMs;
    private volatile String lastFocusPackage = "";

    private interface A11yTask<T> {
        T run(TraversalGuard guard) throws Exception;
    }

    private static final class ScreenshotWaiter {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean abandoned = new AtomicBoolean(false);
        final AtomicReference<Bitmap> bitmapRef = new AtomicReference<>();
        final AtomicReference<String> failureRef = new AtomicReference<>();
    }

    public static final class TargetInfo {
        public final String label;
        public final Rect bounds;
        public final boolean password;
        public final boolean found;
        public final int x;
        public final int y;
        public final String error;
        public final JSONObject errorJson;

        TargetInfo(String label, Rect bounds, boolean password) {
            this(label, bounds, password, true,
                    bounds != null ? bounds.centerX() : -1,
                    bounds != null ? bounds.centerY() : -1,
                    "", null);
        }

        TargetInfo(String label, Rect bounds, boolean password, boolean found,
                   int x, int y, String error, JSONObject errorJson) {
            this.label = label == null ? "" : label;
            this.bounds = bounds == null ? null : new Rect(bounds);
            this.password = password;
            this.found = found;
            this.x = x;
            this.y = y;
            this.error = error == null ? "" : error;
            this.errorJson = errorJson;
        }
    }

    public static final class CompactSnapshotOutcome {
        public final SnapshotCache.SnapshotResult snapshot;
        public final JSONObject error;

        CompactSnapshotOutcome(SnapshotCache.SnapshotResult snapshot, JSONObject error) {
            this.snapshot = snapshot;
            this.error = error;
        }

        public boolean ok() {
            return snapshot != null && error == null;
        }
    }

    public static DroidAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isConnected() {
        return instance != null && active;
    }

    public static String lastPackageName() {
        return lastEventPackage;
    }

    public static void beginRequestScope() {
        WindowCollector.beginRequestScope();
    }

    public static void endRequestScope() {
        WindowCollector.endRequestScope();
    }

    public static void invalidateRequestScope() {
        WindowCollector.invalidateRequestScope();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        active = true;
        lastEventPackage = "";
        lastEventClass = "";
        lastAnyEventAtMs = SystemClock.elapsedRealtime();
        lastFocusEventAtMs = 0L;
        lastFocusPackage = "";
        AppIndex.registerReceiver(this);
        applyAccessibilityFlags();
        maybeStartBridge(true);
        Log.i(TAG, "accessibility service connected (multi-window mode)");
    }

    /** 初始化闲时无障碍配置：默认关闭 FLAG_INCLUDE_NOT_IMPORTANT_VIEWS，设置 50ms 节流。 */
    private void applyAccessibilityFlags() {
        synchronized (serviceInfoLock) {
            importantRefCount = 0;
            activeWaitRefCount = 0;
            updateServiceInfoLocked();
        }
    }

    private void updateServiceInfoLocked() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) {
                return;
            }
            int flags = info.flags;
            flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            if (importantRefCount > 0) {
                flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            } else {
                flags &= ~AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            }
            info.flags = flags;
            info.eventTypes = activeWaitRefCount > 0 ? ARMED_EVENT_TYPES : IDLE_EVENT_TYPES;
            info.notificationTimeout = EVENT_NOTIFICATION_TIMEOUT_MS;
            setServiceInfo(info);
        } catch (Throwable t) {
            Log.w(TAG, "updateServiceInfoLocked failed", t);
        }
    }

    private void pushImportantViews() {
        synchronized (serviceInfoLock) {
            importantRefCount++;
            if (importantRefCount == 1) {
                updateServiceInfoLocked();
            }
        }
    }

    private void popImportantViews() {
        synchronized (serviceInfoLock) {
            if (importantRefCount > 0) {
                importantRefCount--;
                if (importantRefCount == 0) {
                    updateServiceInfoLocked();
                }
            }
        }
    }

    public void armEvents() {
        synchronized (serviceInfoLock) {
            activeWaitRefCount++;
            if (activeWaitRefCount == 1) {
                updateServiceInfoLocked();
            }
        }
    }

    public void disarmEvents() {
        synchronized (serviceInfoLock) {
            if (activeWaitRefCount > 0) {
                activeWaitRefCount--;
                if (activeWaitRefCount == 0) {
                    updateServiceInfoLocked();
                }
            }
        }
    }

    /**
     * 无障碍连上后自动拉起本地桥。
     * 仅在致命端口绑定失败（"bind_failed"）时抑制自动重试；
     * 若上次因后台启动前台服务受限（"fgs_restricted"）失败，允许在后续窗口事件中自愈重试。
     */
    private void maybeStartBridge(boolean force) {
        try {
            if (HttpBridgeService.isRunning()) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (!force && now - lastBridgeAttempt < 30000L) {
                return;
            }
            lastBridgeAttempt = now;
            SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
            if (!prefs.getBoolean(MainActivity.KEY_SERVER_ON, true)) {
                return;
            }
            if ("bind_failed".equals(HttpBridgeService.lastErrorType())) {
                return;
            }
            Intent intent = new Intent(this, HttpBridgeService.class);
            startForegroundService(intent);
            Log.i(TAG, "auto-start HttpBridgeService requested");
        } catch (Throwable t) {
            Log.w(TAG, "auto-start HttpBridgeService failed", t);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        lastAnyEventAtMs = now;
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence pkg = event.getPackageName();
            if (pkg != null && pkg.length() > 0) {
                lastEventPackage = pkg.toString();
            }
            CharSequence cls = event.getClassName();
            if (cls != null && cls.length() > 0) {
                lastEventClass = cls.toString();
            }
            maybeStartBridge(false);
        } else if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            lastFocusEventAtMs = now;
            CharSequence pkg = event.getPackageName();
            if (pkg != null && pkg.length() > 0) {
                lastFocusPackage = pkg.toString();
            }
        }
        synchronized (eventWaitLock) {
            eventWaitLock.notifyAll();
        }
    }

    @Override
    public void onInterrupt() {
        // 无持续反馈。
    }

    @Override
    public boolean onUnbind(Intent intent) {
        active = false;
        if (instance == this) {
            instance = null;
        }
        AppIndex.unregisterReceiver(this);
        cancelActiveScreenshots();
        synchronized (eventWaitLock) {
            eventWaitLock.notifyAll();
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        active = false;
        if (instance == this) {
            instance = null;
        }
        AppIndex.unregisterReceiver(this);
        cancelActiveScreenshots();
        synchronized (eventWaitLock) {
            eventWaitLock.notifyAll();
        }
        a11yExecutor.shutdownNow();
        screenshotExecutor.shutdownNow();
        inputController.shutdown();
        super.onDestroy();
    }

    private void cancelActiveScreenshots() {
        List<ScreenshotWaiter> snapshot;
        synchronized (activeScreenshotWaiters) {
            snapshot = new ArrayList<>(activeScreenshotWaiters);
            activeScreenshotWaiters.clear();
        }
        for (ScreenshotWaiter waiter : snapshot) {
            waiter.abandoned.set(true);
            waiter.failureRef.compareAndSet(null, "screenshot_service_destroyed");
            waiter.latch.countDown();
        }
    }

    public boolean waitForFocus(long timeoutMs) {
        long clamped = Math.max(50L, Math.min(timeoutMs <= 0L ? 450L : timeoutMs, 5000L));
        long startFocusAt = lastFocusEventAtMs;
        long deadline = SystemClock.elapsedRealtime() + clamped;
        armEvents();
        try {
            synchronized (eventWaitLock) {
                while (active && lastFocusEventAtMs <= startFocusAt) {
                    long rem = deadline - SystemClock.elapsedRealtime();
                    if (rem <= 0L) {
                        return false;
                    }
                    try {
                        eventWaitLock.wait(Math.min(rem, 100L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            return lastFocusEventAtMs > startFocusAt;
        } finally {
            disarmEvents();
        }
    }

    public boolean waitForSettle(int display, long quietMs, long timeoutMs) {
        return waitForSettle(display, quietMs, timeoutMs, 0L);
    }

    public boolean waitForSettle(int display, long quietMs, long timeoutMs, long afterSeq) {
        long quiet = Math.max(50L, Math.min(quietMs <= 0L ? 180L : quietMs, 2000L));
        long timeout = Math.max(100L, Math.min(timeoutMs <= 0L ? 1200L : timeoutMs, 10000L));
        if (display > 0) {
            try {
                JSONObject res = VscreenManager.waitSettle(
                        this, display, (int) quiet, (int) timeout, afterSeq);
                return res != null && res.optBoolean("settled", res.optBoolean("ok", false));
            } catch (Throwable ignored) {
                return false;
            }
        }
        long start = SystemClock.elapsedRealtime();
        long deadline = start + timeout;
        armEvents();
        try {
            synchronized (eventWaitLock) {
                while (active) {
                    long now = SystemClock.elapsedRealtime();
                    long lastEvent = Math.max(start, lastAnyEventAtMs);
                    if (now - lastEvent >= quiet) {
                        return true;
                    }
                    long rem = deadline - now;
                    if (rem <= 0L) {
                        return false;
                    }
                    long waitFor = Math.min(rem, Math.max(20L, quiet - (now - lastEvent)));
                    try {
                        eventWaitLock.wait(waitFor);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            return false;
        } finally {
            disarmEvents();
        }
    }

    private static final class WindowReadiness {
        final boolean hasWindow;
        final boolean matchesExpected;
        final boolean stopImmediately;
        final String topPackage;

        WindowReadiness(boolean hasWindow, boolean matchesExpected,
                        boolean stopImmediately, String topPackage) {
            this.hasWindow = hasWindow;
            this.matchesExpected = matchesExpected;
            this.stopImmediately = stopImmediately;
            this.topPackage = topPackage == null ? "" : topPackage;
        }
    }

    private WindowReadiness probeWindowReadiness(int display, String expectedPkg) {
        final int targetDisplay = Math.max(0, display);
        final String expPkg = expectedPkg == null ? "" : expectedPkg.trim();
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH, TraversalGuard.DEFAULT_MAX_VISITED, 1500L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, false, "");
                try {
                    if (snapshot.hasProtectedPackage() || snapshot.hostActiveOrFocused) {
                        return new WindowReadiness(true, false, true, "");
                    }
                    List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
                    if (included.isEmpty()) {
                        return new WindowReadiness(false, false, false, "");
                    }
                    String topPkg = WindowCollector.preferredPackage(included);
                    boolean matches = !expPkg.isEmpty() && expPkg.equals(topPkg);
                    return new WindowReadiness(true, matches, false, topPkg);
                } finally {
                    snapshot.recycle();
                }
            }, guard, 2000L);
        } catch (Throwable ignored) {
            return new WindowReadiness(false, false, false, "");
        }
    }

    /**
     * Activity 切换/跳转后的窗口就绪与渲染静默等待：
     * - 副屏先按 preFrameSeq 等新帧落地并静默，避免旧帧导致 0ms 假静默；
     * - 再轮询等待目标显示器活跃窗口就绪，消除切换瞬间的 no_active_window 竞态；
     * - 命中受保护包/宿主窗口时立即返回，交由上层安全策略拦截。
     */
    public boolean waitForActivityTransition(int display, String expectedPkg, String prePkg,
                                             long preFrameSeq, long timeoutMs) {
        int targetDisplay = Math.max(0, display);
        long totalTimeout = Math.max(300L, Math.min(timeoutMs <= 0L ? 1500L : timeoutMs, 5000L));
        long start = SystemClock.elapsedRealtime();
        long deadline = start + totalTimeout;
        String expPkg = expectedPkg == null ? "" : expectedPkg.trim();
        String oldPkg = prePkg == null ? "" : prePkg.trim();
        boolean expectPkgChange = !expPkg.isEmpty() && !expPkg.equals(oldPkg);

        if (targetDisplay > 0) {
            long settleBudget = Math.min(1100L, Math.max(350L, totalTimeout - 250L));
            if (preFrameSeq > 0L) {
                waitForSettle(targetDisplay, 180L, settleBudget, preFrameSeq);
            } else {
                waitForSettle(targetDisplay, 200L, Math.min(700L, settleBudget), 0L);
            }
        } else {
            long settleBudget = Math.min(800L, Math.max(300L, totalTimeout - 300L));
            waitForSettle(0, 200L, settleBudget, 0L);
        }

        armEvents();
        try {
            while (active) {
                WindowCollector.invalidateRequestScope();
                WindowReadiness readiness = probeWindowReadiness(targetDisplay, expPkg);
                if (readiness.stopImmediately) {
                    return true;
                }
                long now = SystemClock.elapsedRealtime();
                if (readiness.hasWindow) {
                    if (!expectPkgChange || readiness.matchesExpected) {
                        return true;
                    }
                    if (!oldPkg.isEmpty() && !oldPkg.equals(readiness.topPackage)
                            && (now - start) >= 350L) {
                        return true;
                    }
                }
                long rem = deadline - now;
                if (rem <= 0L) {
                    return readiness.hasWindow;
                }
                synchronized (eventWaitLock) {
                    try {
                        eventWaitLock.wait(Math.min(rem, 80L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return readiness.hasWindow;
                    }
                }
            }
            return false;
        } finally {
            disarmEvents();
        }
    }

    /**
     * IME commitText 后的渲染静默等待：
     * - 副屏按 commit 前记录的 preFrameSeq 等待至少 1 帧新画面落地并静默 220ms（兼顾搜索联想防抖与 500ms 光标闪烁）；
     * - 主屏等待文本/内容无障碍事件或最小渲染窗口后静默，确保紧随其后的 observation 拿到新文本画面。
     */
    private boolean waitAfterImeCommit(int display, long preFrameSeq, long preEventAt,
                                       boolean submit) {
        int targetDisplay = Math.max(0, display);
        long quietMs = 220L;
        if (targetDisplay > 0) {
            long budget = submit ? 1500L : 1100L;
            if (preFrameSeq > 0L) {
                return waitForSettle(targetDisplay, quietMs, budget, preFrameSeq);
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            return waitForSettle(targetDisplay, 200L, 800L, 0L);
        }

        long timeout = submit ? 1400L : 1000L;
        long minFallbackMs = 260L;
        long start = SystemClock.elapsedRealtime();
        long deadline = start + timeout;
        armEvents();
        try {
            synchronized (eventWaitLock) {
                while (active) {
                    long now = SystemClock.elapsedRealtime();
                    boolean sawEvent = lastAnyEventAtMs > preEventAt;
                    if (sawEvent) {
                        long quietFor = now - lastAnyEventAtMs;
                        if (quietFor >= quietMs) {
                            return true;
                        }
                        long rem = deadline - now;
                        if (rem <= 0L) {
                            return false;
                        }
                        try {
                            eventWaitLock.wait(Math.min(rem, Math.max(20L, quietMs - quietFor)));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    } else {
                        long elapsed = now - start;
                        if (elapsed >= minFallbackMs) {
                            return true;
                        }
                        long rem = Math.min(deadline - now, minFallbackMs - elapsed);
                        if (rem <= 0L) {
                            return true;
                        }
                        try {
                            eventWaitLock.wait(Math.min(rem, 60L));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                }
            }
            return false;
        } finally {
            disarmEvents();
        }
    }

    // ------------------------------------------------------------------
    // 后台执行器调度（脱主线程 + 请求级快照去重）
    // ------------------------------------------------------------------

    private <T> T runA11y(A11yTask<T> task, TraversalGuard guard, long timeoutMs) throws Exception {
        if (Boolean.TRUE.equals(IN_A11Y_WORKER.get())) {
            return task.run(guard);
        }
        Future<T> future;
        try {
            future = a11yExecutor.submit(() -> {
                IN_A11Y_WORKER.set(Boolean.TRUE);
                WindowCollector.beginRequestScope();
                try {
                    return task.run(guard);
                } finally {
                    WindowCollector.endRequestScope();
                    IN_A11Y_WORKER.remove();
                }
            });
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("a11y_busy");
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new RuntimeException(cause);
        } catch (TimeoutException e) {
            guard.cancel();
            future.cancel(true);
            throw new IllegalStateException("a11y_timeout");
        } catch (InterruptedException e) {
            guard.cancel();
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    private <T> T runOnMain(Callable<T> callable, long timeoutMs) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return callable.call();
        }
        FutureTask<T> task = new FutureTask<>(callable);
        mainHandler.post(task);
        try {
            return task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new RuntimeException(cause);
        } catch (TimeoutException e) {
            task.cancel(false);
            throw new IllegalStateException("main_thread_timeout");
        }
    }

    // ------------------------------------------------------------------
    // 冻结安全接口（SPEC §1.3 & §4.3）
    // ------------------------------------------------------------------

    private static JSONObject safetyFailure(Throwable t) {
        if (t instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return Json.error("safety_check_failed");
        }
        if (t instanceof TraversalGuard.TraversalAbortedException
                && "timeout".equals(t.getMessage())) {
            return Json.error("a11y_timeout");
        }
        String msg = t == null ? null : t.getMessage();
        if ("a11y_busy".equals(msg)) {
            return Json.error("a11y_busy");
        }
        if ("a11y_timeout".equals(msg)) {
            return Json.error("a11y_timeout");
        }
        return Json.error("safety_check_failed");
    }

    private static JSONObject mapA11yException(Throwable t) {
        if (t instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return Json.error("a11y_interrupted");
        }
        if (t instanceof TraversalGuard.TraversalAbortedException) {
            return "timeout".equals(t.getMessage())
                    ? Json.error("a11y_timeout")
                    : Json.error("a11y_busy");
        }
        String msg = t == null ? null : t.getMessage();
        if ("a11y_busy".equals(msg)) {
            return Json.error("a11y_busy");
        }
        if ("a11y_timeout".equals(msg)) {
            return Json.error("a11y_timeout");
        }
        return null;
    }

    public JSONObject checkActionSafety(int display, int x, int y) {
        final int targetDisplay = Math.max(0, display);
        TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 4000L);
        try {
            return runA11y(
                    g -> WindowCollector.checkActionSafety(this, targetDisplay, x, y),
                    guard, 4500L);
        } catch (Throwable t) {
            Log.w(TAG, "checkActionSafety failed", t);
            return safetyFailure(t);
        }
    }

    /**
     * 跨包名防误点保护：在点击/输入/滑动落点前，核对目标屏幕实时前台窗口（及落点顶层窗口）
     * 是否仍属于期望包名；若用户已切走应用，立即清快照缓存并返回 409 foreground_package_changed。
     */
    public JSONObject checkForegroundPackage(int display, String expectedPackage, int x, int y) {
        final String expected = expectedPackage == null ? "" : expectedPackage.trim();
        if (expected.isEmpty()) {
            return null;
        }
        final int targetDisplay = Math.max(0, display);
        TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 4000L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, false, "");
                try {
                    JSONObject safety = snapshot.checkActionSafety(x, y);
                    if (safety != null) {
                        SnapshotCache.clear(targetDisplay);
                        return safety;
                    }
                    List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
                    String actual = "";
                    if (x >= 0 && y >= 0) {
                        for (WindowCollector.WindowEntry entry : included) {
                            if (entry.bounds.contains(x, y) && !entry.packageName.isEmpty()) {
                                actual = entry.packageName;
                                break;
                            }
                        }
                    }
                    if (actual.isEmpty()) {
                        actual = WindowCollector.preferredPackage(included);
                    }
                    if (actual.isEmpty()) {
                        for (WindowCollector.WindowEntry entry : snapshot.entries) {
                            if (entry.packageName != null && !entry.packageName.isEmpty()
                                    && (entry.active || entry.focused
                                    || (x >= 0 && y >= 0 && entry.bounds.contains(x, y)))) {
                                actual = entry.packageName;
                                break;
                            }
                        }
                    }
                    if (expected.equals(actual)) {
                        return null;
                    }
                    SnapshotCache.clear(targetDisplay);
                    JSONObject err = Json.error("foreground_package_changed");
                    err.put("display", targetDisplay);
                    err.put("expected_package", expected);
                    err.put("actual_package", actual);
                    err.put("hint", "目标屏幕前台应用已切换为 "
                            + (actual.isEmpty() ? "<unknown>" : actual)
                            + "（原快照为 " + expected
                            + "），已拦截以防误点；请重新 observe 后再操作");
                    return err;
                } finally {
                    snapshot.recycle();
                }
            }, guard, 4500L);
        } catch (Throwable t) {
            Log.w(TAG, "checkForegroundPackage failed", t);
            return safetyFailure(t);
        }
    }

    public JSONObject checkScreenshotSafety(int display) {
        final int targetDisplay = Math.max(0, display);
        TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 4000L);
        try {
            return runA11y(
                    g -> WindowCollector.checkScreenshotSafety(this, targetDisplay),
                    guard, 4500L);
        } catch (Throwable t) {
            Log.w(TAG, "checkScreenshotSafety failed", t);
            return safetyFailure(t);
        }
    }

    public JSONObject checkPasswordSafety(int display, int x, int y, String packageFilter,
                                            boolean raw) {
        if (x < 0 || y < 0) {
            return null;
        }
        final int targetDisplay = Math.max(0, display);
        final boolean rawMode = raw;
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                4000L);
        try {
            Boolean isPassword = runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, rawMode, "");
                try {
                    return InputController.isPasswordAt(snapshot.includedEntries(), x, y, g);
                } finally {
                    snapshot.recycle();
                }
            }, guard, 4500L);
            if (isPassword == null) {
                return Json.error("safety_check_failed");
            }
            return isPassword ? Json.error("password_field_refused") : null;
        } catch (Throwable t) {
            Log.w(TAG, "checkPasswordSafety failed", t);
            return safetyFailure(t);
        }
    }

    public boolean isPasswordAt(int display, int x, int y, String packageFilter, boolean raw) {
        if (x < 0 || y < 0) {
            return false;
        }
        return checkPasswordSafety(display, x, y, packageFilter, raw) != null;
    }

    // ------------------------------------------------------------------
    // 语义快照、Ref 解析与 L2 目标文本解析
    // ------------------------------------------------------------------

    public SnapshotCache.ResolvedRef resolveElementRef(int display, String ref,
                                                       long expectedRev, String expectedSig) {
        return SnapshotCache.resolve(Math.max(0, display), ref, expectedRev, expectedSig);
    }

    public TargetInfo resolveTargetByText(int display, String textQuery, String descQuery,
                                            boolean exact, String packageFilter, boolean raw) {
        return resolveTargetByText(display, textQuery, descQuery, exact, 0, packageFilter, raw);
    }

    public TargetInfo resolveTargetByText(int display, String textQuery, String descQuery,
                                            boolean exact, int index, String packageFilter,
                                            boolean raw) {
        String q = textQuery != null ? textQuery.trim() : "";
        if (q.isEmpty() && descQuery != null) {
            q = descQuery.trim();
        }
        if (q.isEmpty()) {
            return new TargetInfo("", null, false, false, -1, -1, "", null);
        }
        final String query = q;
        final int targetDisplay = Math.max(0, display);
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final int wantedIndex = Math.max(0, index);
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                raw ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                4000L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, raw, filter);
                List<TreeWalker.NodeMatch> matches = new ArrayList<>();
                try {
                    JSONObject safety = snapshot.checkActionSafety(-1, -1);
                    if (safety != null) {
                        SnapshotCache.clear(targetDisplay);
                        return new TargetInfo("", null, false, false, -1, -1,
                                safety.optString("error", "protected_package_blocked"), safety);
                    }
                    List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
                    if (included.isEmpty()) {
                        return new TargetInfo("", null, false, false, -1, -1, "", null);
                    }
                    for (WindowCollector.WindowEntry entry : included) {
                        TreeWalker.collectFromRoot(
                                entry, query, exact, raw, matches, 100, g);
                        if (matches.size() >= 100) {
                            break;
                        }
                    }
                    if (wantedIndex >= matches.size()) {
                        return new TargetInfo("", null, false, false, -1, -1, "", null);
                    }
                    TreeWalker.NodeMatch match = matches.get(wantedIndex);
                    AccessibilityNodeInfo node = match.node;
                    Rect bounds = new Rect();
                    node.getBoundsInScreen(bounds);
                    boolean pwd = false;
                    try {
                        pwd = node.isPassword();
                    } catch (Throwable ignored) {
                    }
                    String label = pwd ? "[PASSWORD]" : TreeWalker.trim(safeNodeText(node), 300);
                    if (!pwd && label.isEmpty()) {
                        label = TreeWalker.trim(safeNodeDesc(node), 300);
                    }
                    if (!pwd && label.isEmpty()) {
                        label = TreeWalker.aggregateChildText(node, 1, 100, g);
                    }
                    Rect actionBounds = new Rect(bounds);
                    if (!node.isClickable()) {
                        AccessibilityNodeInfo anc = InputController.clickableAncestor(node, false);
                        if (anc != null) {
                            try {
                                Rect ancBounds = new Rect();
                                anc.getBoundsInScreen(ancBounds);
                                if (ancBounds.width() > 0 && ancBounds.height() > 0) {
                                    actionBounds.set(ancBounds);
                                }
                                if (!pwd && anc.isPassword()) {
                                    pwd = true;
                                    label = "[PASSWORD]";
                                }
                                if (!pwd && label.isEmpty()) {
                                    label = TreeWalker.trim(safeNodeText(anc), 300);
                                    if (label.isEmpty()) {
                                        label = TreeWalker.trim(safeNodeDesc(anc), 300);
                                    }
                                }
                            } finally {
                                WindowCollector.safeRecycle(anc);
                            }
                        }
                    }
                    int cx = InputController.clampX(actionBounds.centerX(), snapshot.screenWidth);
                    int cy = InputController.clampY(actionBounds.centerY(), snapshot.screenHeight);
                    JSONObject coordSafety = snapshot.checkActionSafety(cx, cy);
                    if (coordSafety != null) {
                        return new TargetInfo(label, actionBounds, pwd, true, cx, cy,
                                coordSafety.optString("error", "protected_package_blocked"),
                                coordSafety);
                    }
                    return new TargetInfo(label, actionBounds, pwd, true, cx, cy, "", null);
                } finally {
                    TreeWalker.recycleMatches(matches);
                    snapshot.recycle();
                }
            }, guard, 4500L);
        } catch (Throwable t) {
            JSONObject mapped = safetyFailure(t);
            return new TargetInfo("", null, false, false, -1, -1,
                    mapped.optString("error", "safety_check_failed"), mapped);
        }
    }

    static boolean isWebViewLikePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        String lower = pkg.trim().toLowerCase(Locale.ROOT);
        return lower.contains("chrome")
                || lower.contains("browser")
                || lower.contains("webview")
                || lower.contains("firefox")
                || lower.contains("fenix")
                || lower.contains("emmx")
                || lower.contains("edge")
                || lower.contains("opera")
                || lower.contains("brave")
                || lower.contains("quark")
                || lower.contains("ucmobile")
                || lower.contains("duckduckgo")
                || lower.contains("kiwibrowser")
                || lower.contains("vivaldi")
                || "mark.via".equals(lower)
                || lower.startsWith("mark.via.");
    }

    static boolean isValidAnchor(String anchor) {
        if (anchor == null || anchor.isEmpty()) {
            return true;
        }
        switch (anchor.trim().toLowerCase(Locale.ROOT)) {
            case "center":
            case "left":
            case "right":
            case "top":
            case "bottom":
            case "a11y":
                return true;
            default:
                return false;
        }
    }

    /**
     * 按 anchor 在节点外框内解析落点坐标：
     * - center/a11y：外框中心；
     * - left/right：避开边缘的左/右文字热区（适配宽行网页按钮）；
     * - top/bottom：避开边缘的上/下热区。
     */
    static int[] resolveAnchorPoint(Rect bounds, String anchor, int screenW, int screenH) {
        if (bounds == null) {
            return new int[]{-1, -1};
        }
        int w = Math.max(1, bounds.width());
        int h = Math.max(1, bounds.height());
        int x = bounds.centerX();
        int y = bounds.centerY();
        String mode = anchor == null ? "" : anchor.trim().toLowerCase(Locale.ROOT);
        if ("left".equals(mode)) {
            int inset = Math.min(Math.max(16, w / 6), Math.max(1, w / 2));
            x = bounds.left + inset;
        } else if ("right".equals(mode)) {
            int inset = Math.min(Math.max(16, w / 6), Math.max(1, w / 2));
            x = bounds.right - inset;
        } else if ("top".equals(mode)) {
            int inset = Math.min(Math.max(12, h / 5), Math.max(1, h / 2));
            y = bounds.top + inset;
        } else if ("bottom".equals(mode)) {
            int inset = Math.min(Math.max(12, h / 5), Math.max(1, h / 2));
            y = bounds.bottom - inset;
        }
        int maxX = Math.max(bounds.left, bounds.right - 1);
        int maxY = Math.max(bounds.top, bounds.bottom - 1);
        x = Math.max(bounds.left, Math.min(x, maxX));
        y = Math.max(bounds.top, Math.min(y, maxY));
        if (screenW > 0) {
            x = InputController.clampX(x, screenW);
        }
        if (screenH > 0) {
            y = InputController.clampY(y, screenH);
        }
        return new int[]{x, y};
    }

    static boolean isValidScrollDirection(String direction) {
        if (direction == null || direction.isEmpty()) {
            return true;
        }
        switch (direction.trim().toLowerCase(Locale.ROOT)) {
            case "down":
            case "up":
            case "left":
            case "right":
                return true;
            default:
                return false;
        }
    }

    /**
     * 在容器外框内计算安全的滚动手势起止点：
     * - direction 表示内容滚动语义（down=看下方内容，手指上划；up=看上方内容，手指下划）；
     * - 自动按 12% 留白并避开系统侧滑返回/状态栏边缘，适配平板居中弹窗与分栏列表；
     * - 返回 [x1, y1, x2, y2, rectLeft, rectTop, rectRight, rectBottom]。
     */
    static int[] computeScrollSwipe(Rect containerBounds, String rawDirection, float rawDistance,
                                    int screenW, int screenH) {
        int safeW = Math.max(1, screenW);
        int safeH = Math.max(1, screenH);
        Rect rect = new Rect(0, 0, safeW, safeH);
        if (containerBounds != null) {
            Rect clipped = new Rect(containerBounds);
            if (clipped.intersect(0, 0, safeW, safeH)
                    && clipped.width() >= 40 && clipped.height() >= 40) {
                rect = clipped;
            }
        }
        String dir = rawDirection == null || rawDirection.trim().isEmpty()
                ? "down" : rawDirection.trim().toLowerCase(Locale.ROOT);
        float dist = Math.max(0.15f, Math.min(rawDistance > 0f ? rawDistance : 0.65f, 0.90f));

        int padX = Math.min(Math.max(16, Math.round(rect.width() * 0.12f)),
                Math.max(1, rect.width() / 3));
        int padY = Math.min(Math.max(16, Math.round(rect.height() * 0.12f)),
                Math.max(1, rect.height() / 3));
        int left = rect.left + padX;
        int right = rect.right - padX;
        int top = rect.top + padY;
        int bottom = rect.bottom - padY;

        int safeLeft = Math.max(left, 28);
        int safeRight = Math.min(right, safeW - 28);
        if (safeLeft < safeRight) {
            left = safeLeft;
            right = safeRight;
        }
        int safeTop = Math.max(top, 48);
        int safeBottom = Math.min(bottom, safeH - 48);
        if (safeTop < safeBottom) {
            top = safeTop;
            bottom = safeBottom;
        }

        int cx = (left + right) / 2;
        int cy = (top + bottom) / 2;
        int spanX = Math.max(20, right - left);
        int spanY = Math.max(20, bottom - top);
        int halfX = Math.max(20, Math.round(spanX * dist * 0.5f));
        int halfY = Math.max(20, Math.round(spanY * dist * 0.5f));

        int x1;
        int y1;
        int x2;
        int y2;
        if ("up".equals(dir)) {
            x1 = cx;
            y1 = Math.max(top, cy - halfY);
            x2 = cx;
            y2 = Math.min(bottom, cy + halfY);
        } else if ("left".equals(dir)) {
            x1 = Math.max(left, cx - halfX);
            y1 = cy;
            x2 = Math.min(right, cx + halfX);
            y2 = cy;
        } else if ("right".equals(dir)) {
            x1 = Math.min(right, cx + halfX);
            y1 = cy;
            x2 = Math.max(left, cx - halfX);
            y2 = cy;
        } else {
            x1 = cx;
            y1 = Math.min(bottom, cy + halfY);
            x2 = cx;
            y2 = Math.max(top, cy - halfY);
        }
        x1 = InputController.clampX(x1, safeW);
        y1 = InputController.clampY(y1, safeH);
        x2 = InputController.clampX(x2, safeW);
        y2 = InputController.clampY(y2, safeH);
        return new int[]{x1, y1, x2, y2, rect.left, rect.top, rect.right, rect.bottom};
    }

    /**
     * 通过无障碍 ACTION_CLICK / ACTION_LONG_CLICK 直接点击 @eN 对应节点（适配整行宽框网页控件）；
     * 若节点未找到或系统动作返回 false，返回 null 供上层无感回退坐标触摸。
     */
    public JSONObject clickElementByRefA11y(int display, SnapshotCache.SnapshotEntry entry,
                                            boolean longPress) throws Exception {
        if (entry == null) {
            return null;
        }
        final int targetDisplay = Math.max(0, display);
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 3500L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, false, "");
                AccessibilityNodeInfo best = null;
                try {
                    JSONObject safety = snapshot.checkActionSafety(entry.centerX, entry.centerY);
                    if (safety != null) {
                        SnapshotCache.clear(targetDisplay);
                        return safety;
                    }
                    AccessibilityNodeInfo[] bestHolder = new AccessibilityNodeInfo[1];
                    int[] bestScore = new int[]{0};
                    List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
                    // 仅允许匹配与快照条目同包名的实时窗口，防止前台切应用后误触发 a11y 点击
                    String expectedPkg = entry.pkg == null ? "" : entry.pkg.trim();
                    for (int pass = 0; pass < 2; pass++) {
                        for (WindowCollector.WindowEntry win : included) {
                            if (!expectedPkg.isEmpty() && !expectedPkg.equals(win.packageName)) {
                                continue;
                            }
                            boolean sameWin = (win.id == entry.windowId);
                            if ((pass == 0 && !sameWin) || (pass == 1 && sameWin)) {
                                continue;
                            }
                            findNodeForEntry(win.root, entry, longPress, g, 0,
                                    bestHolder, bestScore);
                        }
                        if (bestHolder[0] != null) {
                            break;
                        }
                    }
                    best = bestHolder[0];
                    if (best == null) {
                        return null;
                    }
                    if (best.isPassword()) {
                        return Json.error("password_field_refused");
                    }
                    Rect liveBounds = new Rect();
                    best.getBoundsInScreen(liveBounds);
                    JSONObject coordSafety = snapshot.checkActionSafety(
                            liveBounds.centerX(), liveBounds.centerY());
                    if (coordSafety != null) {
                        SnapshotCache.clear(targetDisplay);
                        return coordSafety;
                    }
                    boolean done = false;
                    String method = "";
                    if (longPress && best.isLongClickable()) {
                        done = best.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
                        method = "a11y_ref_long_click";
                    } else if (!longPress && best.isClickable()) {
                        done = best.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        method = "a11y_ref_click";
                    }
                    if (!done) {
                        AccessibilityNodeInfo anc = InputController.clickableAncestor(best, longPress);
                        if (anc != null) {
                            try {
                                if (anc.isPassword()) {
                                    return Json.error("password_field_refused");
                                }
                                done = anc.performAction(longPress
                                        ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                                        : AccessibilityNodeInfo.ACTION_CLICK);
                                method = "a11y_ref_ancestor_click";
                            } finally {
                                WindowCollector.safeRecycle(anc);
                            }
                        }
                    }
                    if (!done) {
                        return null;
                    }
                    WindowCollector.invalidateRequestScope();
                    JSONObject ok = Json.ok();
                    ok.put("method", method);
                    ok.put("display", targetDisplay);
                    ok.put("ref", entry.ref);
                    ok.put("anchor", "a11y");
                    ok.put("center", new JSONArray().put(liveBounds.centerX()).put(liveBounds.centerY()));
                    return ok;
                } finally {
                    WindowCollector.safeRecycle(best);
                    snapshot.recycle();
                }
            }, guard, 4000L);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void findNodeForEntry(AccessibilityNodeInfo node,
                                         SnapshotCache.SnapshotEntry entry,
                                         boolean longPress, TraversalGuard guard, int depth,
                                         AccessibilityNodeInfo[] bestHolder, int[] bestScore) {
        if (node == null || !guard.checkAndEnter(depth)) {
            return;
        }
        try {
            if (node.isVisibleToUser()) {
                Rect b = new Rect();
                node.getBoundsInScreen(b);
                if (b.width() > 0 && b.height() > 0) {
                    int dx = Math.abs(b.left - entry.bounds.left)
                            + Math.abs(b.right - entry.bounds.right);
                    int dy = Math.abs(b.top - entry.bounds.top)
                            + Math.abs(b.bottom - entry.bounds.bottom);
                    if (dx <= 10 && dy <= 10) {
                        int score = 120 - (dx + dy);
                        String txt = TreeWalker.trim(safeNodeText(node), 120);
                        String desc = TreeWalker.trim(safeNodeDesc(node), 120);
                        if (!entry.label.isEmpty()
                                && (entry.label.equals(txt) || entry.label.equals(desc))) {
                            score += 40;
                        }
                        CharSequence cls = node.getClassName();
                        if (!entry.className.isEmpty() && cls != null
                                && entry.className.equals(cls.toString())) {
                            score += 20;
                        }
                        if ((longPress && node.isLongClickable())
                                || (!longPress && node.isClickable())) {
                            score += 15;
                        }
                        if (score > bestScore[0]) {
                            WindowCollector.safeRecycle(bestHolder[0]);
                            bestHolder[0] = AccessibilityNodeInfo.obtain(node);
                            bestScore[0] = score;
                        }
                    }
                }
            }
            int children = node.getChildCount();
            for (int i = 0; i < children; i++) {
                guard.throwIfCancelled();
                AccessibilityNodeInfo child = null;
                try {
                    child = node.getChild(i);
                    if (child != null) {
                        findNodeForEntry(child, entry, longPress, guard, depth + 1,
                                bestHolder, bestScore);
                    }
                } catch (TraversalGuard.TraversalAbortedException abort) {
                    throw abort;
                } catch (Throwable ignored) {
                } finally {
                    WindowCollector.safeRecycle(child);
                }
            }
        } catch (TraversalGuard.TraversalAbortedException abort) {
            throw abort;
        } catch (Throwable ignored) {
        }
    }

    public String resolveTargetLabelAt(int display, int x, int y, String ref) {
        TargetInfo info = resolveTargetAt(display, x, y, ref);
        return info != null ? info.label : "";
    }

    public TargetInfo resolveTargetAt(int display, int x, int y, String ref) {
        final int targetDisplay = Math.max(0, display);
        if (ref != null && !ref.trim().isEmpty()) {
            SnapshotCache.ResolvedRef resolved =
                    SnapshotCache.resolve(targetDisplay, ref, 0L, null);
            if (resolved.ok && resolved.entry != null) {
                String lbl = resolved.entry.password ? "[PASSWORD]" : resolved.entry.label;
                return new TargetInfo(lbl, resolved.entry.bounds, resolved.entry.password);
            }
        }
        if (x < 0 || y < 0) {
            return null;
        }
        SnapshotCache.DisplaySnapshot cached = SnapshotCache.getSnapshot(targetDisplay);
        if (cached != null) {
            SnapshotCache.SnapshotEntry best = null;
            long bestArea = Long.MAX_VALUE;
            for (SnapshotCache.SnapshotEntry entry : cached.nodes) {
                if (entry != null && entry.bounds.contains(x, y)) {
                    long area = (long) Math.max(1, entry.bounds.width())
                            * Math.max(1, entry.bounds.height());
                    if (area < bestArea || (area == bestArea && entry.actionable)) {
                        bestArea = area;
                        best = entry;
                    }
                }
            }
            if (best != null && !best.label.isEmpty()) {
                return new TargetInfo(best.password ? "[PASSWORD]" : best.label,
                        best.bounds, best.password);
            }
        }
        try {
            TraversalGuard guard = TraversalGuard.withTimeout(
                    TraversalGuard.DEFAULT_MAX_DEPTH,
                    TraversalGuard.DEFAULT_MAX_VISITED, 2500L);
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, false, "");
                try {
                    if (snapshot.hasProtectedPackage() || snapshot.hostActiveOrFocused) {
                        return null;
                    }
                    TargetInfo bestInfo = null;
                    long bestArea = Long.MAX_VALUE;
                    for (WindowCollector.WindowEntry entry : snapshot.includedEntries()) {
                        TargetInfo cand = findDeepestTargetAt(
                                entry.root, x, y, g, 0, bestArea);
                        if (cand != null && cand.bounds != null) {
                            long area = (long) Math.max(1, cand.bounds.width())
                                    * Math.max(1, cand.bounds.height());
                            if (area <= bestArea) {
                                bestArea = area;
                                bestInfo = cand;
                            }
                        }
                    }
                    return bestInfo;
                } finally {
                    snapshot.recycle();
                }
            }, guard, 3000L);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static TargetInfo findDeepestTargetAt(AccessibilityNodeInfo node, int x, int y,
                                                    TraversalGuard guard, int depth,
                                                    long currentBestArea) {
        if (node == null || !guard.checkAndEnter(depth)) {
            return null;
        }
        Rect bounds = new Rect();
        try {
            node.getBoundsInScreen(bounds);
        } catch (Throwable ignored) {
            return null;
        }
        if (!bounds.contains(x, y)) {
            return null;
        }
        boolean pwd = false;
        try {
            pwd = node.isPassword();
        } catch (Throwable ignored) {
        }
        String label = pwd ? "[PASSWORD]" : TreeWalker.trim(safeNodeText(node), 120);
        if (!pwd && label.isEmpty()) {
            label = TreeWalker.trim(safeNodeDesc(node), 120);
        }
        TargetInfo best = null;
        long bestArea = currentBestArea;
        if (!label.isEmpty() || pwd) {
            long area = (long) Math.max(1, bounds.width()) * Math.max(1, bounds.height());
            if (area <= bestArea) {
                bestArea = area;
                best = new TargetInfo(label, bounds, pwd);
            }
        }
        if (!pwd) {
            int children;
            try {
                children = node.getChildCount();
            } catch (Throwable ignored) {
                children = 0;
            }
            for (int i = 0; i < children; i++) {
                guard.throwIfCancelled();
                AccessibilityNodeInfo child = null;
                try {
                    child = node.getChild(i);
                    if (child != null) {
                        TargetInfo childInfo = findDeepestTargetAt(
                                child, x, y, guard, depth + 1, bestArea);
                        if (childInfo != null && childInfo.bounds != null) {
                            long childArea = (long) Math.max(1, childInfo.bounds.width())
                                    * Math.max(1, childInfo.bounds.height());
                            if (childArea <= bestArea) {
                                bestArea = childArea;
                                best = childInfo;
                            }
                        }
                    }
                } catch (TraversalGuard.TraversalAbortedException abort) {
                    throw abort;
                } catch (Throwable ignored) {
                } finally {
                    WindowCollector.safeRecycle(child);
                }
            }
        }
        return best;
    }

    private static CharSequence safeNodeText(AccessibilityNodeInfo node) {
        try {
            return node.getText();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CharSequence safeNodeDesc(AccessibilityNodeInfo node) {
        try {
            return node.getContentDescription();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public CompactSnapshotOutcome collectCompactSnapshot(int display, String packageFilter,
                                                         boolean raw, boolean important) {
        return collectCompactSnapshot(display, packageFilter, raw, important, 400,
                TraversalGuard.DEFAULT_MAX_DEPTH);
    }

    public CompactSnapshotOutcome collectCompactSnapshot(int display, String packageFilter,
                                                         boolean raw, boolean important,
                                                         int limit, int depth) {
        final int targetDisplay = Math.max(0, display);
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final int effLimit = limit <= 0 ? (raw ? 800 : 400)
                : Math.min(limit, raw ? 2000 : 1000);
        final int effDepth = depth <= 0 ? TraversalGuard.DEFAULT_MAX_DEPTH
                : Math.min(depth, TraversalGuard.DEFAULT_MAX_DEPTH);
        final TraversalGuard guard = TraversalGuard.withSoftBudget(
                effDepth,
                raw ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                raw ? TraversalGuard.DEFAULT_RAW_SOFT_BUDGET_MS
                        : TraversalGuard.DEFAULT_SOFT_BUDGET_MS);
        final long hardTimeoutMs = raw ? 6000L : 3500L;
        if (important) {
            pushImportantViews();
        }
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, raw, filter);
                try {
                    if (snapshot.hasProtectedPackage()) {
                        SnapshotCache.clear(targetDisplay);
                        return new CompactSnapshotOutcome(null,
                                WindowCollector.protectedBlockedError(snapshot.protectedPackage));
                    }
                    if (snapshot.hostActiveOrFocused) {
                        SnapshotCache.clear(targetDisplay);
                        return new CompactSnapshotOutcome(null,
                                WindowCollector.hostBlockedError());
                    }
                    List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
                    if (included.isEmpty()) {
                        JSONObject err = Json.error(filter.isEmpty()
                                ? "no_active_window" : "package_window_not_found");
                        return new CompactSnapshotOutcome(null, err);
                    }
                    String topPackage = WindowCollector.preferredPackage(included);
                    String activity = lastEventPackage.equals(topPackage) ? lastEventClass : "";
                    List<TreeWalker.CompactNode> rawNodes = new ArrayList<>();
                    Set<String> seen = new HashSet<>();
                    for (WindowCollector.WindowEntry entry : included) {
                        int remaining = Math.max(0, effLimit - rawNodes.size());
                        if (remaining <= 0 || g.shouldStopSoft()) {
                            break;
                        }
                        TreeWalker.walkCompact(entry.root, entry.id, entry.packageName,
                                entry.bounds, rawNodes, effLimit, effDepth, seen, raw, true, g);
                    }
                    SnapshotCache.SnapshotResult res = SnapshotCache.update(
                            targetDisplay, topPackage, activity,
                            snapshot.screenWidth, snapshot.screenHeight, rawNodes);
                    return new CompactSnapshotOutcome(res, null);
                } finally {
                    snapshot.recycle();
                }
            }, guard, hardTimeoutMs);
        } catch (Throwable t) {
            return new CompactSnapshotOutcome(null, safetyFailure(t));
        } finally {
            if (important) {
                popImportantViews();
            }
        }
    }

    public JSONObject buildObservePayload(int display, String observeMode, boolean norm,
                                          boolean actionOk, String actionError)
            throws JSONException {
        return buildObservePayload(display, observeMode, norm, actionOk, actionError,
                false, 0L, "");
    }

    public JSONObject buildObservePayload(int display, String observeMode, boolean norm,
                                          boolean actionOk, String actionError,
                                          boolean isTapOrSwipe, long preActionRev,
                                          String preActionPkg) throws JSONException {
        return buildObservePayload(display, observeMode, norm, actionOk, actionError,
                isTapOrSwipe, preActionRev, preActionPkg, false);
    }

    public JSONObject buildObservePayload(int display, String observeMode, boolean norm,
                                          boolean actionOk, String actionError,
                                          boolean isTapOrSwipe, long preActionRev,
                                          String preActionPkg, boolean alreadySettled)
            throws JSONException {
        return buildObservePayload(display, observeMode, norm, actionOk, actionError,
                isTapOrSwipe, preActionRev, preActionPkg, alreadySettled, 0L);
    }

    public JSONObject buildObservePayload(int display, String observeMode, boolean norm,
                                          boolean actionOk, String actionError,
                                          boolean isTapOrSwipe, long preActionRev,
                                          String preActionPkg, boolean alreadySettled,
                                          long preFrameSeq)
            throws JSONException {
        String mode = observeMode == null ? "none" : observeMode.trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || "none".equals(mode)) {
            return null;
        }
        int targetDisplay = Math.max(0, display);
        if ("protected_package_blocked".equals(actionError)) {
            SnapshotCache.clear(targetDisplay);
            JSONObject blocked = Json.error("protected_package_blocked");
            blocked.put("mode", "blocked");
            return blocked;
        }

        boolean preWebLike = isWebViewLikePackage(preActionPkg);
        if (actionOk && !alreadySettled) {
            long quietMs = preWebLike ? 240L : 180L;
            long budgetMs = preWebLike ? 1100L : 800L;
            waitForSettle(targetDisplay, quietMs, budgetMs, preFrameSeq > 0L ? preFrameSeq : 0L);
        }
        WindowCollector.invalidateRequestScope();

        CompactSnapshotOutcome outcome = collectCompactSnapshot(targetDisplay, "", false, false);
        if (actionOk && !outcome.ok()) {
            String transientErr = outcome.error != null ? outcome.error.optString("error", "") : "";
            for (int retry = 0; retry < 2 && "no_active_window".equals(transientErr); retry++) {
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                WindowCollector.invalidateRequestScope();
                outcome = collectCompactSnapshot(targetDisplay, "", false, false);
                if (outcome.ok()) {
                    break;
                }
                transientErr = outcome.error != null ? outcome.error.optString("error", "") : "";
            }
        }
        // Chrome / WebView 的无障碍树同步常略晚于首帧绘制；若点击/滑动后树仍无变化，宽容补等 140ms 重采一次。
        if (actionOk && !alreadySettled && isTapOrSwipe && outcome.ok() && outcome.snapshot != null
                && outcome.snapshot.diff.isEmpty()
                && (preWebLike || isWebViewLikePackage(outcome.snapshot.packageName))) {
            try {
                Thread.sleep(140L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            WindowCollector.invalidateRequestScope();
            outcome = collectCompactSnapshot(targetDisplay, "", false, false);
        }
        if (!outcome.ok()) {
            String errCode = outcome.error != null ? outcome.error.optString("error", "") : "";
            if ("protected_package_blocked".equals(errCode)) {
                SnapshotCache.clear(targetDisplay);
                JSONObject blocked = Json.error("protected_package_blocked");
                blocked.put("mode", "blocked");
                return blocked;
            }
            // 无障碍窗口为空且非受保护应用时，在 visual / auto 模式下尝试视觉兜底。
            if (!"visual".equals(mode) && !"auto".equals(mode)) {
                return outcome.error != null ? outcome.error : Json.error("no_active_window");
            }
        }

        SnapshotCache.SnapshotResult snap = outcome.snapshot;
        boolean sparseOrUnlabelled = snap == null
                || snap.actionableCount < 3
                || (snap.actionableCount > 0
                        && snap.unlabelledActionableCount * 2 > snap.actionableCount);
        boolean suspectedNoOp = snap != null
                && isTapOrSwipe
                && actionOk
                && snap.diff.isEmpty()
                && preActionPkg != null
                && !preActionPkg.isEmpty()
                && preActionPkg.equals(snap.packageName);
        boolean failureRecovery = !actionOk && !"kill_switch_active".equals(actionError);

        boolean escalateVisual = "visual".equals(mode)
                || ("auto".equals(mode)
                        && (sparseOrUnlabelled || failureRecovery || suspectedNoOp));

        JSONObject obs = new JSONObject();
        if (snap != null) {
            obs.put("rev", snap.rev);
            obs.put("package", snap.packageName);
            obs.put("activity", snap.activity);
            obs.put("screen", new JSONArray().put(snap.screenWidth).put(snap.screenHeight));
            obs.put("actionable_count", snap.actionableCount);
        } else {
            obs.put("rev", SnapshotCache.currentRev(targetDisplay));
            obs.put("package", "");
            obs.put("activity", "");
            obs.put("screen", WindowCollector.screenSizeJson(this, targetDisplay));
            obs.put("actionable_count", 0);
        }

        if (escalateVisual) {
            obs.put("mode", "visual");
            obs.put("tier", 1);
            obs.put("visual_recommended", true);
            if (snap != null) {
                obs.put("compact_text", snap.formatCompactText(norm));
                if (!snap.packageChanged && preActionRev > 0L && !snap.diff.isEmpty()) {
                    obs.put("diff", snap.diffJson(norm));
                }
            } else {
                obs.put("compact_text", "");
            }
            JSONObject imageObj = captureSomImageForObserve(targetDisplay, snap);
            if (imageObj != null && "protected_package_blocked".equals(imageObj.optString("error"))) {
                SnapshotCache.clear(targetDisplay);
                JSONObject blocked = Json.error("protected_package_blocked");
                blocked.put("mode", "blocked");
                return blocked;
            }
            if (imageObj != null && !imageObj.has("error")) {
                obs.put("image", imageObj);
            }
            return obs;
        }

        obs.put("tier", 0);
        obs.put("visual_recommended", false);
        boolean canDiff = ("diff".equals(mode) || "auto".equals(mode))
                && snap != null
                && !snap.packageChanged
                && (preActionRev > 0L || snap.prevRev > 0L);
        if (canDiff) {
            obs.put("mode", "diff");
            obs.put("diff", snap.diffJson(norm));
            obs.put("compact_text", snap.formatDiffText(norm));
        } else {
            obs.put("mode", "full");
            obs.put("compact_text", snap != null ? snap.formatCompactText(norm) : "");
        }
        return obs;
    }

    private JSONObject captureSomImageForObserve(int display, SnapshotCache.SnapshotResult snap)
            throws JSONException {
        JSONObject safety = checkScreenshotSafety(display);
        if (safety != null) {
            return safety;
        }
        Bitmap raw = null;
        Bitmap scaled = null;
        Bitmap annotated = null;
        try {
            if (display == 0) {
                raw = takeScreenshotBitmap();
            } else {
                VscreenManager.CoreResponse resp = VscreenManager.request(
                        this, display, "GET", "/snapshot?format=png", null, 8000);
                if (resp != null && resp.code == 200 && resp.body.length > 0) {
                    raw = BitmapFactory.decodeByteArray(resp.body, 0, resp.body.length);
                }
            }
            if (raw == null) {
                return null;
            }
            int srcW = raw.getWidth();
            int srcH = raw.getHeight();
            int maxDim = 768;
            int outW = srcW;
            int outH = srcH;
            if (Math.max(srcW, srcH) > maxDim) {
                float ratio = maxDim / (float) Math.max(srcW, srcH);
                outW = Math.max(1, Math.round(srcW * ratio));
                outH = Math.max(1, Math.round(srcH * ratio));
                scaled = Bitmap.createScaledBitmap(raw, outW, outH, true);
            } else {
                scaled = raw;
            }

            List<ScreenAnnotator.SomBox> boxes = new ArrayList<>();
            if (snap != null && snap.screenWidth > 0 && snap.screenHeight > 0) {
                float sx = outW / (float) snap.screenWidth;
                float sy = outH / (float) snap.screenHeight;
                for (SnapshotCache.SnapshotEntry entry : snap.nodes) {
                    if (entry != null && entry.actionable && entry.bounds.width() > 0
                            && entry.bounds.height() > 0) {
                        Rect scaledRect = new Rect(
                                Math.round(entry.bounds.left * sx),
                                Math.round(entry.bounds.top * sy),
                                Math.round(entry.bounds.right * sx),
                                Math.round(entry.bounds.bottom * sy));
                        boxes.add(new ScreenAnnotator.SomBox(
                                entry.numId, scaledRect, entry.label, entry.role));
                    }
                }
            }
            annotated = ScreenAnnotator.drawSom(scaled, boxes);
            if (annotated == null) {
                annotated = scaled;
            }
            String dhash = ScreenAnnotator.computeDHash(annotated);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            if (!annotated.compress(Bitmap.CompressFormat.JPEG, 65, baos)) {
                return null;
            }
            byte[] bytes = baos.toByteArray();
            JSONObject img = new JSONObject();
            img.put("mime", "image/jpeg");
            img.put("width", annotated.getWidth());
            img.put("height", annotated.getHeight());
            img.put("som", true);
            if (!dhash.isEmpty()) {
                img.put("dhash", dhash);
            }
            img.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
            return img;
        } catch (Throwable t) {
            if ("protected_package_blocked".equals(t.getMessage())) {
                return Json.error("protected_package_blocked");
            }
            return null;
        } finally {
            if (annotated != null && annotated != scaled && annotated != raw
                    && !annotated.isRecycled()) {
                annotated.recycle();
            }
            if (scaled != null && scaled != raw && !scaled.isRecycled()) {
                scaled.recycle();
            }
            if (raw != null && !raw.isRecycled()) {
                raw.recycle();
            }
        }
    }

    // ------------------------------------------------------------------
    // 读屏
    // ------------------------------------------------------------------

    public JSONObject dumpTree(int requestedLimit, int requestedDepth) throws Exception {
        return dumpTree(requestedLimit, requestedDepth, "", false);
    }

    public JSONObject dumpTree(int requestedLimit, int requestedDepth, String packageFilter,
                               boolean raw) throws Exception {
        return dumpTree(requestedLimit, requestedDepth, packageFilter, raw, 0);
    }

    public JSONObject dumpTree(int requestedLimit, int requestedDepth, String packageFilter,
                               boolean raw, int display) throws Exception {
        return dumpTree(requestedLimit, requestedDepth, packageFilter, raw, display, false);
    }

    public JSONObject dumpTree(int requestedLimit, int requestedDepth, String packageFilter,
                               boolean raw, int display, boolean textOnly) throws Exception {
        return dumpTree(requestedLimit, requestedDepth, packageFilter, raw, display,
                textOnly, false, false, false, false, false, 0L);
    }

    public JSONObject dumpTree(int requestedLimit, int requestedDepth, String packageFilter,
                               boolean raw, int display, boolean textOnly, boolean norm,
                               boolean actionableOnly, boolean brief, boolean compact,
                               boolean important, long diffFromRev) throws Exception {
        final int limit = requestedLimit <= 0 ? (raw ? 800 : 400)
                : Math.min(requestedLimit, raw ? 2000 : 1000);
        final int depth = requestedDepth <= 0 ? TraversalGuard.DEFAULT_MAX_DEPTH
                : Math.min(requestedDepth, TraversalGuard.DEFAULT_MAX_DEPTH);
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final boolean rawMode = raw;
        final int targetDisplay = Math.max(0, display);
        final boolean textOnlyMode = textOnly;
        final TraversalGuard guard = TraversalGuard.withSoftBudget(
                depth,
                rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                rawMode ? TraversalGuard.DEFAULT_RAW_SOFT_BUDGET_MS
                        : TraversalGuard.DEFAULT_SOFT_BUDGET_MS);
        final long hardTimeoutMs = rawMode ? 6000L : 3500L;
        if (important) {
            pushImportantViews();
        }
        try {
            return runA11y(
                    g -> dumpTreeInWorker(limit, depth, filter, rawMode, targetDisplay,
                            textOnlyMode, norm, actionableOnly, brief, compact, diffFromRev, g),
                    guard, hardTimeoutMs);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        } finally {
            if (important) {
                popImportantViews();
            }
        }
    }

    private JSONObject dumpTreeInWorker(int limit, int depth, String packageFilter, boolean raw,
                                        int display, boolean textOnly, boolean norm,
                                        boolean actionableOnly, boolean brief, boolean compact,
                                        long diffFromRev, TraversalGuard guard)
            throws JSONException {
        WindowCollector.Snapshot snapshot =
                WindowCollector.collect(this, display, raw, packageFilter);
        try {
            if (snapshot.hasProtectedPackage()) {
                SnapshotCache.clear(display);
                return WindowCollector.protectedBlockedError(snapshot.protectedPackage);
            }
            if (snapshot.hostActiveOrFocused) {
                SnapshotCache.clear(display);
                return WindowCollector.hostBlockedError();
            }
            List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
            JSONArray windows = WindowCollector.windowsJson(snapshot.entries);
            if (included.isEmpty()) {
                JSONObject error = Json.error(packageFilter.isEmpty()
                        ? "no_active_window" : "package_window_not_found");
                error.put("hint", packageFilter.isEmpty()
                        ? "请解锁屏幕并保持一个可读的普通应用窗口在前台；可用 raw=1 查看全部窗口"
                        : "没有找到该包名的可读窗口；检查 windows 列表里的 package/included/reason");
                error.put("packageFilter", packageFilter);
                error.put("windowCount", 0);
                error.put("windows", windows);
                return error;
            }

            String topPackage = WindowCollector.preferredPackage(included);
            String activity = lastEventPackage.equals(topPackage) ? lastEventClass : "";
            boolean multi = included.size() > 1;
            List<TreeWalker.CompactNode> rawNodes = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (WindowCollector.WindowEntry entry : included) {
                if (rawNodes.size() >= limit || guard.shouldStopSoft()) {
                    break;
                }
                TreeWalker.walkCompact(entry.root, entry.id, entry.packageName, entry.bounds,
                        rawNodes, limit, depth, seen, raw, !textOnly, guard);
                if (rawNodes.size() >= limit || guard.shouldStopSoft()) {
                    break;
                }
            }

            SnapshotCache.SnapshotResult snapResult = SnapshotCache.update(
                    display, topPackage, activity,
                    snapshot.screenWidth, snapshot.screenHeight, rawNodes);

            boolean diffHit = diffFromRev > 0L
                    && SnapshotCache.hasSnapshotRev(display, diffFromRev, topPackage);
            JSONArray diffArr = diffHit
                    ? SnapshotCache.computeDiffJson(display, diffFromRev, topPackage, norm)
                    : null;
            String diffTxt = diffHit
                    ? SnapshotCache.computeDiffText(display, diffFromRev, topPackage, norm)
                    : null;
            diffHit = diffHit && diffArr != null && diffTxt != null;

            JSONArray nodes = textOnly ? null : new JSONArray();
            StringBuilder text = new StringBuilder();
            StringBuilder compactTextBuf = new StringBuilder();
            int producedCount = 0;

            if (compact) {
                for (SnapshotCache.SnapshotEntry entry : snapResult.nodes) {
                    if (actionableOnly && !entry.actionable) {
                        continue;
                    }
                    producedCount++;
                    compactTextBuf.append(entry.toCompactLine(
                            norm, snapshot.screenWidth, snapshot.screenHeight)).append('\n');
                    if (!textOnly && nodes != null) {
                        nodes.put(entry.toJson(norm, snapshot.screenWidth, snapshot.screenHeight));
                    }
                }
            } else {
                for (TreeWalker.CompactNode cn : rawNodes) {
                    if (actionableOnly && !cn.actionable) {
                        continue;
                    }
                    producedCount++;
                    SnapshotCache.SnapshotEntry mapped = snapResult.findBySourceId(cn.id);
                    String ref = mapped != null ? mapped.ref : null;
                    String sig = mapped != null ? mapped.sig : null;
                    if (!textOnly && nodes != null) {
                        nodes.put(TreeWalker.compactNodeToJson(
                                cn, cn.id, raw, multi, norm,
                                snapshot.screenWidth, snapshot.screenHeight, ref, sig));
                    }
                    if (!cn.text.isEmpty() || !cn.agg.isEmpty() || cn.actionable) {
                        TreeWalker.appendFormattedLine(text, cn, cn.id, multi, norm, brief,
                                snapshot.screenWidth, snapshot.screenHeight);
                    }
                }
                for (SnapshotCache.SnapshotEntry entry : snapResult.nodes) {
                    if (actionableOnly && !entry.actionable) {
                        continue;
                    }
                    compactTextBuf.append(entry.toCompactLine(
                            norm, snapshot.screenWidth, snapshot.screenHeight)).append('\n');
                }
            }

            JSONObject result = Json.ok();
            result.put("package", topPackage);
            result.put("packages", WindowCollector.packagesJson(included));
            result.put("activity", activity);
            result.put("display", display);
            result.put("screen", WindowCollector.screenSizeJson(this, display));
            result.put("windowCount", included.size());
            result.put("multiWindow", multi);
            result.put("windows", windows);
            result.put("raw", raw);
            result.put("rev", snapResult.rev);
            result.put("prev_rev", snapResult.prevRev);
            result.put("norm", norm);
            result.put("actionable_only", actionableOnly);
            result.put("brief", brief);
            result.put("compact", compact);
            result.put("actionable_count", snapResult.actionableCount);
            result.put("count", producedCount);
            boolean hitOutputLimit = rawNodes.size() >= limit;
            boolean isTruncated = hitOutputLimit || guard.isTruncated();
            result.put("truncated", isTruncated);
            if (isTruncated) {
                String reason = guard.truncateReason();
                if (reason.isEmpty()) {
                    reason = hitOutputLimit ? "output_limit" : "budget_limit";
                }
                result.put("truncate_reason", reason);
            }
            result.put("visited_nodes", guard.visitedCount());
            result.put("time_budget_ms", guard.budgetMs());
            result.put("text_only", textOnly);
            if (diffHit) {
                result.put("mode", "diff");
                result.put("diff", diffArr);
                result.put("compact_text", diffTxt);
            } else {
                result.put("mode", "full");
                result.put("compact_text", compactTextBuf.toString());
            }
            if (!textOnly) {
                result.put("nodes", nodes);
            }
            result.put("text", compact ? compactTextBuf.toString() : text.toString());
            return result;
        } finally {
            snapshot.recycle();
        }
    }

    // ------------------------------------------------------------------
    // 查找
    // ------------------------------------------------------------------

    public JSONObject find(String query, boolean exact, int requestedLimit) throws Exception {
        return find(query, exact, requestedLimit, "", false);
    }

    public JSONObject find(String query, boolean exact, int requestedLimit, String packageFilter,
                           boolean raw) throws Exception {
        return find(query, exact, requestedLimit, packageFilter, raw, 0);
    }

    public JSONObject find(String query, boolean exact, int requestedLimit, String packageFilter,
                           boolean raw, int display) throws Exception {
        final String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Json.error("missing_text");
        }
        final boolean exactMatch = exact;
        final int limit = requestedLimit <= 0 ? 20 : Math.min(requestedLimit, 100);
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final boolean rawMode = raw;
        final int targetDisplay = Math.max(0, display);
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                9500L);
        try {
            return runA11y(
                    g -> findInWorker(q, exactMatch, limit, filter, rawMode, targetDisplay, g),
                    guard, 10000L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    private JSONObject findInWorker(String query, boolean exact, int limit, String packageFilter,
                                    boolean raw, int display, TraversalGuard guard)
            throws JSONException {
        WindowCollector.Snapshot snapshot =
                WindowCollector.collect(this, display, raw, packageFilter);
        List<TreeWalker.NodeMatch> matches = new ArrayList<>();
        try {
            if (snapshot.hasProtectedPackage()) {
                SnapshotCache.clear(display);
                return WindowCollector.protectedBlockedError(snapshot.protectedPackage);
            }
            if (snapshot.hostActiveOrFocused) {
                SnapshotCache.clear(display);
                return WindowCollector.hostBlockedError();
            }
            List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
            JSONArray windows = WindowCollector.windowsJson(snapshot.entries);
            if (included.isEmpty()) {
                JSONObject error = Json.error(packageFilter.isEmpty()
                        ? "no_active_window" : "package_window_not_found");
                error.put("windows", windows);
                return error;
            }
            for (WindowCollector.WindowEntry entry : included) {
                TreeWalker.collectFromRoot(entry, query, exact, raw, matches, limit, guard);
                if (matches.size() >= limit) {
                    break;
                }
            }

            JSONArray items = new JSONArray();
            for (int i = 0; i < matches.size() && items.length() < limit; i++) {
                items.put(TreeWalker.matchToJson(matches.get(i), i + 1));
            }

            JSONObject result = Json.ok();
            result.put("package", WindowCollector.preferredPackage(included));
            result.put("display", display);
            result.put("windows", windows);
            result.put("count", items.length());
            result.put("matches", items);
            return result;
        } finally {
            TreeWalker.recycleMatches(matches);
            snapshot.recycle();
        }
    }

    // ------------------------------------------------------------------
    // 服务端长轮询等待 (/screen/wait)
    // ------------------------------------------------------------------

    public JSONObject waitForCondition(String text, String desc, boolean gone, String pkg,
                                       boolean stable, long stableMs, String anyPattern,
                                       boolean exact, int display, long timeoutMs)
            throws JSONException {
        String targetText = text == null ? "" : text.trim();
        String targetDesc = desc == null ? "" : desc.trim();
        String targetQuery = !targetText.isEmpty() ? targetText : targetDesc;
        String targetPkg = pkg == null ? "" : pkg.trim();
        String anyStr = anyPattern == null ? "" : anyPattern.trim();
        if (targetQuery.isEmpty() && targetPkg.isEmpty() && anyStr.isEmpty() && !stable) {
            return Json.error("missing_wait_condition");
        }
        int targetDisplay = Math.max(0, display);
        long timeout = Math.max(100L, Math.min(timeoutMs <= 0L ? 10000L : timeoutMs, 25000L));
        long stableWindow = Math.max(100L, Math.min(stableMs <= 0L ? 400L : stableMs, 5000L));

        String[] anyTokens = anyStr.isEmpty() ? new String[0] : anyStr.split("\\|");
        long started = SystemClock.elapsedRealtime();
        long deadline = started + timeout;

        String prevSig = "";
        long stableSinceMs = started;

        armEvents();
        try {
            while (true) {
                if (SafetyPolicy.isKillSwitchActive()) {
                    return Json.error("kill_switch_active");
                }
                if (!active) {
                    return Json.error("accessibility_service_not_connected");
                }
                WindowCollector.invalidateRequestScope();

                long pollStart = SystemClock.elapsedRealtime();
                JSONObject eval;
                try {
                    TraversalGuard guard = TraversalGuard.withTimeout(
                            TraversalGuard.DEFAULT_MAX_DEPTH,
                            TraversalGuard.DEFAULT_MAX_VISITED, 3500L);
                    eval = runA11y(g -> evaluateWaitOnce(
                            targetDisplay, targetQuery, targetPkg, anyTokens,
                            gone, exact, stable, g), guard, 4000L);
                } catch (Throwable t) {
                    eval = safetyFailure(t);
                }

                String err = eval.optString("error", "");
                if ("protected_package_blocked".equals(err)) {
                    SnapshotCache.clear(targetDisplay);
                    return eval;
                }
                if ("a11y_busy".equals(err) || "a11y_timeout".equals(err)) {
                    return eval;
                }

                boolean matched = false;
                String matchedCond = "";
                String matchedVal = "";
                if (eval.optBoolean("ok", false)) {
                    boolean pkgOk = targetPkg.isEmpty() || eval.optBoolean("pkg_matched", false);
                    boolean queryOk = targetQuery.isEmpty()
                            || eval.optBoolean("query_matched", false);
                    boolean anyOk = anyTokens.length == 0
                            || eval.optBoolean("any_matched", false);
                    boolean stableOk = true;
                    if (stable) {
                        String curSig = eval.optString("tree_sig", "");
                        if (curSig.isEmpty() || !curSig.equals(prevSig)) {
                            prevSig = curSig;
                            stableSinceMs = pollStart;
                            stableOk = false;
                        } else {
                            long quietDelta = targetDisplay == 0
                                    ? Math.min(pollStart - stableSinceMs,
                                            pollStart - Math.max(started, lastAnyEventAtMs))
                                    : (pollStart - stableSinceMs);
                            stableOk = quietDelta >= stableWindow;
                        }
                    }

                    if (pkgOk && queryOk && anyOk && stableOk) {
                        matched = true;
                        if (!targetQuery.isEmpty()) {
                            matchedCond = gone ? "gone" : (!targetText.isEmpty() ? "text" : "desc");
                            matchedVal = targetQuery;
                        } else if (anyTokens.length > 0) {
                            matchedCond = "any";
                            matchedVal = eval.optString("any_value", "");
                        } else if (!targetPkg.isEmpty()) {
                            matchedCond = "package";
                            matchedVal = targetPkg;
                        } else {
                            matchedCond = "stable";
                            matchedVal = String.valueOf(stableWindow);
                        }
                    }
                }

                long now = SystemClock.elapsedRealtime();
                if (matched) {
                    JSONObject res = Json.ok();
                    res.put("matched_condition", matchedCond);
                    res.put("matched_value", matchedVal);
                    res.put("waited_ms", now - started);
                    res.put("package", eval.optString("package", ""));
                    res.put("rev", SnapshotCache.currentRev(targetDisplay));
                    if (eval.has("match")) {
                        res.put("match", eval.opt("match"));
                    }
                    return res;
                }

                long rem = deadline - now;
                if (rem <= 0L) {
                    JSONObject timeoutErr = Json.error("wait_timeout");
                    timeoutErr.put("waited_ms", now - started);
                    timeoutErr.put("display", targetDisplay);
                    if (!targetQuery.isEmpty()) {
                        timeoutErr.put("query", targetQuery);
                        timeoutErr.put("gone", gone);
                    }
                    if (!targetPkg.isEmpty()) {
                        timeoutErr.put("package_expected", targetPkg);
                    }
                    if (!anyStr.isEmpty()) {
                        timeoutErr.put("any", anyStr);
                    }
                    timeoutErr.put("package", eval.optString("package", ""));
                    return timeoutErr;
                }

                long sleepStep = Math.min(rem, targetDisplay == 0 ? 180L : 100L);
                synchronized (eventWaitLock) {
                    try {
                        eventWaitLock.wait(sleepStep);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return Json.error("wait_interrupted");
                    }
                }
            }
        } finally {
            disarmEvents();
        }
    }

    private JSONObject evaluateWaitOnce(int display, String query, String pkgExpected,
                                        String[] anyTokens, boolean gone, boolean exact,
                                        boolean needSig, TraversalGuard guard)
            throws JSONException {
        WindowCollector.Snapshot snapshot = WindowCollector.collect(this, display, false, "");
        List<TreeWalker.NodeMatch> matches = new ArrayList<>();
        try {
            if (snapshot.hasProtectedPackage()) {
                return WindowCollector.protectedBlockedError(snapshot.protectedPackage);
            }
            if (snapshot.hostActiveOrFocused) {
                return WindowCollector.hostBlockedError();
            }
            List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
            if (included.isEmpty()) {
                JSONObject empty = Json.ok();
                empty.put("package", "");
                empty.put("pkg_matched", gone && !pkgExpected.isEmpty());
                empty.put("query_matched", gone);
                empty.put("any_matched", gone);
                empty.put("tree_sig", "");
                return empty;
            }
            String topPkg = WindowCollector.preferredPackage(included);
            JSONObject out = Json.ok();
            out.put("package", topPkg);

            if (!pkgExpected.isEmpty()) {
                boolean eq = pkgExpected.equals(topPkg);
                out.put("pkg_matched", gone ? !eq : eq);
            }

            if (!query.isEmpty()) {
                for (WindowCollector.WindowEntry entry : included) {
                    TreeWalker.collectFromRoot(entry, query, exact, false, matches, 5, guard);
                    if (!matches.isEmpty()) {
                        break;
                    }
                }
                boolean found = !matches.isEmpty();
                out.put("query_matched", gone ? !found : found);
                if (found) {
                    out.put("match", TreeWalker.matchToJson(matches.get(0), 1));
                }
                TreeWalker.recycleMatches(matches);
                matches.clear();
            }

            if (anyTokens.length > 0) {
                boolean anyFound = false;
                String anyVal = "";
                for (String rawTok : anyTokens) {
                    String tok = rawTok == null ? "" : rawTok.trim();
                    if (tok.isEmpty()) {
                        continue;
                    }
                    for (WindowCollector.WindowEntry entry : included) {
                        TreeWalker.collectFromRoot(entry, tok, exact, false, matches, 3, guard);
                        if (!matches.isEmpty()) {
                            break;
                        }
                    }
                    if (!matches.isEmpty()) {
                        anyFound = true;
                        anyVal = tok;
                        if (!out.has("match")) {
                            out.put("match", TreeWalker.matchToJson(matches.get(0), 1));
                        }
                        TreeWalker.recycleMatches(matches);
                        matches.clear();
                        break;
                    }
                }
                out.put("any_matched", gone ? !anyFound : anyFound);
                out.put("any_value", anyVal);
            }

            if (needSig) {
                List<TreeWalker.CompactNode> compact = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                for (WindowCollector.WindowEntry entry : included) {
                    TreeWalker.walkCompact(entry.root, entry.id, entry.packageName, entry.bounds,
                            compact, 200, 32, seen, false, false, guard);
                    if (compact.size() >= 200) {
                        break;
                    }
                }
                StringBuilder sigBuf = new StringBuilder();
                sigBuf.append(topPkg).append('|').append(compact.size());
                for (TreeWalker.CompactNode cn : compact) {
                    sigBuf.append('|').append(cn.text).append('@')
                            .append(cn.bounds.left).append(',').append(cn.bounds.top);
                }
                out.put("tree_sig", Integer.toHexString(sigBuf.toString().hashCode()));
            }
            return out;
        } finally {
            TreeWalker.recycleMatches(matches);
            snapshot.recycle();
        }
    }

    // ------------------------------------------------------------------
    // 动作（点击 / 长按 / 滑动 / 曲线 / 双指缩放 / 拖拽）
    // ------------------------------------------------------------------

    /** 按坐标点击或长按。 */
    public JSONObject tap(int x, int y, boolean longPress) throws Exception {
        final int tx = x;
        final int ty = y;
        final boolean isLong = longPress;
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 4500L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot = WindowCollector.collect(this, 0, false, "");
                JSONObject blocked;
                int screenW;
                int screenH;
                try {
                    blocked = snapshot.checkActionSafety(tx, ty);
                    screenW = snapshot.screenWidth;
                    screenH = snapshot.screenHeight;
                } finally {
                    snapshot.recycle();
                }
                if (blocked != null) {
                    return blocked;
                }
                JSONObject res = inputController.tap(
                        this, mainHandler, tx, ty, isLong, screenW, screenH);
                WindowCollector.invalidateRequestScope();
                return res;
            }, guard, 5500L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    /** 滑动。 */
    public JSONObject swipe(int x1, int y1, int x2, int y2, int durationMs) throws Exception {
        return swipe(x1, y1, x2, y2, durationMs, 0f, false, 0f, 0f);
    }

    public JSONObject swipe(int x1, int y1, int x2, int y2, int durationMs,
                            float curve, boolean hasCtrlPt, float ctrlX, float ctrlY)
            throws Exception {
        if (x1 == x2 && y1 == y2) {
            return Json.error("zero_length_swipe");
        }
        final int fx1 = x1;
        final int fy1 = y1;
        final int fx2 = x2;
        final int fy2 = y2;
        final int duration = Math.max(50, Math.min(durationMs <= 0 ? 300 : durationMs, 3000));
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, duration + 4000L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot = WindowCollector.collect(this, 0, false, "");
                JSONObject blocked;
                int screenW;
                int screenH;
                try {
                    blocked = snapshot.checkActionSafety(fx1, fy1);
                    if (blocked == null) {
                        blocked = snapshot.checkActionSafety(fx2, fy2);
                    }
                    screenW = snapshot.screenWidth;
                    screenH = snapshot.screenHeight;
                } finally {
                    snapshot.recycle();
                }
                if (blocked != null) {
                    return blocked;
                }
                JSONObject res = inputController.swipe(
                        this, mainHandler, fx1, fy1, fx2, fy2, duration,
                        curve, hasCtrlPt, ctrlX, ctrlY, screenW, screenH);
                WindowCollector.invalidateRequestScope();
                return res;
            }, guard, duration + 4500L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    public JSONObject pinch(int cx, int cy, int startDist, int endDist,
                            float angleDeg, long durationMs) throws Exception {
        final long duration = Math.max(80L, Math.min(durationMs <= 0L ? 300L : durationMs, 3000L));
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, duration + 4000L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot = WindowCollector.collect(this, 0, false, "");
                JSONObject blocked;
                int screenW;
                int screenH;
                try {
                    blocked = snapshot.checkActionSafety(cx, cy);
                    screenW = snapshot.screenWidth;
                    screenH = snapshot.screenHeight;
                } finally {
                    snapshot.recycle();
                }
                if (blocked != null) {
                    return blocked;
                }
                JSONObject res = inputController.pinch(
                        this, mainHandler, cx, cy, startDist, endDist, angleDeg,
                        duration, screenW, screenH);
                WindowCollector.invalidateRequestScope();
                return res;
            }, guard, duration + 4500L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    public JSONObject drag(int x1, int y1, int x2, int y2,
                           long holdStartMs, long dwellEndMs, long durationMs) throws Exception {
        final long hold = Math.max(50L, Math.min(holdStartMs <= 0L ? 300L : holdStartMs, 2000L));
        final long dwell = Math.max(0L, Math.min(dwellEndMs < 0L ? 150L : dwellEndMs, 2000L));
        final long dur = Math.max(80L, Math.min(durationMs <= 0L ? 500L : durationMs, 3000L));
        final long total = hold + dur + dwell;
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, total + 4000L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot = WindowCollector.collect(this, 0, false, "");
                JSONObject blocked;
                int screenW;
                int screenH;
                try {
                    blocked = snapshot.checkActionSafety(x1, y1);
                    if (blocked == null) {
                        blocked = snapshot.checkActionSafety(x2, y2);
                    }
                    screenW = snapshot.screenWidth;
                    screenH = snapshot.screenHeight;
                } finally {
                    snapshot.recycle();
                }
                if (blocked != null) {
                    return blocked;
                }
                JSONObject res = inputController.drag(
                        this, mainHandler, x1, y1, x2, y2, hold, dwell, dur, screenW, screenH);
                WindowCollector.invalidateRequestScope();
                return res;
            }, guard, total + 5000L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    public JSONObject tapByText(String query, boolean exact, int index, boolean longPress)
            throws Exception {
        return tapByText(query, exact, index, longPress, "", false);
    }

    /** 跨窗口按文字/描述查找并点击/长按。 */
    public JSONObject tapByText(String query, boolean exact, int index, boolean longPress,
                                String packageFilter, boolean raw) throws Exception {
        return tapByText(query, exact, index, longPress, packageFilter, raw, 0);
    }

    public JSONObject tapByText(String query, boolean exact, int index, boolean longPress,
                                String packageFilter, boolean raw, int display) throws Exception {
        final String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Json.error("missing_text");
        }
        final boolean exactMatch = exact;
        final int wanted = Math.max(0, index);
        final boolean isLong = longPress;
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final boolean rawMode = raw;
        final int targetDisplay = Math.max(0, display);
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                9500L);
        try {
            return runA11y(
                    g -> tapByTextInWorker(q, exactMatch, wanted, isLong, filter, rawMode,
                            targetDisplay, g),
                    guard, 10000L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    private JSONObject tapByTextInWorker(String query, boolean exact, int index, boolean longPress,
                                         String packageFilter, boolean raw, int display,
                                         TraversalGuard guard) throws JSONException {
        WindowCollector.Snapshot snapshot =
                WindowCollector.collect(this, display, raw, packageFilter);
        List<TreeWalker.NodeMatch> matches = new ArrayList<>();
        try {
            JSONObject safety = snapshot.checkActionSafety(-1, -1);
            if (safety != null) {
                SnapshotCache.clear(display);
                return safety;
            }
            List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
            JSONArray windows = WindowCollector.windowsJson(snapshot.entries);
            if (included.isEmpty()) {
                JSONObject error = Json.error(packageFilter.isEmpty()
                        ? "no_active_window" : "package_window_not_found");
                error.put("windows", windows);
                return error;
            }
            for (WindowCollector.WindowEntry entry : included) {
                TreeWalker.collectFromRoot(entry, query, exact, raw, matches, 100, guard);
                if (matches.size() >= 100) {
                    break;
                }
            }
            if (matches.isEmpty()) {
                JSONObject error = Json.error("text_not_found");
                error.put("query", query);
                error.put("windows", windows);
                return error;
            }
            if (index >= matches.size()) {
                JSONObject error = Json.error("index_out_of_range");
                error.put("matched", matches.size());
                return error;
            }

            TreeWalker.NodeMatch match = matches.get(index);
            AccessibilityNodeInfo node = match.node;
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            boolean password = node.isPassword();
            String label = password ? "[PASSWORD]" : TreeWalker.trim(node.getText(), 300);
            if (!password && label.isEmpty()) {
                label = TreeWalker.trim(node.getContentDescription(), 300);
            }
            if (!password && label.isEmpty()) {
                label = TreeWalker.aggregateChildText(node, 1, 100, guard);
            }

            boolean done = false;
            String method = "";
            String gestureError = null;
            Rect actionBounds = new Rect(bounds);

            if (longPress && node.isLongClickable()) {
                done = node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
                method = "action_long_click";
            } else if (!longPress && node.isClickable()) {
                done = node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                method = "action_click";
            }
            if (!done) {
                AccessibilityNodeInfo ancestor = InputController.clickableAncestor(node, longPress);
                if (ancestor != null) {
                    try {
                        Rect ancestorBounds = new Rect();
                        ancestor.getBoundsInScreen(ancestorBounds);
                        actionBounds.set(ancestorBounds);
                        done = ancestor.performAction(longPress
                                ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                                : AccessibilityNodeInfo.ACTION_CLICK);
                        method = "ancestor_action";
                        if (!done && display == 0) {
                            Rect clipped = InputController.clipToScreenAndWindow(
                                    ancestorBounds, match.windowBounds,
                                    snapshot.screenWidth, snapshot.screenHeight);
                            if (clipped != null) {
                                int cx = InputController.clampX(
                                        clipped.centerX(), snapshot.screenWidth);
                                int cy = InputController.clampY(
                                        clipped.centerY(), snapshot.screenHeight);
                                JSONObject coordSafety = snapshot.checkActionSafety(cx, cy);
                                if (coordSafety != null) {
                                    return coordSafety;
                                }
                                JSONObject tapRes = inputController.tap(
                                        this, mainHandler, cx, cy, longPress,
                                        snapshot.screenWidth, snapshot.screenHeight);
                                done = tapRes.optBoolean("ok", false);
                                if (!done) {
                                    gestureError = tapRes.optString("error", "action_rejected");
                                }
                                method = "ancestor_gesture";
                            }
                        }
                    } finally {
                        WindowCollector.safeRecycle(ancestor);
                    }
                }
            }
            if (!done && display > 0) {
                Rect clipped = InputController.clipToScreenAndWindow(
                        actionBounds, match.windowBounds,
                        snapshot.screenWidth, snapshot.screenHeight);
                if (clipped == null) {
                    return Json.error("out_of_screen_bounds");
                }
                int cx = InputController.clampX(clipped.centerX(), snapshot.screenWidth);
                int cy = InputController.clampY(clipped.centerY(), snapshot.screenHeight);
                JSONObject coordSafety = snapshot.checkActionSafety(cx, cy);
                if (coordSafety != null) {
                    return coordSafety;
                }
                JSONObject error = Json.error("gesture_requires_core");
                error.put("matched", matches.size());
                error.put("index", index);
                error.put("text", label);
                error.put("method", method);
                error.put("window", match.windowId);
                error.put("package", match.packageName);
                error.put("display", display);
                error.put("bounds", new JSONArray().put(actionBounds.left)
                        .put(actionBounds.top).put(actionBounds.right)
                        .put(actionBounds.bottom));
                error.put("center", new JSONArray().put(cx).put(cy));
                error.put("hint", "副屏坐标手势由虚拟屏核心执行");
                return error;
            }
            if (!done && gestureError == null) {
                if (bounds.width() <= 0 || bounds.height() <= 0) {
                    return Json.error("node_has_no_touch_area");
                }
                Rect clipped = InputController.clipToScreenAndWindow(
                        bounds, match.windowBounds,
                        snapshot.screenWidth, snapshot.screenHeight);
                if (clipped == null) {
                    return Json.error("out_of_screen_bounds");
                }
                int cx = InputController.clampX(clipped.centerX(), snapshot.screenWidth);
                int cy = InputController.clampY(clipped.centerY(), snapshot.screenHeight);
                JSONObject coordSafety = snapshot.checkActionSafety(cx, cy);
                if (coordSafety != null) {
                    return coordSafety;
                }
                JSONObject tapRes = inputController.tap(
                        this, mainHandler, cx, cy, longPress,
                        snapshot.screenWidth, snapshot.screenHeight);
                done = tapRes.optBoolean("ok", false);
                if (!done) {
                    gestureError = tapRes.optString("error", "action_rejected");
                }
                method = longPress ? "gesture_long_press" : "gesture_tap";
            }

            if (done) {
                WindowCollector.invalidateRequestScope();
            }
            JSONObject result = done
                    ? Json.ok()
                    : Json.error(gestureError != null ? gestureError : "action_rejected");
            result.put("matched", matches.size());
            result.put("index", index);
            result.put("text", label);
            if (password) {
                result.put("password", true);
            }
            result.put("method", method);
            result.put("window", match.windowId);
            result.put("package", match.packageName);
            result.put("display", display);
            result.put("bounds", new JSONArray().put(bounds.left).put(bounds.top)
                    .put(bounds.right).put(bounds.bottom));
            result.put("center", new JSONArray().put(bounds.centerX()).put(bounds.centerY()));
            return result;
        } finally {
            TreeWalker.recycleMatches(matches);
            snapshot.recycle();
        }
    }

    // ------------------------------------------------------------------
    // 三级输入管线（ACTION_SET_TEXT -> DroidHandImeService -> 敏感剪贴板+ACTION_PASTE）
    // ------------------------------------------------------------------

    public JSONObject inputText(String value, int x, int y, boolean tapFirst) throws Exception {
        return inputText(value, x, y, tapFirst, "", false);
    }

    /** 快速检测指定包名当前是否正在主屏(display 0)前台运行，用于虚拟屏启动冲突拦截。 */
    public boolean isPackageOnMainDisplay(String pkg) {
        if (pkg == null) {
            return false;
        }
        String target = pkg.trim();
        if (target.isEmpty()) {
            return false;
        }
        WindowCollector.Snapshot snapshot = null;
        try {
            snapshot = WindowCollector.collect(this, 0, false, "");
            if (snapshot == null || snapshot.entries == null) {
                return false;
            }
            for (WindowCollector.WindowEntry entry : snapshot.entries) {
                if (entry == null || entry.displayId != 0) {
                    continue;
                }
                if (entry.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                    continue;
                }
                if ((entry.active || entry.focused) && target.equals(entry.packageName)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (snapshot != null) {
                snapshot.recycle();
            }
        }
        return false;
    }

    public JSONObject inputText(String value, int x, int y, boolean tapFirst,
                                String packageFilter, boolean raw) throws Exception {
        return inputText(value, x, y, tapFirst, packageFilter, raw, 0);
    }

    public JSONObject inputText(String value, int x, int y, boolean tapFirst,
                                String packageFilter, boolean raw, int display) throws Exception {
        return inputText(value, x, y, tapFirst, packageFilter, raw, display,
                false, false, display == 0, true);
    }

    public JSONObject inputText(String value, int x, int y, boolean tapFirst,
                                String packageFilter, boolean raw, int display,
                                boolean clear, boolean submit, boolean imeLease,
                                boolean restoreClipboard) throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        final String text = value == null ? "" : value;
        if (text.length() > 16000) {
            return Json.error("text_too_long");
        }
        final int targetDisplay = Math.max(0, display);
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final boolean rawMode = raw;
        final int px = (x >= 0 && y >= 0) ? x : -1;
        final int py = (x >= 0 && y >= 0) ? y : -1;

        JSONObject safety = checkActionSafety(targetDisplay, tapFirst ? px : -1, tapFirst ? py : -1);
        if (safety != null) {
            return safety;
        }
        if (px >= 0 && py >= 0) {
            JSONObject pwdSafety = checkPasswordSafety(targetDisplay, px, py, filter, rawMode);
            if (pwdSafety != null) {
                return pwdSafety;
            }
        }

        if (tapFirst && targetDisplay <= 0 && px >= 0 && py >= 0) {
            JSONObject tapped = tap(px, py, false);
            if (!tapped.optBoolean("ok")) {
                return tapped;
            }
            waitForFocus(350L);
        }

        // Tier 1: ACTION_SET_TEXT（先不走剪贴板兜底，以便 Tier 2 IME 优先接入）
        final TraversalGuard tier1Guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                        : TraversalGuard.DEFAULT_MAX_VISITED,
                9500L);
        JSONObject tier1;
        try {
            tier1 = runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, rawMode, filter);
                try {
                    JSONObject workerSafety = snapshot.checkActionSafety(px, py);
                    if (workerSafety != null) {
                        return workerSafety;
                    }
                    return inputController.setTextInSnapshot(
                            this, mainHandler, snapshot, text, px, py, filter,
                            targetDisplay, clear, submit, restoreClipboard, false, g);
                } finally {
                    snapshot.recycle();
                }
            }, tier1Guard, 10000L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }

        String tier1Err = tier1.optString("error", "");
        if ("protected_package_blocked".equals(tier1Err)
                || "password_field_refused".equals(tier1Err)
                || "field_disabled".equals(tier1Err)) {
            return tier1;
        }
        if (tier1.optBoolean("ok", false)) {
            if (submit && !tier1.optBoolean("submitted", false)) {
                boolean fallbackEnter = tryEnterKeyFallback(targetDisplay);
                tier1.put("submitted", fallbackEnter);
                if (fallbackEnter) {
                    tier1.put("submit_method", "vscreen_enter_key");
                }
            }
            WindowCollector.invalidateRequestScope();
            return tier1;
        }

        // Tier 1.5（VsCore 硬件 KeyCharacterMap 零干扰快路径，同时支持副屏与主屏终端画布）：
        // 既不切全局 IME，也不碰系统剪贴板，可直接驱动 PTY 终端/Canvas/WebView。
        if (!clear && !text.isEmpty() && isAsciiKeyMapText(text)) {
            JSONObject asciiRes = tryCoreAsciiText(targetDisplay, text, submit);
            if (asciiRes != null && asciiRes.optBoolean("ok", false)) {
                WindowCollector.invalidateRequestScope();
                return asciiRes;
            }
        }

        // Tier 2: DroidHandImeService（严格按 "switch IME -> tap/focus -> commitText" 顺序）
        if (imeLease) {
            JSONObject tier2 = tryImeInputOrdered(
                    text, px, py, targetDisplay, filter, rawMode, clear, submit);
            if (tier2 != null) {
                String t2Err = tier2.optString("error", "");
                if ("protected_package_blocked".equals(t2Err)
                        || "password_field_blocked".equals(t2Err)
                        || "password_field_refused".equals(t2Err)
                        || "kill_switch_active".equals(t2Err)
                        || tier2.optBoolean("ok", false)) {
                    if (tier2.optBoolean("ok", false)) {
                        tier2.put("display", targetDisplay);
                        WindowCollector.invalidateRequestScope();
                    }
                    return tier2;
                }
            }
        }

        // Tier 3: 敏感剪贴板 + ACTION_PASTE（含 backup/restore，独立分配全新 TraversalGuard）
        if (!"no_editable_field".equals(tier1Err)) {
            final TraversalGuard tier3Guard = TraversalGuard.withTimeout(
                    TraversalGuard.DEFAULT_MAX_DEPTH,
                    rawMode ? TraversalGuard.DEFAULT_RAW_MAX_VISITED
                            : TraversalGuard.DEFAULT_MAX_VISITED,
                    9500L);
            JSONObject tier3;
            try {
                tier3 = runA11y(g -> {
                    WindowCollector.Snapshot snapshot =
                            WindowCollector.collect(this, targetDisplay, rawMode, filter);
                    try {
                        JSONObject workerSafety = snapshot.checkActionSafety(px, py);
                        if (workerSafety != null) {
                            return workerSafety;
                        }
                        return inputController.setTextInSnapshot(
                                this, mainHandler, snapshot, text, px, py, filter,
                                targetDisplay, clear, submit, restoreClipboard, true, g);
                    } finally {
                        snapshot.recycle();
                    }
                }, tier3Guard, 10000L);
            } catch (Throwable t) {
                JSONObject mapped = mapA11yException(t);
                if (mapped != null) {
                    return mapped;
                }
                throw t;
            }
            if (tier3.optBoolean("ok", false) && submit && !tier3.optBoolean("submitted", false)) {
                boolean fallbackEnter = tryEnterKeyFallback(targetDisplay);
                tier3.put("submitted", fallbackEnter);
                if (fallbackEnter) {
                    tier3.put("submit_method", "vscreen_enter_key");
                }
            }
            WindowCollector.invalidateRequestScope();
            return tier3;
        }

        // Tier 3.5（非标准 EditText / 终端画布兜底）：VsCore 剪贴板+KEYCODE_PASTE 或焦点节点 ACTION_PASTE
        if (!clear && !text.isEmpty()) {
            JSONObject corePaste = tryCoreClipboardPaste(
                    targetDisplay, text, submit, restoreClipboard);
            if (corePaste != null && corePaste.optBoolean("ok", false)) {
                WindowCollector.invalidateRequestScope();
                return corePaste;
            }
            JSONObject focusedPaste = tryFocusedNonEditablePaste(
                    targetDisplay, text, px, py, filter, rawMode, submit, restoreClipboard);
            if (focusedPaste != null && "protected_package_blocked".equals(
                    focusedPaste.optString("error", ""))) {
                return focusedPaste;
            }
            if (focusedPaste != null && focusedPaste.optBoolean("ok", false)) {
                if (submit && !focusedPaste.optBoolean("submitted", false)) {
                    boolean fallbackEnter = tryEnterKeyFallback(targetDisplay);
                    focusedPaste.put("submitted", fallbackEnter);
                    if (fallbackEnter) {
                        focusedPaste.put("submit_method", "vscreen_enter_key");
                    }
                }
                WindowCollector.invalidateRequestScope();
                return focusedPaste;
            }
        }

        return tier1;
    }

    /** 严格执行 Tier 2 顺序：1. 切换 IME 租约 -> 2. 点击/聚焦输入框 -> 3. commitText -> 立即释放租约。 */
    private JSONObject tryImeInputOrdered(String text, int px, int py, int display,
                                          String filter, boolean rawMode,
                                          boolean clear, boolean submit) {
        boolean acquiredLeaseHere = false;
        try {
            // 1. Switch IME（若尚未切至 DroidHandImeService，向 VsCore 申请租约；完成后在 finally 立即归还）
            if (!DroidHandImeService.isSelectedAsDefault(this)
                    || !DroidHandImeService.isConnected()) {
                JSONObject lease = DroidHandImeService.ImeLeaseManager.acquireLease(
                        this, DroidHandImeService.ImeLeaseManager.DEFAULT_LEASE_MS);
                if (lease == null || !lease.optBoolean("ok", false)) {
                    return null;
                }
                acquiredLeaseHere = true;
                long waitBindDeadline = SystemClock.elapsedRealtime() + 700L;
                while (!DroidHandImeService.isConnected()
                        && SystemClock.elapsedRealtime() < waitBindDeadline) {
                    try {
                        Thread.sleep(35L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
            DroidHandImeService ime = DroidHandImeService.getInstance();
            if (ime == null) {
                return null;
            }

            // 2. Tap / Focus 目标输入框，触发 Android 将新 IME 绑定到 InputConnection
            if (px >= 0 && py >= 0) {
                JSONObject pwdSafety = checkPasswordSafety(display, px, py, filter, rawMode);
                if (pwdSafety != null) {
                    return pwdSafety;
                }
                if (display > 0) {
                    JSONObject tapPayload = new JSONObject();
                    tapPayload.put("action", "tap");
                    tapPayload.put("x", px);
                    tapPayload.put("y", py);
                    VscreenManager.input(this, display, tapPayload);
                } else {
                    tap(px, py, false);
                }
                waitForFocus(450L);
            } else {
                TraversalGuard guard = TraversalGuard.withTimeout(
                        TraversalGuard.DEFAULT_MAX_DEPTH,
                        TraversalGuard.DEFAULT_MAX_VISITED, 2500L);
                runA11y(g -> {
                    WindowCollector.Snapshot snapshot =
                            WindowCollector.collect(this, display, rawMode, filter);
                    try {
                        return InputController.focusEditableInSnapshot(snapshot, px, py, g);
                    } finally {
                        snapshot.recycle();
                    }
                }, guard, 3000L);
                waitForFocus(300L);
            }

            long icDeadline = SystemClock.elapsedRealtime() + 300L;
            while (ime.getCurrentInputConnection() == null
                    && SystemClock.elapsedRealtime() < icDeadline) {
                try {
                    Thread.sleep(30L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            JSONObject postSafety = checkActionSafety(display, px, py);
            if (postSafety != null) {
                return postSafety;
            }
            if (px >= 0 && py >= 0) {
                JSONObject postPwd = checkPasswordSafety(display, px, py, filter, rawMode);
                if (postPwd != null) {
                    return postPwd;
                }
            }

            // 3. Commit text via in-process DroidHandImeService（内部自带密码 inputType 与受保护包拦截）
            // 在 commitText 之前记录 frameSeq / event 时间戳，确保后续 observation 等待新文本渲染落地
            long preCommitFrameSeq = display > 0
                    ? VscreenManager.currentFrameSeq(this, display) : 0L;
            long preCommitEventAt = display == 0 ? lastAnyEventAtMs : 0L;
            JSONObject committed = ime.commitText(text, clear, submit, 0);
            if (committed != null && committed.optBoolean("ok", false)
                    && (clear || submit || (text != null && !text.isEmpty()))) {
                boolean settled = waitAfterImeCommit(
                        display, preCommitFrameSeq, preCommitEventAt, submit);
                Json.put(committed, "post_commit_settled", settled);
            }
            return committed;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (acquiredLeaseHere) {
                try {
                    DroidHandImeService.ImeLeaseManager.releaseLease(this);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean isAsciiKeyMapText(String value) {
        if (value == null || value.isEmpty() || value.length() > 500) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private JSONObject tryCoreAsciiText(int displayId, String text, boolean submit) {
        if (displayId < 0 || !isAsciiKeyMapText(text) || VscreenManager.meta(this) == null) {
            return null;
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("action", "text");
            payload.put("text", text);
            JSONObject injected = VscreenManager.input(this, displayId, payload);
            if (injected == null || !injected.optBoolean("ok", false)) {
                return null;
            }
            boolean submitted = false;
            if (submit) {
                submitted = tryEnterKeyFallback(displayId);
            }
            JSONObject res = Json.ok();
            res.put("method", displayId > 0 ? "vscreen_key_events" : "core_key_events");
            res.put("chars", text.length());
            res.put("display", displayId);
            if (submit) {
                res.put("submitted", submitted);
                if (submitted) {
                    res.put("submit_method", "core_enter_key");
                }
            }
            return res;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private JSONObject tryCoreClipboardPaste(int targetDisplay, String value,
                                             boolean submit, boolean restoreClipboard) {
        if (targetDisplay < 0 || VscreenManager.meta(this) == null) {
            return null;
        }
        try {
            String backupText = null;
            boolean backupSensitive = false;
            boolean hasBackup = false;
            if (restoreClipboard) {
                try {
                    JSONObject prev = VscreenManager.clipboardGet(this);
                    if (prev != null && prev.optBoolean("ok", false)) {
                        backupText = prev.optString("text", "");
                        backupSensitive = prev.optBoolean("sensitive", false);
                        hasBackup = true;
                    }
                } catch (Throwable ignored) {
                }
            }

            final long clipSeq = VSCREEN_CLIPBOARD_SEQ.incrementAndGet();
            JSONObject clipSet = VscreenManager.clipboardSet(this, value, true);
            if (clipSet == null || !clipSet.optBoolean("ok", false)) {
                return null;
            }

            JSONObject pastePayload = new JSONObject();
            pastePayload.put("action", "key");
            pastePayload.put("key", "paste");
            JSONObject pasted = VscreenManager.input(this, targetDisplay, pastePayload);

            boolean submitted = false;
            if (pasted != null && pasted.optBoolean("ok", false) && submit) {
                submitted = tryEnterKeyFallback(targetDisplay);
            }

            final Context appCtx = getApplicationContext();
            final boolean shouldRestore = hasBackup;
            final String prevText = backupText;
            final boolean prevSens = backupSensitive;
            mainHandler.postDelayed(() -> {
                if (VSCREEN_CLIPBOARD_SEQ.get() != clipSeq) {
                    return;
                }
                try {
                    if (shouldRestore) {
                        VscreenManager.clipboardSet(appCtx, prevText, prevSens);
                    } else {
                        VscreenManager.clipboardSet(appCtx, "", false);
                    }
                } catch (Throwable ignored) {
                }
            }, ClipboardHelper.DEFAULT_CLEAR_DELAY_MS);

            if (pasted == null || !pasted.optBoolean("ok", false)) {
                return null;
            }
            pasted.put("method", "blind_paste_core");
            pasted.put("chars", value.length());
            pasted.put("display", targetDisplay);
            pasted.put("clipboard_restore_scheduled", true);
            if (submit) {
                pasted.put("submitted", submitted);
                if (submitted) {
                    pasted.put("submit_method", "core_enter_key");
                }
            }
            return pasted;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private JSONObject tryFocusedNonEditablePaste(int targetDisplay, String value,
                                                  int px, int py, String filter, boolean rawMode,
                                                  boolean submit, boolean restoreClipboard) {
        if (value == null || value.isEmpty() || ClipboardHelper.isTooLarge(value)) {
            return null;
        }
        TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 3000L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, rawMode, filter);
                try {
                    JSONObject workerSafety = snapshot.checkActionSafety(px, py);
                    if (workerSafety != null) {
                        return workerSafety;
                    }
                    return inputController.pasteFocusedNonEditableInSnapshot(
                            this, mainHandler, snapshot, value, px, py,
                            targetDisplay, submit, restoreClipboard);
                } finally {
                    snapshot.recycle();
                }
            }, guard, 3500L);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean tryEnterKeyFallback(int display) {
        if (VscreenManager.meta(this) == null) {
            return false;
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", "enter");
            JSONObject res = VscreenManager.input(this, Math.max(0, display), payload);
            return res != null && res.optBoolean("ok", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public JSONObject blindInput(String text, int x, int y, boolean tapFirst,
                                 boolean submit, boolean restoreClipboard, int display)
            throws Exception {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        String value = text == null ? "" : text;
        if (ClipboardHelper.isTooLarge(value)) {
            return Json.error("clipboard_too_large");
        }
        int targetDisplay = Math.max(0, display);
        int px = (x >= 0 && y >= 0) ? x : -1;
        int py = (x >= 0 && y >= 0) ? y : -1;

        JSONObject safety = checkActionSafety(targetDisplay, tapFirst ? px : -1, tapFirst ? py : -1);
        if (safety != null) {
            return safety;
        }
        if (px >= 0 && py >= 0) {
            JSONObject pwd = checkPasswordSafety(targetDisplay, px, py, "", false);
            if (pwd != null) {
                return pwd;
            }
        }

        if (targetDisplay == 0) {
            boolean coreOnline = VscreenManager.meta(this) != null;
            boolean tappedAlready = false;

            // 主屏通道 1：VsCore 在线且文本为 ASCII 时，直接走硬件 KeyCharacterMap（直达 PTY 终端，零剪贴板/零 IME 干扰）
            if (coreOnline && !value.isEmpty() && isAsciiKeyMapText(value)) {
                if (tapFirst && px >= 0 && py >= 0) {
                    JSONObject tapped = tap(px, py, false);
                    if (!tapped.optBoolean("ok", false)) {
                        return tapped;
                    }
                    tappedAlready = true;
                    waitForFocus(350L);
                    JSONObject postSafety = checkActionSafety(0, px, py);
                    if (postSafety != null) {
                        return postSafety;
                    }
                    JSONObject postPwd = checkPasswordSafety(0, px, py, "", false);
                    if (postPwd != null) {
                        return postPwd;
                    }
                }
                JSONObject asciiRes = tryCoreAsciiText(0, value, submit);
                if (asciiRes != null && asciiRes.optBoolean("ok", false)) {
                    WindowCollector.invalidateRequestScope();
                    return asciiRes;
                }
            }

            // 主屏通道 2：内置隐形 DroidHandImeService（支持中文与 PTY InputConnection）
            int imeTapX = (tapFirst && !tappedAlready) ? px : -1;
            int imeTapY = (tapFirst && !tappedAlready) ? py : -1;
            JSONObject imeRes = tryImeInputOrdered(
                    value, imeTapX, imeTapY,
                    0, "", false, false, submit);
            if (imeRes != null && (imeRes.optBoolean("ok", false)
                    || "protected_package_blocked".equals(imeRes.optString("error"))
                    || "password_field_blocked".equals(imeRes.optString("error"))
                    || "password_field_refused".equals(imeRes.optString("error")))) {
                WindowCollector.invalidateRequestScope();
                return imeRes;
            }

            // 主屏通道 3：VsCore 在线时走敏感剪贴板 + KEYCODE_PASTE + 延时还原（适配含中文的终端/自绘视图）
            if (coreOnline) {
                if (!tappedAlready && tapFirst && px >= 0 && py >= 0) {
                    JSONObject tapped = tap(px, py, false);
                    if (!tapped.optBoolean("ok", false)) {
                        return tapped;
                    }
                    tappedAlready = true;
                    waitForFocus(350L);
                    JSONObject postSafety = checkActionSafety(0, px, py);
                    if (postSafety != null) {
                        return postSafety;
                    }
                    JSONObject postPwd = checkPasswordSafety(0, px, py, "", false);
                    if (postPwd != null) {
                        return postPwd;
                    }
                }
                JSONObject corePaste = tryCoreClipboardPaste(0, value, submit, restoreClipboard);
                if (corePaste != null && corePaste.optBoolean("ok", false)) {
                    WindowCollector.invalidateRequestScope();
                    return corePaste;
                }
            }

            // 主屏通道 4：纯无障碍焦点节点 ACTION_PASTE 兜底（若终端视图支持系统粘贴动作）
            if (!value.isEmpty()) {
                if (!tappedAlready && tapFirst && px >= 0 && py >= 0) {
                    JSONObject tapped = tap(px, py, false);
                    if (tapped.optBoolean("ok", false)) {
                        tappedAlready = true;
                        waitForFocus(350L);
                        JSONObject postSafety = checkActionSafety(0, px, py);
                        if (postSafety != null) {
                            return postSafety;
                        }
                        JSONObject postPwd = checkPasswordSafety(0, px, py, "", false);
                        if (postPwd != null) {
                            return postPwd;
                        }
                    }
                }
                JSONObject focusedPaste = tryFocusedNonEditablePaste(
                        0, value, px, py, "", false, submit, restoreClipboard);
                if (focusedPaste != null && (focusedPaste.optBoolean("ok", false)
                        || "protected_package_blocked".equals(focusedPaste.optString("error")))) {
                    if (focusedPaste.optBoolean("ok", false)) {
                        WindowCollector.invalidateRequestScope();
                    }
                    return focusedPaste;
                }
            }

            JSONObject err = Json.error("priv_required");
            err.put("display", 0);
            err.put("vscreen_core_online", coreOnline);
            err.put("ime_connected", DroidHandImeService.isConnected());
            err.put("hint", "主屏盲输/终端画布输入需满足其一：① 在系统设置启用并切换为「DroidHand 隐形输入法」；② 先启动虚拟屏核心（dh_manage op='vscreen_create'）启用硬件 KeyEvent 与粘贴通道");
            return err;
        }

        // 副屏盲输入：tap -> waitForFocus -> ASCII KCM 优先 -> 敏感剪贴板备份/粘贴/恢复
        if (tapFirst && px >= 0 && py >= 0) {
            JSONObject tapPayload = new JSONObject();
            tapPayload.put("action", "tap");
            tapPayload.put("x", px);
            tapPayload.put("y", py);
            JSONObject tapped = VscreenManager.input(this, targetDisplay, tapPayload);
            if (tapped == null || !tapped.optBoolean("ok", false)) {
                return tapped != null ? tapped : Json.error("core_unreachable");
            }
            waitForFocus(450L);
        }

        JSONObject postSafety = checkActionSafety(targetDisplay, px, py);
        if (postSafety != null) {
            return postSafety;
        }
        if (px >= 0 && py >= 0) {
            JSONObject postPwd = checkPasswordSafety(targetDisplay, px, py, "", false);
            if (postPwd != null) {
                return postPwd;
            }
        }

        // 副屏可打印 ASCII 盲输入优先走 VsCore KeyCharacterMap（完全不碰系统剪贴板）。
        if (!value.isEmpty() && isAsciiKeyMapText(value)) {
            JSONObject asciiRes = tryCoreAsciiText(targetDisplay, value, submit);
            if (asciiRes != null && asciiRes.optBoolean("ok", false)) {
                WindowCollector.invalidateRequestScope();
                return asciiRes;
            }
        }

        JSONObject corePaste = tryCoreClipboardPaste(
                targetDisplay, value, submit, restoreClipboard);
        WindowCollector.invalidateRequestScope();
        return corePaste != null ? corePaste : Json.error("core_unreachable");
    }

    // ------------------------------------------------------------------
    // 全局按键
    // ------------------------------------------------------------------

    public JSONObject globalKey(String key) throws Exception {
        final String name = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        int action = -1;
        if ("back".equals(name)) {
            action = GLOBAL_ACTION_BACK;
        } else if ("home".equals(name)) {
            action = GLOBAL_ACTION_HOME;
        } else if ("recents".equals(name) || "recent".equals(name)) {
            action = GLOBAL_ACTION_RECENTS;
        } else if ("notifications".equals(name) || "notification".equals(name)) {
            action = GLOBAL_ACTION_NOTIFICATIONS;
        } else if ("quick_settings".equals(name) || "quicksettings".equals(name)) {
            action = GLOBAL_ACTION_QUICK_SETTINGS;
        } else if ("power".equals(name) || "power_dialog".equals(name)) {
            action = GLOBAL_ACTION_POWER_DIALOG;
        } else if ("lock".equals(name) || "lock_screen".equals(name)) {
            action = GLOBAL_ACTION_LOCK_SCREEN;
        }
        if (action < 0) {
            JSONObject error = Json.error("unknown_key");
            error.put("supported", new JSONArray().put("back").put("home").put("recents")
                    .put("notifications").put("quick_settings").put("power").put("lock"));
            return error;
        }
        if (!ProtectedPackages.isKeyAllowedOnProtected(name)) {
            JSONObject safety = checkActionSafety(0, -1, -1);
            if (safety != null) {
                return safety;
            }
        }
        final int globalAction = action;
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 4500L);
        try {
            return runA11y(g -> {
                boolean accepted = performGlobalAction(globalAction);
                if (accepted) {
                    WindowCollector.invalidateRequestScope();
                }
                JSONObject result = accepted ? Json.ok() : Json.error("global_action_rejected");
                result.put("key", name);
                return result;
            }, guard, 5000L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    // ------------------------------------------------------------------
    // 截图（Android 11+，自适应 350ms 限频 + 无外层 runOnMain）
    // ------------------------------------------------------------------

    public Bitmap takeScreenshotBitmap() throws Exception {
        JSONObject safety = checkScreenshotSafety(Display.DEFAULT_DISPLAY);
        if (safety != null) {
            throw new IllegalStateException(
                    safety.optString("error", "protected_package_blocked"));
        }
        IllegalStateException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!active) {
                throw new IllegalStateException("screenshot_service_destroyed");
            }
            try {
                return takeScreenshotOnce();
            } catch (IllegalStateException failure) {
                last = failure;
                String message = failure.getMessage() == null ? "" : failure.getMessage();
                if ("screenshot_failed:6".equals(message)
                        || "secure_window_blocked".equals(message)) {
                    throw new IllegalStateException("secure_window_blocked");
                }
                boolean retryable = "screenshot_failed:1".equals(message)
                        || "screenshot_failed:3".equals(message)
                        || "screenshot_timeout".equals(message)
                        || "screenshot_unavailable".equals(message);
                if (!retryable || attempt == 2 || !active) {
                    throw failure;
                }
                long backoffMs = "screenshot_failed:3".equals(message)
                        ? SCREENSHOT_MIN_INTERVAL_SLOW_MS
                        : 500L * (attempt + 1);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
        throw last == null ? new IllegalStateException("screenshot_failed") : last;
    }

    private Bitmap takeScreenshotOnce() throws Exception {
        synchronized (screenshotRateLock) {
            long minInterval = currentScreenshotIntervalMs;
            long now = SystemClock.elapsedRealtime();
            long elapsed = now - lastScreenshotAttemptMs;
            if (lastScreenshotAttemptMs > 0L && elapsed >= 0L && elapsed < minInterval) {
                long waitMs = minInterval - elapsed;
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("screenshot_interrupted");
                }
            }
            lastScreenshotAttemptMs = SystemClock.elapsedRealtime();
        }

        final ScreenshotWaiter waiter = new ScreenshotWaiter();
        activeScreenshotWaiters.add(waiter);
        try {
            if (!active) {
                throw new IllegalStateException("screenshot_service_destroyed");
            }
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor,
                        new AccessibilityService.TakeScreenshotCallback() {
                            @Override
                            public void onSuccess(
                                    AccessibilityService.ScreenshotResult screenshot) {
                                if (Build.VERSION.SDK_INT >= 31) {
                                    currentScreenshotIntervalMs = SCREENSHOT_MIN_INTERVAL_FAST_MS;
                                }
                                HardwareBuffer buffer = null;
                                Bitmap wrapped = null;
                                try {
                                    buffer = screenshot.getHardwareBuffer();
                                    if (waiter.abandoned.get()) {
                                        return;
                                    }
                                    if (buffer == null) {
                                        waiter.failureRef.set("bitmap_wrap_failed");
                                        return;
                                    }
                                    wrapped = Bitmap.wrapHardwareBuffer(
                                            buffer, screenshot.getColorSpace());
                                    if (wrapped == null) {
                                        waiter.failureRef.set("bitmap_wrap_failed");
                                        return;
                                    }
                                    if (waiter.abandoned.get()) {
                                        return;
                                    }
                                    Bitmap copy = wrapped.copy(Bitmap.Config.ARGB_8888, false);
                                    if (copy == null) {
                                        waiter.failureRef.set("bitmap_copy_failed");
                                    } else if (waiter.abandoned.get()) {
                                        copy.recycle();
                                    } else {
                                        waiter.bitmapRef.set(copy);
                                    }
                                } catch (Throwable t) {
                                    waiter.failureRef.set("screenshot_error:"
                                            + t.getClass().getSimpleName());
                                } finally {
                                    if (wrapped != null && !wrapped.isRecycled()) {
                                        try {
                                            wrapped.recycle();
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    if (buffer != null) {
                                        try {
                                            buffer.close();
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    waiter.latch.countDown();
                                }
                            }

                            @Override
                            public void onFailure(int errorCode) {
                                if (errorCode == 3) {
                                    currentScreenshotIntervalMs = SCREENSHOT_MIN_INTERVAL_SLOW_MS;
                                }
                                if (errorCode == 6) {
                                    waiter.failureRef.set("secure_window_blocked");
                                } else {
                                    waiter.failureRef.set("screenshot_failed:" + errorCode);
                                }
                                waiter.latch.countDown();
                            }
                        });
            } catch (Throwable t) {
                waiter.failureRef.compareAndSet(null, "screenshot_invoke_failed");
                waiter.latch.countDown();
            }

            if (!waiter.latch.await(6000, TimeUnit.MILLISECONDS)) {
                waiter.abandoned.set(true);
                throw new IllegalStateException("screenshot_timeout");
            }
            String failure = waiter.failureRef.get();
            if (failure != null) {
                throw new IllegalStateException(failure);
            }
            Bitmap bitmap = waiter.bitmapRef.get();
            if (bitmap == null) {
                throw new IllegalStateException("screenshot_unavailable");
            }
            return bitmap;
        } finally {
            waiter.abandoned.set(true);
            activeScreenshotWaiters.remove(waiter);
        }
    }

    // ------------------------------------------------------------------
    // 应用
    // ------------------------------------------------------------------

    /** 按包名或应用名启动应用。无障碍服务上下文可绕过后台启动 Activity 的限制。 */
    public JSONObject launchApp(String query) throws JSONException {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Json.error("missing_query");
        }
        if (ProtectedPackages.isBlockedOrProtected(this, q)) {
            return WindowCollector.protectedBlockedError(q);
        }

        List<AppIndex.Entry> launchable = AppIndex.filterLaunchable(AppIndex.getCached(this));
        AppIndex.Entry chosen = AppIndex.find(launchable, q);
        if (chosen == null) {
            launchable = AppIndex.filterLaunchable(AppIndex.refresh(this));
            chosen = AppIndex.find(launchable, q);
        }
        if (chosen == null) {
            return buildAppNotFoundError(q, launchable);
        }
        if (ProtectedPackages.isBlockedOrProtected(this, chosen.packageName)) {
            return WindowCollector.protectedBlockedError(chosen.packageName);
        }

        KeyguardManager km = null;
        try {
            km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        } catch (Throwable ignored) {
        }
        if (km != null && km.isKeyguardLocked()) {
            JSONObject error = Json.error("keyguard_locked");
            error.put("package", chosen.packageName);
            error.put("label", chosen.label);
            error.put("hint", "设备处于锁屏状态，请先解锁后再启动应用");
            return error;
        }

        PackageManager pm = getPackageManager();
        Intent intent = null;
        try {
            intent = pm.getLaunchIntentForPackage(chosen.packageName);
        } catch (Throwable ignored) {
        }
        if (intent == null && chosen.component != null) {
            intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.setComponent(chosen.component);
        }
        if (intent == null) {
            JSONObject error = Json.error("app_not_launchable");
            error.put("package", chosen.packageName);
            error.put("label", chosen.label);
            return error;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);

        ComponentName targetComponent = chosen.component != null
                ? chosen.component : intent.getComponent();
        String preLaunchPkg = currentForegroundPackage();
        Bundle launchOpts = buildLaunchOptionsBundle();
        JSONArray attempted = new JSONArray();
        String launchMethod = "start_activity";
        boolean launched = false;
        Throwable lastLaunchError = null;

        // Tier 1: AccessibilityService.startActivity（附带 Android 14+ BAL opt-in ActivityOptions）
        attempted.put("start_activity");
        try {
            if (launchOpts != null) {
                startActivity(intent, launchOpts);
            } else {
                startActivity(intent);
            }
            int state = waitForLaunchTransition(
                    km, preLaunchPkg, chosen.packageName, 550L);
            if (state < 0) {
                return buildKeyguardLockedError(chosen);
            }
            launched = (state > 0);
        } catch (ActivityNotFoundException e) {
            JSONObject error = Json.error("app_not_launchable");
            error.put("package", chosen.packageName);
            error.put("label", chosen.label);
            error.put("detail", String.valueOf(e.getMessage()));
            return error;
        } catch (Throwable t) {
            lastLaunchError = t;
        }

        // Tier 2: LauncherApps.startMainActivity（部分 HyperOS/Android 15–17 机型走 LauncherApps 通道更稳）
        if (!launched && targetComponent != null) {
            attempted.put("launcher_apps");
            try {
                LauncherApps launcherApps =
                        (LauncherApps) getSystemService(Context.LAUNCHER_APPS_SERVICE);
                if (launcherApps != null) {
                    launcherApps.startMainActivity(
                            targetComponent, Process.myUserHandle(), null, launchOpts);
                    int state = waitForLaunchTransition(
                            km, preLaunchPkg, chosen.packageName, 500L);
                    if (state < 0) {
                        return buildKeyguardLockedError(chosen);
                    }
                    if (state > 0) {
                        launched = true;
                        launchMethod = "launcher_apps";
                    }
                }
            } catch (Throwable t) {
                lastLaunchError = t;
            }
        }

        // Tier 3: PendingIntent + ActivityOptions BAL opt-in
        if (!launched) {
            attempted.put("pending_intent");
            try {
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getActivity(
                        this, chosen.packageName.hashCode() & 0x7fffffff, intent, piFlags,
                        launchOpts);
                if (pi != null) {
                    pi.send(this, 0, null, null, null, null, launchOpts);
                    int state = waitForLaunchTransition(
                            km, preLaunchPkg, chosen.packageName, 500L);
                    if (state < 0) {
                        return buildKeyguardLockedError(chosen);
                    }
                    if (state > 0) {
                        launched = true;
                        launchMethod = "pending_intent";
                    }
                }
            } catch (Throwable t) {
                lastLaunchError = t;
            }
        }

        // Tier 4: 若 VsCore（Shell uid 2000）已在线，借其合法的后台拉起权限切主屏应用
        boolean coreOnline = VscreenManager.meta(this) != null;
        if (!launched && coreOnline) {
            attempted.put("vscreen_core_shell");
            try {
                JSONObject spec = new JSONObject();
                spec.put("display_id", 0);
                spec.put("allow_display_zero", true);
                spec.put("package", chosen.packageName);
                spec.put("action", Intent.ACTION_MAIN);
                if (targetComponent != null) {
                    spec.put("component", targetComponent.flattenToShortString());
                }
                JSONObject coreRes = VscreenManager.startActivity(this, spec);
                if (coreRes != null && coreRes.optBoolean("ok", false)) {
                    int state = waitForLaunchTransition(
                            km, preLaunchPkg, chosen.packageName, LAUNCH_VERIFY_POLL_MS);
                    if (state < 0) {
                        return buildKeyguardLockedError(chosen);
                    }
                    if (state > 0) {
                        launched = true;
                        launchMethod = "vscreen_core_shell";
                    }
                }
            } catch (Throwable t) {
                lastLaunchError = t;
            }
        }

        if (!launched) {
            String currentPkg = currentForegroundPackage();
            boolean switched = chosen.packageName.equals(currentPkg)
                    || (!preLaunchPkg.isEmpty() && !currentPkg.isEmpty()
                            && !currentPkg.equals(preLaunchPkg))
                    || (lastLaunchError == null && currentPkg.isEmpty());
            if (switched) {
                launched = true;
            } else {
                JSONObject error = Json.error("launch_blocked_by_bal_or_keyguard");
                error.put("package", chosen.packageName);
                error.put("label", chosen.label);
                error.put("foreground_package", currentPkg);
                error.put("attempted_methods", attempted);
                error.put("vscreen_core_online", coreOnline);
                if (lastLaunchError != null) {
                    error.put("detail", lastLaunchError.getClass().getSimpleName()
                            + ": " + lastLaunchError.getMessage());
                }
                error.put("hint", coreOnline
                        ? "应用启动被系统后台弹出界面（BAL）或锁屏拦截；请在系统设置「应用权限 → DroidHand」开启「后台弹出界面」"
                        : "应用启动被 Android 17 / HyperOS 后台弹出界面（BAL）拦截（已尝试 startActivity/LauncherApps/PendingIntent，且 VsCore 未启动）；请在系统设置允许 DroidHand「后台弹出界面」，或先启动后台虚拟屏核心（dh_manage op='vscreen_create'）走 Shell 通道拉起");
                return error;
            }
        }

        WindowCollector.invalidateRequestScope();
        JSONObject result = Json.ok();
        result.put("package", chosen.packageName);
        result.put("label", chosen.label);
        result.put("method", launchMethod);
        return result;
    }

    private static JSONObject buildKeyguardLockedError(AppIndex.Entry chosen) throws JSONException {
        JSONObject error = Json.error("keyguard_locked");
        error.put("package", chosen.packageName);
        error.put("label", chosen.label);
        error.put("hint", "设备处于锁屏状态，请先解锁后再启动应用");
        return error;
    }

    private static Bundle buildLaunchOptionsBundle() {
        try {
            ActivityOptions opts = ActivityOptions.makeBasic();
            if (Build.VERSION.SDK_INT >= 34) {
                int allowMode = 1; // MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                try {
                    allowMode = ActivityOptions.class
                            .getField("MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS")
                            .getInt(null);
                } catch (Throwable ignored) {
                    try {
                        allowMode = ActivityOptions.class
                                .getField("MODE_BACKGROUND_ACTIVITY_START_ALLOWED")
                                .getInt(null);
                    } catch (Throwable ignored2) {
                    }
                }
                try {
                    Method m = ActivityOptions.class.getMethod(
                            "setPendingIntentBackgroundActivityStartMode", int.class);
                    m.invoke(opts, allowMode);
                } catch (Throwable ignored) {
                }
                try {
                    Method m2 = ActivityOptions.class.getMethod(
                            "setPendingIntentCreatorBackgroundActivityStartMode", int.class);
                    m2.invoke(opts, allowMode);
                } catch (Throwable ignored) {
                }
            }
            return opts.toBundle();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 轮询验证主屏前台包名切换：
     * 返回 1 表示已切离原应用或已进入目标应用；返回 -1 表示遇到锁屏；返回 0 表示超时未切走。
     */
    private int waitForLaunchTransition(KeyguardManager km, String preLaunchPkg,
                                        String targetPkg, long timeoutMs) {
        if (preLaunchPkg == null || preLaunchPkg.isEmpty() || preLaunchPkg.equals(targetPkg)) {
            return 1;
        }
        long deadline = SystemClock.elapsedRealtime() + Math.max(150L, timeoutMs);
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(90L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (km != null && km.isKeyguardLocked()) {
                return -1;
            }
            String currentPkg = currentForegroundPackage();
            if (!currentPkg.isEmpty()
                    && (!currentPkg.equals(preLaunchPkg) || targetPkg.equals(currentPkg))) {
                return 1;
            }
        }
        String finalPkg = currentForegroundPackage();
        if (finalPkg.isEmpty() || !finalPkg.equals(preLaunchPkg) || targetPkg.equals(finalPkg)) {
            return 1;
        }
        return 0;
    }

    private String currentForegroundPackage() {
        String rootPkg = "";
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root != null) {
                rootPkg = WindowCollector.str(root.getPackageName()).trim();
            }
        } catch (Throwable ignored) {
        } finally {
            WindowCollector.safeRecycle(root);
        }
        if (!rootPkg.isEmpty() && !"com.android.systemui".equals(rootPkg)) {
            return rootPkg;
        }
        // HyperOS/平板上 getRootInActiveWindow 偶发落到 systemui 或为空，补充查主屏顶层应用窗口
        List<AccessibilityWindowInfo> windows = null;
        try {
            windows = getWindows();
        } catch (Throwable ignored) {
        }
        if (windows != null && !windows.isEmpty()) {
            String bestPkg = "";
            int bestLayer = Integer.MIN_VALUE;
            for (AccessibilityWindowInfo win : windows) {
                if (win == null) {
                    continue;
                }
                AccessibilityNodeInfo winRoot = null;
                try {
                    int winDisplay = 0;
                    try {
                        winDisplay = win.getDisplayId();
                    } catch (Throwable ignored) {
                    }
                    if (winDisplay != 0 || win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        continue;
                    }
                    int layer = win.getLayer();
                    if (layer < bestLayer) {
                        continue;
                    }
                    winRoot = WindowCollector.getRootCompat(win);
                    String pkg = winRoot != null ? WindowCollector.str(winRoot.getPackageName()).trim() : "";
                    if (!pkg.isEmpty() && !"com.android.systemui".equals(pkg)) {
                        bestLayer = layer;
                        bestPkg = pkg;
                    }
                } catch (Throwable ignored) {
                } finally {
                    WindowCollector.safeRecycle(winRoot);
                    WindowCollector.safeRecycle(win);
                }
            }
            if (!bestPkg.isEmpty()) {
                return bestPkg;
            }
        }
        if (!rootPkg.isEmpty()) {
            return rootPkg;
        }
        return lastEventPackage == null ? "" : lastEventPackage;
    }

    private JSONObject buildAppNotFoundError(String query, List<AppIndex.Entry> launchable)
            throws JSONException {
        JSONObject error = Json.error("app_not_found");
        error.put("query", query);
        error.put("launchable_apps", launchable.size());
        JSONArray candidates = new JSONArray();
        List<AppIndex.Entry> matched = AppIndex.findCandidates(this, launchable, query, 5);
        for (AppIndex.Entry entry : matched) {
            JSONObject item = new JSONObject();
            item.put("package", entry.packageName);
            item.put("label", entry.label);
            candidates.put(item);
        }
        error.put("candidates", candidates);
        return error;
    }

    // ------------------------------------------------------------------
    // 当前窗口信息
    // ------------------------------------------------------------------

    public JSONObject currentWindow() throws Exception {
        return currentWindow(0);
    }

    public JSONObject currentWindow(int display) throws Exception {
        final int targetDisplay = Math.max(0, display);
        final TraversalGuard guard = TraversalGuard.withTimeout(
                TraversalGuard.DEFAULT_MAX_DEPTH,
                TraversalGuard.DEFAULT_MAX_VISITED, 7500L);
        try {
            return runA11y(g -> {
                WindowCollector.Snapshot snapshot =
                        WindowCollector.collect(this, targetDisplay, false, "");
                try {
                    if (snapshot.hasProtectedPackage()) {
                        SnapshotCache.clear(targetDisplay);
                        return WindowCollector.protectedBlockedError(snapshot.protectedPackage);
                    }
                    if (snapshot.hostActiveOrFocused) {
                        SnapshotCache.clear(targetDisplay);
                        return WindowCollector.hostBlockedError();
                    }
                    List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
                    JSONArray windows = WindowCollector.windowsJson(snapshot.entries);
                    if (included.isEmpty()) {
                        JSONObject error = Json.error("no_active_window");
                        error.put("display", targetDisplay);
                        error.put("windows", windows);
                        return error;
                    }
                    String topPackage = WindowCollector.preferredPackage(included);
                    JSONObject result = Json.ok();
                    result.put("package", topPackage);
                    result.put("activity", lastEventPackage.equals(topPackage) ? lastEventClass : "");
                    result.put("display", targetDisplay);
                    result.put("screen", WindowCollector.screenSizeJson(this, targetDisplay));
                    result.put("windowCount", included.size());
                    result.put("windows", windows);
                    result.put("rev", SnapshotCache.currentRev(targetDisplay));
                    AccessibilityNodeInfo focused = null;
                    for (WindowCollector.WindowEntry entry : included) {
                        focused = entry.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                        if (focused != null) {
                            break;
                        }
                    }
                    if (focused != null) {
                        try {
                            result.put("input_focused", focused.isEditable());
                            result.put("password_field", focused.isPassword());
                        } finally {
                            WindowCollector.safeRecycle(focused);
                        }
                    } else {
                        result.put("input_focused", false);
                    }
                    return result;
                } finally {
                    snapshot.recycle();
                }
            }, guard, 8000L);
        } catch (Throwable t) {
            JSONObject mapped = mapA11yException(t);
            if (mapped != null) {
                return mapped;
            }
            throw t;
        }
    }

    /** 只解析启动目标，不真正启动；供副屏启动接口换取 component。 */
    public JSONObject resolveLaunch(String query) throws JSONException {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Json.error("missing_query");
        }
        if (ProtectedPackages.isBlockedOrProtected(this, q)) {
            return WindowCollector.protectedBlockedError(q);
        }
        List<AppIndex.Entry> launchable = AppIndex.filterLaunchable(AppIndex.getCached(this));
        AppIndex.Entry chosen = AppIndex.find(launchable, q);
        if (chosen == null) {
            launchable = AppIndex.filterLaunchable(AppIndex.refresh(this));
            chosen = AppIndex.find(launchable, q);
        }
        if (chosen == null) {
            return buildAppNotFoundError(q, launchable);
        }
        if (ProtectedPackages.isBlockedOrProtected(this, chosen.packageName)) {
            return WindowCollector.protectedBlockedError(chosen.packageName);
        }
        String component = "";
        if (chosen.component != null) {
            component = chosen.component.flattenToShortString();
        } else {
            try {
                Intent intent = getPackageManager().getLaunchIntentForPackage(chosen.packageName);
                if (intent != null && intent.getComponent() != null) {
                    component = intent.getComponent().flattenToShortString();
                }
            } catch (Throwable ignored) {
            }
        }
        JSONObject result = Json.ok();
        result.put("package", chosen.packageName);
        result.put("label", chosen.label);
        result.put("component", component);
        return result;
    }
}
