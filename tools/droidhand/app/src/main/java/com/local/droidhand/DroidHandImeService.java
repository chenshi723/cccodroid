package com.local.droidhand;

import android.content.ComponentName;
import android.content.Context;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 内置隐形专用输入法：
 * - onEvaluateInputViewShown() 恒返回 false，不弹出软键盘遮挡屏幕。
 * - 同进程内存直接调用 commitText()，零外部广播，支持中文/Emoji/多行与 performEditorAction。
 * - 严格拒绝密码框（TYPE_MASK_VARIATION 密码变体）与受保护/宿主包。
 * - 配合 ImeLeaseManager 与 VscreenManager.imeSwitch/imeRestore 实现 5-10s 租约及异常快恢复。
 */
public class DroidHandImeService extends InputMethodService {

    private static final String TAG = "DroidHandIME";
    private static volatile DroidHandImeService instance;

    public static DroidHandImeService getInstance() {
        return instance;
    }

    public static boolean isConnected() {
        return instance != null;
    }

    public static String componentId(Context ctx) {
        if (ctx == null) {
            return "com.local.droidhand/.DroidHandImeService";
        }
        return new ComponentName(ctx, DroidHandImeService.class).flattenToShortString();
    }

    public static boolean isEnabledInSettings(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            InputMethodManager imm =
                    (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                List<InputMethodInfo> list = imm.getEnabledInputMethodList();
                if (list != null) {
                    String pkg = ctx.getPackageName();
                    String cls = DroidHandImeService.class.getName();
                    for (InputMethodInfo info : list) {
                        if (info != null && pkg.equals(info.getPackageName())
                                && cls.equals(info.getServiceName())) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(), Settings.Secure.ENABLED_INPUT_METHODS);
            if (enabled == null || enabled.isEmpty()) {
                return false;
            }
            ComponentName cn = new ComponentName(ctx, DroidHandImeService.class);
            return enabled.contains(cn.flattenToString())
                    || enabled.contains(cn.flattenToShortString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isSelectedAsDefault(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            String current = Settings.Secure.getString(
                    ctx.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            if (current == null || current.isEmpty()) {
                return false;
            }
            ComponentName cn = new ComponentName(ctx, DroidHandImeService.class);
            return current.equals(cn.flattenToString())
                    || current.equals(cn.flattenToShortString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        ImeLeaseManager.installExceptionHook(getApplicationContext());
        Log.i(TAG, "DroidHandImeService created");
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        ImeLeaseManager.restoreFastOnDestroy(getApplicationContext());
        Log.i(TAG, "DroidHandImeService destroyed");
        super.onDestroy();
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        return false;
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    /** 校验 EditorInfo 是否为密码框变体。 */
    public static boolean isPasswordEditor(EditorInfo info) {
        if (info == null) {
            return false;
        }
        int inputType = info.inputType;
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        if (cls == InputType.TYPE_CLASS_TEXT) {
            return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        if (cls == InputType.TYPE_CLASS_NUMBER) {
            return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        }
        return false;
    }

    public JSONObject commitText(final String text, final boolean clearFirst,
                                 final boolean submit, final int imeAction) {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return commitTextOnMain(text, clearFirst, submit, imeAction);
        }
        final AtomicReference<JSONObject> resultRef = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                resultRef.set(commitTextOnMain(text, clearFirst, submit, imeAction));
            } catch (Throwable t) {
                JSONObject err = Json.error("ime_commit_error");
                Json.put(err, "detail", t.getMessage());
                resultRef.set(err);
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(3000L, TimeUnit.MILLISECONDS)) {
                return Json.error("ime_timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Json.error("ime_interrupted");
        }
        JSONObject res = resultRef.get();
        return res != null ? res : Json.error("ime_commit_error");
    }

    private JSONObject commitTextOnMain(String text, boolean clearFirst,
                                        boolean submit, int imeAction) {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        EditorInfo info = getCurrentInputEditorInfo();
        if (info != null && info.packageName != null
                && ProtectedPackages.isBlockedOrProtected(this, info.packageName)) {
            JSONObject err = Json.error("protected_package_blocked");
            Json.put(err, "package", info.packageName);
            return err;
        }
        if (isPasswordEditor(info)) {
            return Json.error("password_field_blocked");
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) {
            return Json.error("no_input_connection");
        }

        ic.beginBatchEdit();
        try {
            ic.finishComposingText();
            if (clearFirst) {
                clearExistingText(ic);
            }
            if (text != null && !text.isEmpty()) {
                if (!ic.commitText(text, 1)) {
                    return Json.error("ime_commit_failed");
                }
            }
            if (submit) {
                int action = imeAction > 0
                        ? imeAction
                        : (info != null ? (info.imeOptions & EditorInfo.IME_MASK_ACTION)
                                : EditorInfo.IME_ACTION_NONE);
                boolean acted = false;
                if (action != EditorInfo.IME_ACTION_NONE
                        && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                    acted = ic.performEditorAction(action);
                }
                if (!acted) {
                    acted = sendDefaultEditorAction(true);
                }
                if (!acted) {
                    acted = ic.performEditorAction(EditorInfo.IME_ACTION_DONE);
                }
                if (!acted) {
                    sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER);
                }
            }
        } finally {
            try {
                ic.endBatchEdit();
            } catch (Throwable ignored) {
            }
        }

        JSONObject ok = Json.ok();
        Json.put(ok, "method", "droidhand_ime");
        Json.put(ok, "length", text == null ? 0 : text.length());
        Json.put(ok, "cleared", clearFirst);
        Json.put(ok, "submitted", submit);
        if (info != null && info.packageName != null) {
            Json.put(ok, "package", info.packageName);
        }
        return ok;
    }

    private static void clearExistingText(InputConnection ic) {
        try {
            ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
            if (et != null && et.text != null) {
                int len = et.text.length();
                if (len > 0) {
                    ic.setSelection(0, len);
                    ic.commitText("", 1);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            CharSequence before = ic.getTextBeforeCursor(4096, 0);
            CharSequence after = ic.getTextAfterCursor(4096, 0);
            int beforeLen = before != null ? before.length() : 0;
            int afterLen = after != null ? after.length() : 0;
            if (beforeLen > 0 || afterLen > 0) {
                ic.deleteSurroundingText(beforeLen, afterLen);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * IME 租约管理器：
     * - 协调 VscreenManager.imeSwitch / imeRestore（5-10s 租约，默认 8s）。
     * - 本地守护定时器 + onDestroy + 未捕获异常钩子确保异常退出时快速切回原输入法。
     */
    public static final class ImeLeaseManager {

        public static final long MIN_LEASE_MS = 5000L;
        public static final long MAX_LEASE_MS = 10000L;
        public static final long DEFAULT_LEASE_MS = 8000L;

        private static final Object LEASE_LOCK = new Object();
        private static final ScheduledExecutorService TIMER =
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "droidhand-ime-lease");
                    t.setDaemon(true);
                    return t;
                });
        private static final AtomicBoolean HOOK_INSTALLED = new AtomicBoolean(false);

        private static volatile boolean leaseActive = false;
        private static volatile long leaseDeadlineMs = 0L;
        private static volatile Context appContext;
        private static ScheduledFuture<?> pendingExpireTask;

        private ImeLeaseManager() {
        }

        public static long clampLeaseMs(long leaseMs) {
            if (leaseMs <= 0L) {
                return DEFAULT_LEASE_MS;
            }
            if (leaseMs < MIN_LEASE_MS) {
                return MIN_LEASE_MS;
            }
            if (leaseMs > MAX_LEASE_MS) {
                return MAX_LEASE_MS;
            }
            return leaseMs;
        }

        public static void installExceptionHook(Context ctx) {
            if (ctx != null) {
                appContext = ctx.getApplicationContext();
            }
            if (!HOOK_INSTALLED.compareAndSet(false, true)) {
                return;
            }
            final Thread.UncaughtExceptionHandler previous =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                try {
                    final Context c = appContext;
                    if (c != null && (leaseActive || isSelectedAsDefault(c))) {
                        Thread restoreThread = new Thread(() -> {
                            try {
                                VscreenManager.imeRestore(c);
                            } catch (Throwable ignored) {
                            }
                        }, "droidhand-ime-crash-restore");
                        restoreThread.setDaemon(true);
                        restoreThread.start();
                        restoreThread.join(800L);
                    }
                } catch (Throwable ignored) {
                } finally {
                    leaseActive = false;
                    leaseDeadlineMs = 0L;
                    if (previous != null) {
                        previous.uncaughtException(thread, throwable);
                    }
                }
            });
        }

        public static JSONObject acquireLease(Context ctx, long requestedLeaseMs) {
            if (ctx == null) {
                return Json.error("missing_context");
            }
            final Context app = ctx.getApplicationContext();
            installExceptionHook(app);
            long leaseMs = clampLeaseMs(requestedLeaseMs);

            JSONObject switchResp;
            try {
                switchResp = VscreenManager.imeSwitch(app, leaseMs);
            } catch (Throwable t) {
                JSONObject err = Json.error("ime_switch_failed");
                Json.put(err, "detail", t.getMessage());
                return err;
            }
            if (switchResp == null || !switchResp.optBoolean("ok", false)) {
                return switchResp != null ? switchResp : Json.error("ime_switch_failed");
            }

            synchronized (LEASE_LOCK) {
                appContext = app;
                leaseActive = true;
                leaseDeadlineMs = SystemClock.elapsedRealtime() + leaseMs;
                if (pendingExpireTask != null) {
                    pendingExpireTask.cancel(false);
                }
                pendingExpireTask = TIMER.schedule(() -> {
                    boolean shouldRestore;
                    synchronized (LEASE_LOCK) {
                        shouldRestore = leaseActive
                                && SystemClock.elapsedRealtime() >= leaseDeadlineMs;
                        if (shouldRestore) {
                            leaseActive = false;
                            leaseDeadlineMs = 0L;
                            pendingExpireTask = null;
                        }
                    }
                    if (shouldRestore) {
                        try {
                            VscreenManager.imeRestore(app);
                        } catch (Throwable ignored) {
                        }
                    }
                }, leaseMs + 250L, TimeUnit.MILLISECONDS);
            }
            return switchResp;
        }

        public static JSONObject releaseLease(Context ctx) {
            Context app = ctx != null ? ctx.getApplicationContext() : appContext;
            synchronized (LEASE_LOCK) {
                leaseActive = false;
                leaseDeadlineMs = 0L;
                if (pendingExpireTask != null) {
                    pendingExpireTask.cancel(false);
                    pendingExpireTask = null;
                }
            }
            if (app == null) {
                return Json.error("missing_context");
            }
            try {
                JSONObject res = VscreenManager.imeRestore(app);
                return res != null ? res : Json.ok();
            } catch (Throwable t) {
                JSONObject err = Json.error("ime_restore_failed");
                Json.put(err, "detail", t.getMessage());
                return err;
            }
        }

        static void restoreFastOnDestroy(Context ctx) {
            final Context app = ctx != null ? ctx.getApplicationContext() : appContext;
            boolean shouldRestore;
            synchronized (LEASE_LOCK) {
                shouldRestore = leaseActive || (app != null && isSelectedAsDefault(app));
                leaseActive = false;
                leaseDeadlineMs = 0L;
                if (pendingExpireTask != null) {
                    pendingExpireTask.cancel(false);
                    pendingExpireTask = null;
                }
            }
            if (!shouldRestore || app == null) {
                return;
            }
            try {
                TIMER.execute(() -> {
                    try {
                        VscreenManager.imeRestore(app);
                    } catch (Throwable ignored) {
                    }
                });
            } catch (Throwable ignored) {
            }
        }

        public static JSONObject getStatus(Context ctx) {
            JSONObject out = Json.ok();
            boolean connected = isConnected();
            boolean enabled = isEnabledInSettings(ctx);
            boolean selected = isSelectedAsDefault(ctx);
            long remaining = 0L;
            boolean active;
            synchronized (LEASE_LOCK) {
                active = leaseActive;
                if (active) {
                    remaining = Math.max(0L, leaseDeadlineMs - SystemClock.elapsedRealtime());
                    if (remaining == 0L) {
                        active = false;
                    }
                }
            }
            Json.put(out, "connected", connected);
            Json.put(out, "enabled", enabled);
            Json.put(out, "selected", selected);
            Json.put(out, "ime_id", componentId(ctx));
            Json.put(out, "lease_active", active);
            Json.put(out, "lease_remaining_ms", remaining);
            return out;
        }
    }
}
