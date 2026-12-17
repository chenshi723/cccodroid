package com.local.droidhand;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 输入与手势控制器：
 * - 全局 GESTURE_LOCK 串行化全部 dispatchGesture；
 * - 专用 HandlerThread 回调 + CountDownLatch 同步等待 onCompleted/onCancelled；
 * - 支持 28ms 主屏点击、双指 pinch、hold+缓动+dwell 拖拽（continueStroke）、Bezier 曲线滑动；
 * - 屏幕与窗口边界交集裁切，拦截完全离屏或越界坐标；
 * - 单遍即时回收的 findEditableAt / findFirstEditable、ACTION_IME_ENTER 提交与安全剪贴板兜底。
 */
final class InputController {

    private static final String TAG = "DroidHand";
    private static final Object GESTURE_LOCK = new Object();
    private static final long GESTURE_CALLBACK_SLACK_MS = 3000L;
    private static final int ACTION_IME_ENTER_ID = 16908372;
    private static final int TAP_DURATION_MS = 28;
    private static final int LONG_PRESS_DURATION_MS = 650;

    private final Object threadLock = new Object();
    private HandlerThread gestureThread;
    private Handler gestureHandler;

    InputController() {
    }

    private Handler getGestureHandler() {
        synchronized (threadLock) {
            if (gestureThread == null || !gestureThread.isAlive()) {
                gestureThread = new HandlerThread("droidhand-gesture-cb");
                gestureThread.setDaemon(true);
                gestureThread.start();
                gestureHandler = new Handler(gestureThread.getLooper());
            }
            return gestureHandler;
        }
    }

    private static Handler ensureMainHandler(Handler mainHandler) {
        return mainHandler != null ? mainHandler : new Handler(Looper.getMainLooper());
    }

    void shutdown() {
        synchronized (threadLock) {
            if (gestureThread != null) {
                try {
                    gestureThread.quitSafely();
                } catch (Throwable ignored) {
                }
                gestureThread = null;
                gestureHandler = null;
            }
        }
    }

    static Rect clipToScreenAndWindow(Rect rect, Rect windowBounds, int screenW, int screenH) {
        if (rect == null || rect.right <= rect.left || rect.bottom <= rect.top) {
            return null;
        }
        if (screenW <= 0 || screenH <= 0) {
            return null;
        }
        Rect clip = new Rect(0, 0, screenW, screenH);
        if (windowBounds != null && windowBounds.width() > 0 && windowBounds.height() > 0) {
            if (!clip.intersect(windowBounds)) {
                return null;
            }
        }
        Rect out = new Rect(rect);
        if (!out.intersect(clip)) {
            return null;
        }
        if (out.width() <= 0 || out.height() <= 0) {
            return null;
        }
        return out;
    }

    static int clampX(int x, int screenW) {
        return Math.max(0, Math.min(x, Math.max(0, screenW - 1)));
    }

    static int clampY(int y, int screenH) {
        return Math.max(0, Math.min(y, Math.max(0, screenH - 1)));
    }

    private static float clampCoord(float val, int maxDim) {
        if (maxDim <= 0) {
            return Math.max(0f, val);
        }
        return Math.max(0f, Math.min(val, Math.max(0f, maxDim - 1f)));
    }

    String dispatchGestureSync(AccessibilityService service, Handler mainHandler,
                               GestureDescription gesture, long durationMs) {
        if (service == null || gesture == null) {
            return "gesture_rejected";
        }
        synchronized (GESTURE_LOCK) {
            return dispatchSingleGestureLocked(service, ensureMainHandler(mainHandler),
                    gesture, durationMs);
        }
    }

    private String dispatchSingleGestureLocked(AccessibilityService service, Handler mainHandler,
                                               GestureDescription gesture, long durationMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean completed = new AtomicBoolean(false);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final Handler cbHandler = getGestureHandler();

        final AccessibilityService.GestureResultCallback callback =
                new AccessibilityService.GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gestureDescription) {
                        completed.set(true);
                        latch.countDown();
                    }

                    @Override
                    public void onCancelled(GestureDescription gestureDescription) {
                        cancelled.set(true);
                        latch.countDown();
                    }
                };

        boolean dispatched;
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                dispatched = service.dispatchGesture(gesture, callback, cbHandler);
            } else {
                FutureTask<Boolean> submitTask = new FutureTask<>(
                        () -> service.dispatchGesture(gesture, callback, cbHandler));
                mainHandler.post(submitTask);
                Boolean accepted = submitTask.get(2000L, TimeUnit.MILLISECONDS);
                dispatched = Boolean.TRUE.equals(accepted);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "gesture_interrupted";
        } catch (Throwable t) {
            Log.w(TAG, "dispatchGesture failed", t);
            return "gesture_rejected";
        }

        if (!dispatched) {
            return "gesture_rejected";
        }

        long waitMs = Math.max(100L, durationMs) + GESTURE_CALLBACK_SLACK_MS;
        try {
            if (!latch.await(waitMs, TimeUnit.MILLISECONDS)) {
                return "gesture_timeout";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "gesture_interrupted";
        }

        if (completed.get()) {
            return null;
        }
        return cancelled.get() ? "gesture_cancelled" : "gesture_cancelled";
    }

    JSONObject tap(AccessibilityService service, Handler mainHandler, int x, int y,
                   boolean longPress, int screenW, int screenH) throws JSONException {
        if (x < 0 || y < 0 || x >= screenW || y >= screenH) {
            JSONObject error = Json.error("out_of_screen_bounds");
            error.put("x", x);
            error.put("y", y);
            error.put("screen", new JSONArray().put(screenW).put(screenH));
            return error;
        }
        int duration = longPress ? LONG_PRESS_DURATION_MS : TAP_DURATION_MS;
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, duration);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        String failure = dispatchGestureSync(service, mainHandler, gesture, duration);
        JSONObject result = failure == null ? Json.ok() : Json.error(failure);
        result.put("action", longPress ? "long_press" : "tap");
        result.put("x", x);
        result.put("y", y);
        result.put("duration", duration);
        return result;
    }

    JSONObject swipe(AccessibilityService service, Handler mainHandler, int x1, int y1,
                     int x2, int y2, int durationMs, int screenW, int screenH)
            throws JSONException {
        return swipe(service, mainHandler, x1, y1, x2, y2, durationMs, 0f, false, 0f, 0f,
                screenW, screenH);
    }

    JSONObject swipe(AccessibilityService service, Handler mainHandler, int x1, int y1,
                     int x2, int y2, int durationMs, float curve, int screenW, int screenH)
            throws JSONException {
        return swipe(service, mainHandler, x1, y1, x2, y2, durationMs, curve, false, 0f, 0f,
                screenW, screenH);
    }

    JSONObject swipe(AccessibilityService service, Handler mainHandler, int x1, int y1,
                     int x2, int y2, int durationMs, float curve, boolean hasCtrlPt,
                     float ctrlX, float ctrlY, int screenW, int screenH) throws JSONException {
        if (x1 == x2 && y1 == y2) {
            return Json.error("zero_length_swipe");
        }
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0
                || x1 >= screenW || y1 >= screenH || x2 >= screenW || y2 >= screenH) {
            JSONObject error = Json.error("out_of_screen_bounds");
            error.put("screen", new JSONArray().put(screenW).put(screenH));
            return error;
        }
        int duration = Math.max(50, Math.min(durationMs <= 0 ? 300 : durationMs, 3000));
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

        Path path = new Path();
        path.moveTo(x1, y1);
        if (curved) {
            cx = clampCoord(cx, screenW);
            cy = clampCoord(cy, screenH);
            path.quadTo(cx, cy, x2, y2);
        } else {
            path.lineTo(x2, y2);
        }
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, duration);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        String failure = dispatchGestureSync(service, mainHandler, gesture, duration);
        JSONObject result = failure == null ? Json.ok() : Json.error(failure);
        result.put("duration", duration);
        if (curved) {
            result.put("curved", true);
        }
        return result;
    }

    JSONObject pinch(AccessibilityService service, int cx, int cy,
                     int startDist, int endDist, float angleDeg, long durationMs)
            throws JSONException {
        int[] screen = service != null
                ? WindowCollector.screenSize(service, 0) : new int[]{0, 0};
        return pinch(service, ensureMainHandler(null), cx, cy, startDist, endDist, angleDeg,
                durationMs, screen[0], screen[1]);
    }

    JSONObject pinch(AccessibilityService service, Handler mainHandler, int cx, int cy,
                     int startDist, int endDist, float angleDeg, long durationMs,
                     int screenW, int screenH) throws JSONException {
        if (screenW > 0 && screenH > 0
                && (cx < 0 || cy < 0 || cx >= screenW || cy >= screenH)) {
            JSONObject error = Json.error("out_of_screen_bounds");
            error.put("cx", cx);
            error.put("cy", cy);
            error.put("screen", new JSONArray().put(screenW).put(screenH));
            return error;
        }
        float sDist = Math.max(4f, startDist);
        float eDist = Math.max(4f, endDist);
        long duration = Math.max(80L, Math.min(durationMs <= 0L ? 300L : durationMs, 3000L));

        double rad = Math.toRadians(angleDeg);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);
        float hs = sDist * 0.5f;
        float he = eDist * 0.5f;

        float x0s = clampCoord(cx - hs * cos, screenW);
        float y0s = clampCoord(cy - hs * sin, screenH);
        float x0e = clampCoord(cx - he * cos, screenW);
        float y0e = clampCoord(cy - he * sin, screenH);

        float x1s = clampCoord(cx + hs * cos, screenW);
        float y1s = clampCoord(cy + hs * sin, screenH);
        float x1e = clampCoord(cx + he * cos, screenW);
        float y1e = clampCoord(cy + he * sin, screenH);

        Path p0 = new Path();
        p0.moveTo(x0s, y0s);
        p0.lineTo(x0e, y0e);

        Path p1 = new Path();
        p1.moveTo(x1s, y1s);
        p1.lineTo(x1e, y1e);

        GestureDescription.StrokeDescription s0 =
                new GestureDescription.StrokeDescription(p0, 0, duration);
        GestureDescription.StrokeDescription s1 =
                new GestureDescription.StrokeDescription(p1, 0, duration);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(s0)
                .addStroke(s1)
                .build();

        String failure = dispatchGestureSync(service, mainHandler, gesture, duration);
        JSONObject result = failure == null ? Json.ok() : Json.error(failure);
        result.put("action", "pinch");
        result.put("cx", cx);
        result.put("cy", cy);
        result.put("start_dist", Math.round(sDist));
        result.put("end_dist", Math.round(eDist));
        result.put("duration", duration);
        return result;
    }

    JSONObject drag(AccessibilityService service, int x1, int y1, int x2, int y2,
                    long holdStartMs, long dwellEndMs, long durationMs) throws JSONException {
        int[] screen = service != null
                ? WindowCollector.screenSize(service, 0) : new int[]{0, 0};
        return drag(service, ensureMainHandler(null), x1, y1, x2, y2,
                holdStartMs, dwellEndMs, durationMs, screen[0], screen[1]);
    }

    JSONObject drag(AccessibilityService service, Handler mainHandler, int x1, int y1,
                    int x2, int y2, long holdStartMs, long dwellEndMs, long durationMs,
                    int screenW, int screenH) throws JSONException {
        if (screenW > 0 && screenH > 0
                && (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0
                        || x1 >= screenW || y1 >= screenH || x2 >= screenW || y2 >= screenH)) {
            JSONObject error = Json.error("out_of_screen_bounds");
            error.put("screen", new JSONArray().put(screenW).put(screenH));
            return error;
        }
        if (service == null) {
            return Json.error("gesture_rejected");
        }
        long hold = Math.max(50L, Math.min(holdStartMs <= 0L ? 300L : holdStartMs, 2000L));
        long dwell = Math.max(0L, Math.min(dwellEndMs < 0L ? 150L : dwellEndMs, 2000L));
        long moveDur = Math.max(80L, Math.min(durationMs <= 0L ? 500L : durationMs, 3000L));
        Handler mh = ensureMainHandler(mainHandler);

        String failure;
        synchronized (GESTURE_LOCK) {
            // 1. 按住起点（willContinue = true 保持触控不抬起）
            Path holdPath = new Path();
            holdPath.moveTo(x1, y1);
            GestureDescription.StrokeDescription holdStroke =
                    new GestureDescription.StrokeDescription(holdPath, 0, hold, true);
            GestureDescription holdGesture =
                    new GestureDescription.Builder().addStroke(holdStroke).build();
            failure = dispatchSingleGestureLocked(service, mh, holdGesture, hold);

            if (failure == null) {
                // 2. smoothstep 缓入缓出平滑移动到终点
                Path movePath = new Path();
                movePath.moveTo(x1, y1);
                int steps = 16;
                for (int i = 1; i <= steps; i++) {
                    float t = i / (float) steps;
                    float eased = t * t * (3f - 2f * t);
                    float mx = x1 + (x2 - x1) * eased;
                    float my = y1 + (y2 - y1) * eased;
                    movePath.lineTo(mx, my);
                }
                boolean hasDwell = dwell > 0L;
                GestureDescription.StrokeDescription moveStroke =
                        holdStroke.continueStroke(movePath, 0, moveDur, hasDwell);
                GestureDescription moveGesture =
                        new GestureDescription.Builder().addStroke(moveStroke).build();
                failure = dispatchSingleGestureLocked(service, mh, moveGesture, moveDur);

                if (failure == null && hasDwell) {
                    // 3. 终点停顿消除惯性后抬手
                    Path dwellPath = new Path();
                    dwellPath.moveTo(x2, y2);
                    GestureDescription.StrokeDescription dwellStroke =
                            moveStroke.continueStroke(dwellPath, 0, dwell, false);
                    GestureDescription dwellGesture =
                            new GestureDescription.Builder().addStroke(dwellStroke).build();
                    failure = dispatchSingleGestureLocked(service, mh, dwellGesture, dwell);
                }
            }
        }

        JSONObject result = failure == null ? Json.ok() : Json.error(failure);
        result.put("action", "drag");
        result.put("hold_start", hold);
        result.put("dwell_end", dwell);
        result.put("duration", moveDur);
        return result;
    }

    static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo node, boolean longPress) {
        if (node == null) {
            return null;
        }
        List<AccessibilityNodeInfo> chain = new ArrayList<>();
        AccessibilityNodeInfo current = node;
        AccessibilityNodeInfo found = null;
        try {
            for (int i = 0; i < 6; i++) {
                AccessibilityNodeInfo parent = current.getParent();
                if (parent == null) {
                    break;
                }
                chain.add(parent);
                if (longPress ? parent.isLongClickable() : parent.isClickable()) {
                    found = parent;
                    break;
                }
                current = parent;
            }
        } catch (Throwable ignored) {
        }
        for (AccessibilityNodeInfo item : chain) {
            if (item != found) {
                WindowCollector.safeRecycle(item);
            }
        }
        return found;
    }

    static boolean isPasswordAt(List<WindowCollector.WindowEntry> included, int x, int y,
                                TraversalGuard guard) {
        if (included == null || x < 0 || y < 0) {
            return false;
        }
        for (WindowCollector.WindowEntry entry : included) {
            if (entry == null || entry.root == null) {
                continue;
            }
            if (entry.bounds.width() > 0 && entry.bounds.height() > 0
                    && !entry.bounds.contains(x, y)) {
                continue;
            }
            if (containsPasswordAt(entry.root, x, y, guard, 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsPasswordAt(AccessibilityNodeInfo node, int x, int y,
                                              TraversalGuard guard, int depth) {
        if (node == null) {
            return false;
        }
        if (guard != null && !guard.checkAndEnter(depth)) {
            return false;
        }
        Rect bounds = new Rect();
        try {
            node.getBoundsInScreen(bounds);
        } catch (Throwable ignored) {
            return false;
        }
        if (!bounds.contains(x, y)) {
            return false;
        }
        try {
            if (node.isPassword()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        int children;
        try {
            children = node.getChildCount();
        } catch (Throwable ignored) {
            return false;
        }
        for (int i = 0; i < children; i++) {
            if (guard != null) {
                guard.throwIfCancelled();
            }
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null && containsPasswordAt(child, x, y, guard, depth + 1)) {
                    return true;
                }
            } catch (TraversalGuard.TraversalAbortedException abort) {
                throw abort;
            } catch (Throwable ignored) {
            } finally {
                WindowCollector.safeRecycle(child);
            }
        }
        return false;
    }

    static final class EditableSearchResult {
        AccessibilityNodeInfo visibleCandidate;
        AccessibilityNodeInfo fallbackCandidate;
        int visibleWindowId = -1;
        String visiblePackage = "";
        int fallbackWindowId = -1;
        String fallbackPackage = "";

        AccessibilityNodeInfo best() {
            return visibleCandidate != null ? visibleCandidate : fallbackCandidate;
        }

        int bestWindowId() {
            return visibleCandidate != null ? visibleWindowId : fallbackWindowId;
        }

        String bestPackage() {
            return visibleCandidate != null ? visiblePackage : fallbackPackage;
        }

        void recycleUnused(AccessibilityNodeInfo chosen) {
            if (visibleCandidate != null && visibleCandidate != chosen) {
                WindowCollector.safeRecycle(visibleCandidate);
                visibleCandidate = null;
            }
            if (fallbackCandidate != null && fallbackCandidate != chosen) {
                WindowCollector.safeRecycle(fallbackCandidate);
                fallbackCandidate = null;
            }
        }

        void recycleAll() {
            recycleUnused(null);
        }
    }

    /** 单遍定位 (x, y) 处的输入框，最多保留 visible + fallback 两个候选，其余节点即时回收。 */
    static void findEditableAt(AccessibilityNodeInfo node, int x, int y, int windowId, String pkg,
                               EditableSearchResult out, TraversalGuard guard, int depth) {
        if (node == null || out.visibleCandidate != null) {
            return;
        }
        if (guard != null && !guard.checkAndEnter(depth)) {
            return;
        }
        Rect bounds = new Rect();
        try {
            node.getBoundsInScreen(bounds);
        } catch (Throwable ignored) {
            return;
        }
        if (!bounds.contains(x, y)) {
            return;
        }
        boolean editable = false;
        boolean enabled = false;
        boolean visible = false;
        try {
            editable = node.isEditable();
            enabled = node.isEnabled();
            visible = node.isVisibleToUser();
        } catch (Throwable ignored) {
        }
        if (editable && enabled) {
            AccessibilityNodeInfo owned = depth == 0 ? AccessibilityNodeInfo.obtain(node) : node;
            if (owned != null) {
                if (visible) {
                    out.visibleCandidate = owned;
                    out.visibleWindowId = windowId;
                    out.visiblePackage = pkg;
                    return;
                } else if (out.fallbackCandidate == null) {
                    out.fallbackCandidate = owned;
                    out.fallbackWindowId = windowId;
                    out.fallbackPackage = pkg;
                } else if (depth == 0) {
                    WindowCollector.safeRecycle(owned);
                }
            }
        }
        int children;
        try {
            children = node.getChildCount();
        } catch (Throwable ignored) {
            return;
        }
        for (int i = 0; i < children && out.visibleCandidate == null; i++) {
            if (guard != null) {
                guard.throwIfCancelled();
            }
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    findEditableAt(child, x, y, windowId, pkg, out, guard, depth + 1);
                }
            } catch (TraversalGuard.TraversalAbortedException abort) {
                throw abort;
            } catch (Throwable ignored) {
            } finally {
                if (child != null && child != out.visibleCandidate
                        && child != out.fallbackCandidate) {
                    WindowCollector.safeRecycle(child);
                }
            }
        }
    }

    /** 单遍查找首个非密码输入框，最多保留 visible + fallback 两个候选，其余节点即时回收。 */
    static void findFirstEditable(AccessibilityNodeInfo node, int windowId, String pkg,
                                  EditableSearchResult out, TraversalGuard guard, int depth) {
        if (node == null || out.visibleCandidate != null) {
            return;
        }
        if (guard != null && !guard.checkAndEnter(depth)) {
            return;
        }
        try {
            if (node.isPassword()) {
                return;
            }
        } catch (Throwable ignored) {
        }
        boolean editable = false;
        boolean enabled = false;
        boolean visible = false;
        try {
            editable = node.isEditable();
            enabled = node.isEnabled();
            visible = node.isVisibleToUser();
        } catch (Throwable ignored) {
        }
        if (editable && enabled) {
            AccessibilityNodeInfo owned = depth == 0 ? AccessibilityNodeInfo.obtain(node) : node;
            if (owned != null) {
                if (visible) {
                    out.visibleCandidate = owned;
                    out.visibleWindowId = windowId;
                    out.visiblePackage = pkg;
                    return;
                } else if (out.fallbackCandidate == null) {
                    out.fallbackCandidate = owned;
                    out.fallbackWindowId = windowId;
                    out.fallbackPackage = pkg;
                } else if (depth == 0) {
                    WindowCollector.safeRecycle(owned);
                }
            }
        }
        int children;
        try {
            children = node.getChildCount();
        } catch (Throwable ignored) {
            return;
        }
        for (int i = 0; i < children && out.visibleCandidate == null; i++) {
            if (guard != null) {
                guard.throwIfCancelled();
            }
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    findFirstEditable(child, windowId, pkg, out, guard, depth + 1);
                }
            } catch (TraversalGuard.TraversalAbortedException abort) {
                throw abort;
            } catch (Throwable ignored) {
            } finally {
                if (child != null && child != out.visibleCandidate
                        && child != out.fallbackCandidate) {
                    WindowCollector.safeRecycle(child);
                }
            }
        }
    }

    static boolean performImeEnter(AccessibilityNodeInfo target) {
        if (target == null) {
            return false;
        }
        try {
            int actionId = Build.VERSION.SDK_INT >= 30
                    ? AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId()
                    : ACTION_IME_ENTER_ID;
            return target.performAction(actionId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean focusEditableInSnapshot(WindowCollector.Snapshot snapshot, int px, int py,
                                           TraversalGuard guard) {
        if (snapshot == null) {
            return false;
        }
        List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
        if (included.isEmpty()) {
            return false;
        }
        AccessibilityNodeInfo target = null;
        EditableSearchResult search = new EditableSearchResult();
        try {
            if (px >= 0 && py >= 0) {
                for (WindowCollector.WindowEntry entry : included) {
                    findEditableAt(entry.root, px, py, entry.id, entry.packageName,
                            search, guard, 0);
                    if (search.visibleCandidate != null) {
                        break;
                    }
                }
                target = search.best();
                if (target != null) {
                    search.recycleUnused(target);
                }
            }
            if (target == null) {
                search.recycleAll();
                for (WindowCollector.WindowEntry entry : included) {
                    findFirstEditable(entry.root, entry.id, entry.packageName, search, guard, 0);
                    if (search.visibleCandidate != null) {
                        break;
                    }
                }
                target = search.best();
                if (target != null) {
                    search.recycleUnused(target);
                }
            }
            if (target == null || target.isPassword() || !target.isEnabled()) {
                return false;
            }
            boolean ok = target.isFocused()
                    || target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            if (!ok && target.isClickable()) {
                ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            return ok;
        } catch (Throwable ignored) {
            return false;
        } finally {
            search.recycleAll();
            WindowCollector.safeRecycle(target);
        }
    }

    JSONObject setTextInSnapshot(AccessibilityService service, Handler mainHandler,
                                 WindowCollector.Snapshot snapshot, String value,
                                 int px, int py, String packageFilter, int display,
                                 TraversalGuard guard) throws JSONException {
        return setTextInSnapshot(service, mainHandler, snapshot, value, px, py, packageFilter,
                display, false, false, false, true, guard);
    }

    JSONObject setTextInSnapshot(AccessibilityService service, Handler mainHandler,
                                 WindowCollector.Snapshot snapshot, String value,
                                 int px, int py, String packageFilter, int display,
                                 boolean clear, boolean submit, boolean restoreClipboard,
                                 boolean allowClipboardFallback, TraversalGuard guard)
            throws JSONException {
        List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
        JSONArray windows = WindowCollector.windowsJson(snapshot.entries);
        if (included.isEmpty()) {
            JSONObject error = Json.error(packageFilter.isEmpty()
                    ? "no_active_window" : "package_window_not_found");
            error.put("windows", windows);
            return error;
        }

        AccessibilityNodeInfo target = null;
        int targetWindow = -1;
        String targetPackage = "";

        EditableSearchResult search = new EditableSearchResult();
        try {
            if (px >= 0 && py >= 0) {
                for (WindowCollector.WindowEntry entry : included) {
                    findEditableAt(entry.root, px, py, entry.id, entry.packageName,
                            search, guard, 0);
                    if (search.visibleCandidate != null) {
                        break;
                    }
                }
                target = search.best();
                if (target != null) {
                    targetWindow = search.bestWindowId();
                    targetPackage = search.bestPackage();
                    search.recycleUnused(target);
                }
            }

            if (target == null) {
                search.recycleAll();
                for (WindowCollector.WindowEntry entry : included) {
                    AccessibilityNodeInfo focused = null;
                    try {
                        focused = entry.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                        if (focused != null && focused.isEditable() && focused.isEnabled()) {
                            boolean matchesPoint = true;
                            if (px >= 0 && py >= 0) {
                                Rect fb = new Rect();
                                focused.getBoundsInScreen(fb);
                                matchesPoint = fb.contains(px, py);
                            }
                            if (matchesPoint) {
                                target = focused;
                                targetWindow = entry.id;
                                targetPackage = entry.packageName;
                                focused = null;
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        WindowCollector.safeRecycle(focused);
                    }
                }
            }

            // 仅当未显式指定坐标时才兜底全窗口首个输入框；避免显式指向终端画布/自绘视图时错填到页面上其他 EditText。
            if (target == null && (px < 0 || py < 0)) {
                for (WindowCollector.WindowEntry entry : included) {
                    findFirstEditable(entry.root, entry.id, entry.packageName,
                            search, guard, 0);
                    if (search.visibleCandidate != null) {
                        break;
                    }
                }
                target = search.best();
                if (target != null) {
                    targetWindow = search.bestWindowId();
                    targetPackage = search.bestPackage();
                    search.recycleUnused(target);
                }
            }
        } catch (Throwable t) {
            search.recycleAll();
            WindowCollector.safeRecycle(target);
            if (t instanceof TraversalGuard.TraversalAbortedException) {
                throw (TraversalGuard.TraversalAbortedException) t;
            }
            if (t instanceof JSONException) {
                throw (JSONException) t;
            }
            throw new IllegalStateException("find_editable_failed", t);
        }

        try {
            if (target == null) {
                JSONObject error = Json.error("no_editable_field");
                if (px >= 0 && py >= 0) {
                    error.put("non_editable_target", true);
                    error.put("hint", "目标位置不是标准可编辑 EditText（如终端画布/自绘视图）；需走 DroidHand 隐形输入法或 VsCore 按键/粘贴通道");
                } else {
                    error.put("hint", "先点击输入框，或传 x/y 指定输入框位置");
                }
                error.put("display", display);
                error.put("windows", windows);
                return error;
            }
            if (target.isPassword()) {
                return Json.error("password_field_refused");
            }
            if (!target.isEnabled()) {
                return Json.error("field_disabled");
            }
            if (!target.isFocused()) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            }

            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    value);
            boolean accepted = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            String method = accepted ? "set_text" : "none";

            boolean clipboardClearScheduled = false;
            if (!accepted && allowClipboardFallback) {
                // 自绘输入框/部分 WebView 拒绝 ACTION_SET_TEXT 时，回退敏感剪贴板 + ACTION_PASTE。
                try {
                    ClipboardManager clipboard =
                            (ClipboardManager) service.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null && !ClipboardHelper.isTooLarge(value)) {
                        if (restoreClipboard) {
                            ClipboardHelper.Backup backup =
                                    ClipboardHelper.backupAndSetSensitive(clipboard, "DroidHand", value);
                            boolean pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                            if (pasted) {
                                accepted = true;
                                method = "paste";
                                clipboardClearScheduled = true;
                                ClipboardHelper.scheduleRestoreOrClear(
                                        mainHandler, clipboard, backup,
                                        ClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
                            } else {
                                ClipboardHelper.restoreOrClearIfUnchanged(clipboard, backup);
                            }
                        } else {
                            long seq = ClipboardHelper.setSensitiveClipboard(
                                    clipboard, "DroidHand", value);
                            boolean pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                            if (pasted) {
                                accepted = true;
                                method = "paste";
                                clipboardClearScheduled = true;
                                ClipboardHelper.scheduleClearIfUnchanged(
                                        mainHandler, clipboard, seq,
                                        ClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
                            } else {
                                ClipboardHelper.clearImmediately(clipboard);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "clipboard paste fallback failed", t);
                }
            }

            boolean submitted = false;
            String submitMethod = "";
            if (accepted && submit) {
                submitted = performImeEnter(target);
                if (submitted) {
                    submitMethod = "action_ime_enter";
                }
            }

            JSONObject result = accepted ? Json.ok() : Json.error("set_text_rejected");
            if (!accepted) {
                result.put("paste_attempted", allowClipboardFallback);
            }
            if (clipboardClearScheduled) {
                result.put("clipboard_clear_scheduled", true);
            }
            if (submit) {
                result.put("submitted", submitted);
                if (!submitMethod.isEmpty()) {
                    result.put("submit_method", submitMethod);
                }
            }
            result.put("method", method);
            result.put("chars", value.length());
            result.put("package", targetPackage);
            result.put("display", display);
            result.put("window", targetWindow);
            result.put("class", TreeWalker.simpleClass(target));
            String view = TreeWalker.viewId(target);
            if (!view.isEmpty()) {
                result.put("view", view);
            }
            Rect bounds = new Rect();
            target.getBoundsInScreen(bounds);
            result.put("center", new JSONArray().put(bounds.centerX()).put(bounds.centerY()));
            return result;
        } finally {
            WindowCollector.safeRecycle(target);
        }
    }

    private static boolean supportsAction(AccessibilityNodeInfo node, int actionId) {
        if (node == null) {
            return false;
        }
        try {
            List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
            if (actions != null) {
                for (AccessibilityNodeInfo.AccessibilityAction action : actions) {
                    if (action != null && action.getId() == actionId) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 针对非标准 EditText（如终端画布/自定义视图）的纯无障碍粘贴兜底：
     * 仅在当前输入焦点节点明确声明支持 ACTION_PASTE 且非密码框时，走敏感剪贴板备份/恢复粘贴。
     */
    JSONObject pasteFocusedNonEditableInSnapshot(AccessibilityService service, Handler mainHandler,
                                                 WindowCollector.Snapshot snapshot, String value,
                                                 int px, int py, int display, boolean submit,
                                                 boolean restoreClipboard) throws JSONException {
        if (snapshot == null || value == null || value.isEmpty()
                || ClipboardHelper.isTooLarge(value)) {
            return null;
        }
        List<WindowCollector.WindowEntry> included = snapshot.includedEntries();
        if (included.isEmpty()) {
            return null;
        }
        AccessibilityNodeInfo target = null;
        int targetWindow = -1;
        String targetPackage = "";
        try {
            for (WindowCollector.WindowEntry entry : included) {
                if (px >= 0 && py >= 0 && !entry.bounds.contains(px, py)) {
                    continue;
                }
                AccessibilityNodeInfo focused = null;
                try {
                    focused = entry.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    if (focused != null && focused.isEnabled() && !focused.isPassword()
                            && supportsAction(focused, AccessibilityNodeInfo.ACTION_PASTE)) {
                        target = focused;
                        targetWindow = entry.id;
                        targetPackage = entry.packageName;
                        focused = null;
                        break;
                    }
                } catch (Throwable ignored) {
                } finally {
                    WindowCollector.safeRecycle(focused);
                }
            }
            if (target == null) {
                return null;
            }
            ClipboardManager clipboard =
                    (ClipboardManager) service.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) {
                return null;
            }
            boolean pasted = false;
            if (restoreClipboard) {
                ClipboardHelper.Backup backup =
                        ClipboardHelper.backupAndSetSensitive(clipboard, "DroidHand", value);
                pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                if (pasted) {
                    ClipboardHelper.scheduleRestoreOrClear(
                            mainHandler, clipboard, backup,
                            ClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
                } else {
                    ClipboardHelper.restoreOrClearIfUnchanged(clipboard, backup);
                }
            } else {
                long seq = ClipboardHelper.setSensitiveClipboard(clipboard, "DroidHand", value);
                pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                if (pasted) {
                    ClipboardHelper.scheduleClearIfUnchanged(
                            mainHandler, clipboard, seq,
                            ClipboardHelper.DEFAULT_CLEAR_DELAY_MS);
                } else {
                    ClipboardHelper.clearImmediately(clipboard);
                }
            }
            if (!pasted) {
                return null;
            }
            boolean submitted = false;
            if (submit) {
                submitted = performImeEnter(target);
            }
            JSONObject res = Json.ok();
            res.put("method", "focused_paste");
            res.put("chars", value.length());
            res.put("package", targetPackage);
            res.put("display", display);
            res.put("window", targetWindow);
            res.put("class", TreeWalker.simpleClass(target));
            res.put("clipboard_clear_scheduled", true);
            if (submit) {
                res.put("submitted", submitted);
                if (submitted) {
                    res.put("submit_method", "action_ime_enter");
                }
            }
            return res;
        } catch (Throwable t) {
            Log.w(TAG, "focused non-editable paste fallback failed", t);
            return null;
        } finally {
            WindowCollector.safeRecycle(target);
        }
    }
}
