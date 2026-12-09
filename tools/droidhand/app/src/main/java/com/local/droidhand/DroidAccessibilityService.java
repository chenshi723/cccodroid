package com.local.droidhand;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DroidHand 的无障碍服务（V1.1）。
 *
 * <p>V1.1 重点解决微信/平板多窗口读不到内容的问题：
 * <ul>
 *   <li>使用 getWindows() 合并所有可见应用窗口，而不是只看 getRootInActiveWindow()。</li>
 *   <li>不再用 isVisibleToUser 丢弃节点；文字节点允许零面积（right>=left 且 bottom>=top）。</li>
 *   <li>可点击容器没有文字时，聚合子节点文字到 agg 字段，避免“外层可点、内层文字”结构丢失。</li>
 *   <li>默认过滤状态栏/输入法/自身与 cccodroid 浮窗；支持 package 指定与 raw 原始模式。</li>
 * </ul>
 */
public class DroidAccessibilityService extends AccessibilityService {

    private static final String TAG = "DroidHand";
    private static final String[] BLOCKED_WINDOW_PACKAGES = {
            "com.android.systemui", "cc.fork.v4"
    };

    private static volatile DroidAccessibilityService instance;
    private static volatile String lastEventPackage = "";
    private static volatile String lastEventClass = "";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService screenshotExecutor = Executors.newSingleThreadExecutor();
    private long lastBridgeAttempt;
    private static final long APP_CACHE_TTL_MS = 60000L;
    private volatile List<AppIndex.Entry> launchableCache;
    private volatile long launchableCacheAt;

    public static DroidAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isConnected() {
        return instance != null;
    }

    public static String lastPackageName() {
        return lastEventPackage;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        lastEventPackage = "";
        lastEventClass = "";
        applyAccessibilityFlags();
        maybeStartBridge(true);
        Log.i(TAG, "accessibility service connected (multi-window mode)");
    }

    /** 显式补全三个关键 Flag；XML 里也已声明，双保险。 */
    private void applyAccessibilityFlags() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) {
                return;
            }
            info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            setServiceInfo(info);
        } catch (Throwable t) {
            Log.w(TAG, "applyAccessibilityFlags failed", t);
        }
    }

    /**
     * 无障碍连上后自动拉起本地桥，解决重启后必须手动打开 DroidHand 的问题。
     * 若系统限制后台启动前台服务，会在后续窗口事件里重试（30 秒节流）。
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
            if (!HttpBridgeService.getLastError().isEmpty()) {
                // 上次绑定失败（例如端口被占），不要反复拉起通知，交给用户在主界面处理。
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
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence pkg = event.getPackageName();
            if (pkg != null && pkg.length() > 0) {
                lastEventPackage = pkg.toString();
            }
            CharSequence cls = event.getClassName();
            if (cls != null && cls.length() > 0) {
                lastEventClass = cls.toString();
            }
            // 后台启动前台服务若被系统拦过一次，用户切前台后这里会再试。
            maybeStartBridge(false);
        }
    }

    @Override
    public void onInterrupt() {
        // 无持续反馈。
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) {
            instance = null;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        screenshotExecutor.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // 主线程调度
    // ------------------------------------------------------------------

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

    private JSONArray screenSizeJson() {
        return screenSizeJson(0);
    }

    private JSONArray screenSizeJson(int displayId) {
        try {
            DisplayManager manager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (manager != null) {
                Display display = manager.getDisplay(
                        displayId > 0 ? displayId : Display.DEFAULT_DISPLAY);
                if (display != null) {
                    DisplayMetrics metrics = new DisplayMetrics();
                    display.getRealMetrics(metrics);
                    return new JSONArray().put(metrics.widthPixels).put(metrics.heightPixels);
                }
            }
        } catch (Throwable ignored) {
        }
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        return new JSONArray().put(metrics.widthPixels).put(metrics.heightPixels);
    }

    // ------------------------------------------------------------------
    // 窗口清单：getWindows() 合并 + 默认过滤
    // ------------------------------------------------------------------

    private static final class WindowEntry {
        final int id;
        final String packageName;
        final int type;
        final int layer;
        final boolean active;
        final boolean focused;
        final Rect bounds;
        final AccessibilityNodeInfo root;
        final String exclusion;
        final int displayId;

        WindowEntry(int id, String packageName, int type, int layer, boolean active,
                    boolean focused, Rect bounds, AccessibilityNodeInfo root, String exclusion,
                    int displayId) {
            this.id = id;
            this.packageName = packageName == null ? "" : packageName;
            this.type = type;
            this.layer = layer;
            this.active = active;
            this.focused = focused;
            this.bounds = new Rect(bounds);
            this.root = root;
            this.exclusion = exclusion;
            this.displayId = displayId;
        }

        boolean included() {
            return exclusion == null && root != null;
        }
    }

    private static final class NodeMatch {
        final AccessibilityNodeInfo node;
        final int windowId;
        final String packageName;

        NodeMatch(AccessibilityNodeInfo node, int windowId, String packageName) {
            this.node = node;
            this.windowId = windowId;
            this.packageName = packageName == null ? "" : packageName;
        }
    }

    private List<WindowEntry> collectWindowEntries(boolean raw, String packageFilter) {
        return collectWindowEntries(0, raw, packageFilter);
    }

    private List<WindowEntry> collectWindowEntries(int display, boolean raw,
                                                   String packageFilter) {
        List<WindowEntry> entries = new ArrayList<>();
        Set<Integer> seenIds = new HashSet<>();
        List<AccessibilityWindowInfo> windows = null;
        if (display > 0) {
            windows = windowsOnDisplay(display);
        } else {
            try {
                windows = getWindows();
            } catch (Throwable t) {
                Log.w(TAG, "getWindows failed", t);
            }
        }

        if (windows == null || windows.isEmpty()) {
            if (display > 0) {
                return entries;
            }
            AccessibilityNodeInfo root = null;
            try {
                root = getRootInActiveWindow();
            } catch (Throwable ignored) {
            }
            if (root == null) {
                return entries;
            }
            int id = root.getWindowId();
            Rect bounds = new Rect();
            root.getBoundsInScreen(bounds);
            String pkg = str(root.getPackageName());
            String reason = windowExclusionReason(raw, packageFilter,
                    AccessibilityWindowInfo.TYPE_APPLICATION, pkg, bounds, root);
            if (reason != null) {
                root.recycle();
                root = null;
            }
            entries.add(new WindowEntry(id, pkg, AccessibilityWindowInfo.TYPE_APPLICATION,
                    0, true, true, bounds, root, reason, 0));
            return entries;
        }

        for (AccessibilityWindowInfo window : windows) {
            if (window == null) {
                continue;
            }
            try {
                int id = window.getId();
                if (!seenIds.add(id)) {
                    continue;
                }
                int type = window.getType();
                int layer = window.getLayer();
                boolean active = window.isActive();
                boolean focused = window.isFocused();
                int windowDisplay = display;
                try {
                    windowDisplay = window.getDisplayId();
                } catch (Throwable ignored) {
                }
                // 主屏模式只接受 display 0 的窗口；raw 保留全部用于排查。
                if (display == 0 && !raw && windowDisplay != 0) {
                    continue;
                }
                Rect bounds = new Rect();
                window.getBoundsInScreen(bounds);

                AccessibilityNodeInfo root = null;
                String pkg = "";
                try {
                    root = window.getRoot();
                    if (root != null) {
                        pkg = str(root.getPackageName());
                    }
                } catch (Throwable t) {
                    root = null;
                }
                String reason = windowExclusionReason(raw, packageFilter, type, pkg, bounds, root);
                if (reason != null && root != null) {
                    root.recycle();
                    root = null;
                }
                entries.add(new WindowEntry(id, pkg, type, layer, active, focused,
                        bounds, root, reason, windowDisplay));
            } catch (Throwable t) {
                Log.w(TAG, "window snapshot failed", t);
            } finally {
                try {
                    window.recycle();
                } catch (Throwable ignored) {
                }
            }
        }

        Collections.sort(entries, (a, b) -> {
            if (a.layer != b.layer) {
                return Integer.compare(b.layer, a.layer);
            }
            if (a.focused != b.focused) {
                return a.focused ? -1 : 1;
            }
            if (a.active != b.active) {
                return a.active ? -1 : 1;
            }
            return Integer.compare(b.id, a.id);
        });
        return entries;
    }

    /** 取指定虚拟屏的窗口列表；其他显示的窗口对象在这里统一回收。 */
    private List<AccessibilityWindowInfo> windowsOnDisplay(int display) {
        SparseArray<List<AccessibilityWindowInfo>> all = null;
        try {
            all = getWindowsOnAllDisplays();
        } catch (Throwable t) {
            Log.w(TAG, "getWindowsOnAllDisplays failed", t);
        }
        if (all == null) {
            return null;
        }
        List<AccessibilityWindowInfo> result = null;
        for (int i = 0; i < all.size(); i++) {
            List<AccessibilityWindowInfo> list = all.valueAt(i);
            if (all.keyAt(i) == display) {
                result = list;
                continue;
            }
            if (list == null) {
                continue;
            }
            for (AccessibilityWindowInfo window : list) {
                if (window != null) {
                    try {
                        window.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return result;
    }

    private String windowExclusionReason(boolean raw, String packageFilter, int type,
                                         String pkg, Rect bounds, AccessibilityNodeInfo root) {
        if (root == null) {
            return "root_unavailable";
        }
        if (raw) {
            return null;
        }
        if (packageFilter != null && !packageFilter.isEmpty()) {
            return packageFilter.equals(pkg) ? null : "package_filter_mismatch";
        }
        boolean ordered = bounds.right >= bounds.left && bounds.bottom >= bounds.top;
        if (!ordered || bounds.width() <= 0 || bounds.height() <= 0) {
            return "empty_bounds";
        }
        if (type != AccessibilityWindowInfo.TYPE_APPLICATION) {
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                return "input_method";
            }
            if (type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                return "system_window";
            }
            return "window_type_" + type;
        }
        if (pkg.isEmpty()) {
            return "empty_package";
        }
        if (pkg.equals(getPackageName())) {
            return "own_package";
        }
        for (String blocked : BLOCKED_WINDOW_PACKAGES) {
            if (blocked.equals(pkg)) {
                return "blocked_package";
            }
        }
        return null;
    }

    private static List<WindowEntry> includedEntries(List<WindowEntry> entries) {
        List<WindowEntry> result = new ArrayList<>();
        for (WindowEntry entry : entries) {
            if (entry.included()) {
                result.add(entry);
            }
        }
        return result;
    }

    private static void recycleEntries(List<WindowEntry> entries) {
        for (WindowEntry entry : entries) {
            if (entry.root != null) {
                try {
                    entry.root.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String preferredPackage(List<WindowEntry> included) {
        for (WindowEntry entry : included) {
            if (entry.focused && !entry.packageName.isEmpty()) {
                return entry.packageName;
            }
        }
        for (WindowEntry entry : included) {
            if (entry.active && !entry.packageName.isEmpty()) {
                return entry.packageName;
            }
        }
        for (WindowEntry entry : included) {
            if (!entry.packageName.isEmpty()) {
                return entry.packageName;
            }
        }
        return "";
    }

    private static JSONArray packagesJson(List<WindowEntry> included) {
        Set<String> packages = new LinkedHashSet<>();
        for (WindowEntry entry : included) {
            if (!entry.packageName.isEmpty()) {
                packages.add(entry.packageName);
            }
        }
        JSONArray result = new JSONArray();
        for (String pkg : packages) {
            result.put(pkg);
        }
        return result;
    }

    private static JSONArray windowsJson(List<WindowEntry> entries) throws JSONException {
        JSONArray result = new JSONArray();
        for (WindowEntry entry : entries) {
            JSONObject item = new JSONObject();
            item.put("id", entry.id);
            item.put("package", entry.packageName);
            item.put("display", entry.displayId);
            item.put("type", windowTypeName(entry.type));
            item.put("layer", entry.layer);
            item.put("active", entry.active);
            item.put("focused", entry.focused);
            item.put("bounds", new JSONArray().put(entry.bounds.left).put(entry.bounds.top)
                    .put(entry.bounds.right).put(entry.bounds.bottom));
            item.put("included", entry.included());
            if (entry.exclusion != null) {
                item.put("reason", entry.exclusion);
            }
            result.put(item);
        }
        return result;
    }

    private static String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "application";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "input_method";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "accessibility_overlay";
            default:
                return "type_" + type;
        }
    }

    // ------------------------------------------------------------------
    // 读屏
    // ------------------------------------------------------------------

    /** 兼容旧调用：默认窗口过滤、非 raw。 */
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
        final int limit = requestedLimit <= 0 ? (raw ? 800 : 400)
                : Math.min(requestedLimit, raw ? 2000 : 1000);
        final int depth = requestedDepth <= 0 ? (raw ? 80 : 60)
                : Math.min(requestedDepth, 120);
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final boolean rawMode = raw;
        final int targetDisplay = Math.max(0, display);
        final boolean textOnlyMode = textOnly;
        return runOnMain(
                () -> dumpTreeOnMain(limit, depth, filter, rawMode, targetDisplay,
                        textOnlyMode), 10000);
    }

    private JSONObject dumpTreeOnMain(int limit, int depth, String packageFilter, boolean raw,
                                      int display, boolean textOnly)
            throws JSONException {
        List<WindowEntry> entries = collectWindowEntries(display, raw, packageFilter);
        try {
            List<WindowEntry> included = includedEntries(entries);
            JSONArray windows = windowsJson(entries);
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

            String topPackage = preferredPackage(included);
            boolean multi = included.size() > 1;
            JSONArray nodes = textOnly ? null : new JSONArray();
            int[] produced = new int[]{0};
            StringBuilder text = new StringBuilder();
            Set<String> seen = new HashSet<>();
            for (WindowEntry entry : included) {
                walkTree(entry.root, entry.id, entry.packageName, entry.bounds, nodes, produced,
                        text, 0, limit, depth, seen, raw, multi, textOnly);
                if (produced[0] >= limit) {
                    break;
                }
            }

            JSONObject result = Json.ok();
            result.put("package", topPackage);
            result.put("packages", packagesJson(included));
            result.put("activity", lastEventPackage.equals(topPackage) ? lastEventClass : "");
            result.put("display", display);
            result.put("screen", screenSizeJson(display));
            result.put("windowCount", included.size());
            result.put("multiWindow", multi);
            result.put("windows", windows);
            result.put("raw", raw);
            result.put("count", produced[0]);
            result.put("truncated", produced[0] >= limit);
            result.put("text_only", textOnly);
            if (!textOnly) {
                result.put("nodes", nodes);
            }
            result.put("text", text.toString());
            return result;
        } finally {
            recycleEntries(entries);
        }
    }

    private void walkTree(AccessibilityNodeInfo node, int windowId, String pkg, Rect windowBounds,
                          JSONArray nodes, int[] produced, StringBuilder text, int level, int limit,
                          int maxDepth, Set<String> seen, boolean raw, boolean multi,
                          boolean textOnly) throws JSONException {
        if (node == null || produced[0] >= limit || level > maxDepth) {
            return;
        }
        boolean password = node.isPassword();
        boolean clickable = node.isClickable();
        boolean editable = node.isEditable();
        boolean scrollable = node.isScrollable();
        boolean checkable = node.isCheckable();
        boolean checked = node.isChecked();
        boolean enabled = node.isEnabled();
        boolean visible = node.isVisibleToUser();

        String rawText = password ? "" : trim(node.getText(), 300);
        String desc = password ? "" : trim(node.getContentDescription(), 200);
        String label = password ? "[PASSWORD]" : (rawText.isEmpty() ? desc : rawText);

        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        boolean ordered = bounds.right >= bounds.left && bounds.bottom >= bounds.top;
        boolean hasArea = bounds.width() > 0 && bounds.height() > 0;
        boolean hasText = label.length() > 0;
        boolean actionable = clickable || editable || scrollable || checkable;

        // 不再用 isVisibleToUser 丢节点（微信里常有可见文字被标成 false），
        // 但也不把滚出窗口的离屏节点混进来：正常模式要求与窗口区域有交集。
        boolean onScreen;
        if (hasArea) {
            onScreen = Rect.intersects(bounds, windowBounds);
        } else {
            onScreen = windowBounds.contains(bounds.left, bounds.top);
        }

        // 微信常见的“外层可点、内层文字”：外层无文字时聚合子节点文字，避免信息丢失。
        String agg = "";
        if (!password && !hasText && actionable) {
            agg = aggregateChildText(node, 1, 100);
        }

        // 零面积但带文字的子节点是微信/自绘界面的关键信息，保留；
        // 零面积且无文字的纯容器（没有可点面积）在正常模式下略过。
        boolean report = raw || (ordered && onScreen && (hasText || (actionable && hasArea)));
        if (report) {
            int index = produced[0] + 1;
            String cls = simpleClass(node);
            String dedupe = windowId + "|" + label + "|" + agg + "|" + bounds.left + ","
                    + bounds.top + "," + bounds.right + "," + bounds.bottom + "|"
                    + clickable + "|" + editable + "|" + cls;
            if (raw || seen.add(dedupe)) {
                produced[0]++;
                if (!textOnly) {
                    JSONObject item = new JSONObject();
                    item.put("id", index);
                    if (raw || multi) {
                        item.put("window", windowId);
                    }
                    if (raw || multi) {
                        item.put("pkg", pkg);
                    }
                    if (!label.isEmpty()) {
                        item.put("text", label);
                    }
                    if (!desc.isEmpty()) {
                        item.put("desc", desc);
                    }
                    if (!agg.isEmpty()) {
                        item.put("agg", agg);
                    }
                    if (!cls.isEmpty()) {
                        item.put("class", cls);
                    }
                    String view = viewId(node);
                    if (!view.isEmpty()) {
                        item.put("view", view);
                    }
                    item.put("bounds", new JSONArray().put(bounds.left).put(bounds.top)
                            .put(bounds.right).put(bounds.bottom));
                    item.put("center", new JSONArray().put(bounds.centerX())
                            .put(bounds.centerY()));
                    if (raw) {
                        item.put("area", hasArea);
                        item.put("visible", visible);
                    } else if (!visible) {
                        item.put("visible", false);
                    }
                    if (clickable) {
                        item.put("clickable", true);
                    }
                    if (editable) {
                        item.put("editable", true);
                    }
                    if (scrollable) {
                        item.put("scrollable", true);
                    }
                    if (checkable) {
                        item.put("checkable", true);
                        item.put("checked", checked);
                    }
                    if (!enabled) {
                        item.put("enabled", false);
                    }
                    if (password) {
                        item.put("password", true);
                    }
                    JSONArray actions = actionNames(node);
                    if (actions.length() > 0) {
                        item.put("actions", actions);
                    }
                    nodes.put(item);
                }

                if (hasText || !agg.isEmpty() || actionable) {
                    appendTextLine(text, index, windowId, multi, label, agg, clickable, editable,
                            scrollable, enabled, bounds, hasArea, visible);
                }
            }
        }

        if (password) {
            return;
        }
        int children = node.getChildCount();
        for (int i = 0; i < children && produced[0] < limit; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    walkTree(child, windowId, pkg, windowBounds, nodes, produced, text, level + 1,
                            limit, maxDepth, seen, raw, multi, textOnly);
                }
            } finally {
                if (child != null) {
                    child.recycle();
                }
            }
        }
    }

    private static void appendTextLine(StringBuilder text, int index, int windowId, boolean multi,
                                       String label, String agg, boolean clickable, boolean editable,
                                       boolean scrollable, boolean enabled, Rect bounds,
                                       boolean hasArea, boolean visible) {
        text.append('[').append(index).append(']');
        if (multi) {
            text.append("[w").append(windowId).append(']');
        }
        if (!label.isEmpty()) {
            text.append(" \"").append(label.replace('\n', ' ').replace('"', '\'')).append('"');
        }
        if (!agg.isEmpty()) {
            text.append(" 子文本=\"").append(agg.replace('\n', ' ').replace('"', '\'')).append('"');
        }
        if (clickable) {
            text.append(" 可点击");
        }
        if (editable) {
            text.append(" 可输入");
        }
        if (scrollable) {
            text.append(" 可滚动");
        }
        if (!enabled) {
            text.append(" 已禁用");
        }
        if (!visible) {
            text.append(" 不可见");
        }
        if (!hasArea) {
            text.append(" 无面积");
        }
        text.append(" 中心=(").append(bounds.centerX()).append(',')
                .append(bounds.centerY()).append(')');
        text.append(" 区域=(").append(bounds.left).append(',').append(bounds.top)
                .append(',').append(bounds.right).append(',').append(bounds.bottom)
                .append(")\n");
    }

    private static String aggregateChildText(AccessibilityNodeInfo node, int maxDepth, int maxLen) {
        StringBuilder out = new StringBuilder();
        collectChildText(node, 0, maxDepth, maxLen, out);
        return out.toString().trim();
    }

    private static void collectChildText(AccessibilityNodeInfo node, int level, int maxDepth,
                                         int maxLen, StringBuilder out) {
        if (node == null || level > maxDepth || out.length() >= maxLen) {
            return;
        }
        int children = node.getChildCount();
        for (int i = 0; i < children && out.length() < maxLen; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child == null || child.isPassword()) {
                    continue;
                }
                String value = trim(child.getText(), 80);
                if (value.isEmpty()) {
                    value = trim(child.getContentDescription(), 80);
                }
                if (!value.isEmpty()) {
                    if (out.length() > 0) {
                        out.append(' ');
                    }
                    out.append(value);
                }
                collectChildText(child, level + 1, maxDepth, maxLen, out);
            } catch (Throwable ignored) {
            } finally {
                if (child != null) {
                    try {
                        child.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static String trim(CharSequence value, int max) {
        if (value == null) {
            return "";
        }
        String text = value.toString().trim();
        if (text.length() > max) {
            text = text.substring(0, max);
        }
        return text;
    }

    private static String str(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    private static String simpleClass(AccessibilityNodeInfo node) {
        try {
            CharSequence value = node.getClassName();
            if (value == null) {
                return "";
            }
            String cls = value.toString();
            int dot = cls.lastIndexOf('.');
            return dot >= 0 ? cls.substring(dot + 1) : cls;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String viewId(AccessibilityNodeInfo node) {
        try {
            String id = node.getViewIdResourceName();
            if (id == null) {
                return "";
            }
            int slash = id.indexOf('/');
            String value = slash >= 0 ? id.substring(slash + 1) : id;
            return value.length() > 120 ? value.substring(0, 120) : value;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static JSONArray actionNames(AccessibilityNodeInfo node) {
        JSONArray result = new JSONArray();
        try {
            List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
            if (actions == null) {
                return result;
            }
            for (AccessibilityNodeInfo.AccessibilityAction action : actions) {
                if (action == null) {
                    continue;
                }
                switch (action.getId()) {
                    case AccessibilityNodeInfo.ACTION_CLICK:
                        result.put("click");
                        break;
                    case AccessibilityNodeInfo.ACTION_LONG_CLICK:
                        result.put("long_click");
                        break;
                    case AccessibilityNodeInfo.ACTION_SCROLL_FORWARD:
                        result.put("scroll_forward");
                        break;
                    case AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD:
                        result.put("scroll_backward");
                        break;
                    case AccessibilityNodeInfo.ACTION_FOCUS:
                        result.put("focus");
                        break;
                    case AccessibilityNodeInfo.ACTION_SET_TEXT:
                        result.put("set_text");
                        break;
                    default:
                        break;
                }
            }
        } catch (Throwable ignored) {
        }
        return result;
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
        return runOnMain(
                () -> findOnMain(q, exactMatch, limit, filter, rawMode, targetDisplay), 10000);
    }

    private JSONObject findOnMain(String query, boolean exact, int limit, String packageFilter,
                                  boolean raw, int display) throws JSONException {
        List<WindowEntry> entries = collectWindowEntries(display, raw, packageFilter);
        List<NodeMatch> matches = new ArrayList<>();
        try {
            List<WindowEntry> included = includedEntries(entries);
            JSONArray windows = windowsJson(entries);
            if (included.isEmpty()) {
                JSONObject error = Json.error(packageFilter.isEmpty()
                        ? "no_active_window" : "package_window_not_found");
                error.put("windows", windows);
                return error;
            }
            for (WindowEntry entry : included) {
                collectFromRoot(entry.root, entry.id, entry.packageName, query, exact,
                        matches, limit);
                if (matches.size() >= limit) {
                    break;
                }
            }

            JSONArray items = new JSONArray();
            for (int i = 0; i < matches.size() && items.length() < limit; i++) {
                NodeMatch match = matches.get(i);
                AccessibilityNodeInfo node = match.node;
                boolean password = node.isPassword();
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                JSONObject item = new JSONObject();
                item.put("id", i + 1);
                item.put("window", match.windowId);
                item.put("package", match.packageName);
                String text = password ? "[PASSWORD]" : trim(node.getText(), 300);
                String desc = password ? "" : trim(node.getContentDescription(), 200);
                if (!text.isEmpty()) {
                    item.put("text", text);
                }
                if (!desc.isEmpty()) {
                    item.put("desc", desc);
                }
                String cls = simpleClass(node);
                if (!cls.isEmpty()) {
                    item.put("class", cls);
                }
                String view = viewId(node);
                if (!view.isEmpty()) {
                    item.put("view", view);
                }
                item.put("bounds", new JSONArray().put(bounds.left).put(bounds.top)
                        .put(bounds.right).put(bounds.bottom));
                item.put("center", new JSONArray().put(bounds.centerX()).put(bounds.centerY()));
                if (node.isClickable()) {
                    item.put("clickable", true);
                }
                if (node.isEditable()) {
                    item.put("editable", true);
                }
                if (password) {
                    item.put("password", true);
                }
                items.put(item);
            }

            JSONObject result = Json.ok();
            result.put("package", preferredPackage(included));
            result.put("display", display);
            result.put("windows", windows);
            result.put("count", items.length());
            result.put("matches", items);
            return result;
        } finally {
            recycleMatches(matches);
            recycleEntries(entries);
        }
    }

    private void collectFromRoot(AccessibilityNodeInfo root, int windowId, String pkg,
                                 String query, boolean exact, List<NodeMatch> out, int cap) {
        int children = root.getChildCount();
        for (int i = 0; i < children && out.size() < cap; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = root.getChild(i);
                if (child != null) {
                    boolean stored = collectMatches(child, windowId, pkg, query, exact, out, cap);
                    if (!stored) {
                        child.recycle();
                    }
                }
            } catch (Throwable t) {
                if (child != null) {
                    try {
                        child.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private boolean collectMatches(AccessibilityNodeInfo node, int windowId, String pkg,
                                   String query, boolean exact, List<NodeMatch> out, int cap) {
        if (node == null || out.size() >= cap) {
            return false;
        }
        if (node.isPassword()) {
            return false;
        }
        String text = str(node.getText());
        String desc = str(node.getContentDescription());
        boolean self = matchesText(text, query, exact) || matchesText(desc, query, exact);
        if (!self && text.isEmpty() && desc.isEmpty() && node.isClickable()) {
            self = matchesText(aggregateChildText(node, 1, 100), query, exact);
        }
        if (self) {
            out.add(new NodeMatch(node, windowId, pkg));
        }
        if (out.size() >= cap) {
            return self;
        }
        int children = node.getChildCount();
        for (int i = 0; i < children && out.size() < cap; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) {
                    boolean stored = collectMatches(child, windowId, pkg, query, exact, out, cap);
                    if (!stored) {
                        child.recycle();
                    }
                }
            } catch (Throwable t) {
                if (child != null) {
                    try {
                        child.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return self;
    }

    private static boolean matchesText(CharSequence value, String query, boolean exact) {
        if (value == null || query.isEmpty()) {
            return false;
        }
        String text = value.toString();
        if (exact) {
            return text.equalsIgnoreCase(query);
        }
        return text.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
    }

    private static void recycleMatches(List<NodeMatch> matches) {
        for (NodeMatch match : matches) {
            try {
                match.node.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void recycleAll(List<AccessibilityNodeInfo> nodes) {
        for (AccessibilityNodeInfo node : nodes) {
            try {
                node.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // 动作
    // ------------------------------------------------------------------

    private boolean gestureAt(int x, int y, boolean longPress) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, longPress ? 650 : 70);
        return dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(),
                null, null);
    }

    /** 按坐标点击或长按。 */
    public JSONObject tap(int x, int y, boolean longPress) throws Exception {
        final int tx = x;
        final int ty = y;
        final boolean isLong = longPress;
        return runOnMain(() -> {
            boolean accepted = gestureAt(tx, ty, isLong);
            JSONObject result = accepted ? Json.ok() : Json.error("gesture_rejected");
            result.put("action", isLong ? "long_press" : "tap");
            result.put("x", tx);
            result.put("y", ty);
            return result;
        }, 5000);
    }

    /** 滑动。 */
    public JSONObject swipe(int x1, int y1, int x2, int y2, int durationMs) throws Exception {
        if (x1 == x2 && y1 == y2) {
            return Json.error("zero_length_swipe");
        }
        final int fx1 = x1;
        final int fy1 = y1;
        final int fx2 = x2;
        final int fy2 = y2;
        final int duration = Math.max(50, Math.min(durationMs <= 0 ? 300 : durationMs, 3000));
        return runOnMain(() -> {
            Path path = new Path();
            path.moveTo(fx1, fy1);
            path.lineTo(fx2, fy2);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0, duration);
            GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
            boolean accepted = dispatchGesture(gesture, null, null);
            JSONObject result = accepted ? Json.ok() : Json.error("gesture_rejected");
            result.put("duration", duration);
            return result;
        }, 5000);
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
        return runOnMain(
                () -> tapByTextOnMain(q, exactMatch, wanted, isLong, filter, rawMode,
                        targetDisplay), 10000);
    }

    private JSONObject tapByTextOnMain(String query, boolean exact, int index, boolean longPress,
                                       String packageFilter, boolean raw, int display)
            throws JSONException {
        List<WindowEntry> entries = collectWindowEntries(display, raw, packageFilter);
        List<NodeMatch> matches = new ArrayList<>();
        try {
            List<WindowEntry> included = includedEntries(entries);
            JSONArray windows = windowsJson(entries);
            if (included.isEmpty()) {
                JSONObject error = Json.error(packageFilter.isEmpty()
                        ? "no_active_window" : "package_window_not_found");
                error.put("windows", windows);
                return error;
            }
            for (WindowEntry entry : included) {
                collectFromRoot(entry.root, entry.id, entry.packageName, query, exact,
                        matches, 100);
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

            NodeMatch match = matches.get(index);
            AccessibilityNodeInfo node = match.node;
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            boolean password = node.isPassword();
            String label = password ? "[PASSWORD]" : trim(node.getText(), 300);
            if (!password && label.isEmpty()) {
                label = trim(node.getContentDescription(), 300);
            }
            if (!password && label.isEmpty()) {
                label = aggregateChildText(node, 1, 100);
            }

            boolean done = false;
            String method = "";
            Rect actionBounds = new Rect(bounds);
            if (longPress && node.isLongClickable()) {
                done = node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
                method = "action_long_click";
            } else if (!longPress && node.isClickable()) {
                done = node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                method = "action_click";
            }
            if (!done) {
                AccessibilityNodeInfo ancestor = clickableAncestor(node, longPress);
                if (ancestor != null) {
                    try {
                        Rect ancestorBounds = new Rect();
                        ancestor.getBoundsInScreen(ancestorBounds);
                        actionBounds.set(ancestorBounds);
                        done = ancestor.performAction(longPress
                                ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                                : AccessibilityNodeInfo.ACTION_CLICK);
                        method = "ancestor_action";
                        if (!done && display == 0
                                && ancestorBounds.width() > 0 && ancestorBounds.height() > 0) {
                            done = gestureAt(ancestorBounds.centerX(), ancestorBounds.centerY(),
                                    longPress);
                            method = "ancestor_gesture";
                        }
                    } finally {
                        ancestor.recycle();
                    }
                }
            }
            if (!done && display > 0) {
                // 副屏不能走 dispatchGesture（会落到主屏）；交给 HTTP 层用核心的
                // input -d <id> 按坐标执行。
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
                error.put("center", new JSONArray().put(actionBounds.centerX())
                        .put(actionBounds.centerY()));
                error.put("hint", "副屏坐标手势由虚拟屏核心执行");
                return error;
            }
            if (!done) {
                if (bounds.width() <= 0 || bounds.height() <= 0) {
                    return Json.error("node_has_no_touch_area");
                }
                done = gestureAt(bounds.centerX(), bounds.centerY(), longPress);
                method = longPress ? "gesture_long_press" : "gesture_tap";
            }

            JSONObject result = done ? Json.ok() : Json.error("action_rejected");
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
            recycleMatches(matches);
            recycleEntries(entries);
        }
    }

    /** 找最近的、可点击/可长按的祖先；返回值需要调用方 recycle。 */
    private static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo node,
                                                           boolean longPress) {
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
                try {
                    item.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
        return found;
    }

    // ------------------------------------------------------------------
    // 输入
    // ------------------------------------------------------------------

    public JSONObject inputText(String value, int x, int y, boolean tapFirst) throws Exception {
        return inputText(value, x, y, tapFirst, "", false);
    }

    public JSONObject inputText(String value, int x, int y, boolean tapFirst,
                                String packageFilter, boolean raw) throws Exception {
        return inputText(value, x, y, tapFirst, packageFilter, raw, 0);
    }

    public JSONObject inputText(String value, int x, int y, boolean tapFirst,
                                String packageFilter, boolean raw, int display) throws Exception {
        final String text = value == null ? "" : value;
        if (text.length() > 16000) {
            return Json.error("text_too_long");
        }
        if (tapFirst && display <= 0) {
            JSONObject tapped = tap(x, y, false);
            if (!tapped.optBoolean("ok")) {
                return tapped;
            }
            try {
                Thread.sleep(220);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        // 副屏的坐标点击由 HTTP 层调用核心完成；这里仍用 x/y 定位输入框。
        final int px = (tapFirst || display > 0) && x >= 0 && y >= 0 ? x : -1;
        final int py = (tapFirst || display > 0) && x >= 0 && y >= 0 ? y : -1;
        final String filter = packageFilter == null ? "" : packageFilter.trim();
        final boolean rawMode = raw;
        final int targetDisplay = Math.max(0, display);
        return runOnMain(
                () -> setTextOnMain(text, px, py, filter, rawMode, targetDisplay), 10000);
    }

    private JSONObject setTextOnMain(String value, int px, int py, String packageFilter, boolean raw,
                                     int display)
            throws JSONException {
        List<WindowEntry> entries = collectWindowEntries(display, raw, packageFilter);
        List<AccessibilityNodeInfo> pool = new ArrayList<>();
        try {
            List<WindowEntry> included = includedEntries(entries);
            JSONArray windows = windowsJson(entries);
            if (included.isEmpty()) {
                JSONObject error = Json.error(packageFilter.isEmpty()
                        ? "no_active_window" : "package_window_not_found");
                error.put("windows", windows);
                return error;
            }

            AccessibilityNodeInfo target = null;
            int targetWindow = -1;
            String targetPackage = "";

            if (px >= 0 && py >= 0) {
                for (WindowEntry entry : included) {
                    target = findEditableAt(entry.root, px, py, pool, true);
                    if (target == null) {
                        target = findEditableAt(entry.root, px, py, pool, false);
                    }
                    if (target != null) {
                        targetWindow = entry.id;
                        targetPackage = entry.packageName;
                        break;
                    }
                }
            }
            if (target == null) {
                for (WindowEntry entry : included) {
                    AccessibilityNodeInfo focused =
                            entry.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    if (focused != null) {
                        pool.add(focused);
                        if (focused.isEditable() && focused.isEnabled()) {
                            target = focused;
                            targetWindow = entry.id;
                            targetPackage = entry.packageName;
                            break;
                        }
                    }
                }
            }
            if (target == null) {
                for (WindowEntry entry : included) {
                    target = findFirstEditable(entry.root, pool, true);
                    if (target == null) {
                        target = findFirstEditable(entry.root, pool, false);
                    }
                    if (target != null) {
                        targetWindow = entry.id;
                        targetPackage = entry.packageName;
                        break;
                    }
                }
            }

            if (target == null) {
                JSONObject error = Json.error("no_editable_field");
                error.put("hint", "先点击输入框，或传 x/y 指定输入框位置");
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
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
            boolean accepted = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            String method = accepted ? "set_text" : "none";

            boolean clipboardClearScheduled = false;
            if (!accepted) {
                // 自绘输入框/部分 WebView 拒绝 ACTION_SET_TEXT 时，回退剪贴板 + ACTION_PASTE。
                try {
                    final ClipboardManager clipboard =
                            (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("DroidHand", value));
                        boolean pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                        if (pasted) {
                            accepted = true;
                            method = "paste";
                            clipboardClearScheduled = true;
                            mainHandler.postDelayed(() -> {
                                try {
                                    clipboard.clearPrimaryClip();
                                } catch (Throwable ignored) {
                                }
                            }, 400L);
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "clipboard paste fallback failed", t);
                }
            }

            JSONObject result = accepted ? Json.ok() : Json.error("set_text_rejected");
            if (!accepted) {
                result.put("paste_attempted", true);
            }
            if (clipboardClearScheduled) {
                result.put("clipboard_clear_scheduled", true);
            }
            result.put("method", method);
            result.put("chars", value.length());
            result.put("package", targetPackage);
            result.put("display", display);
            result.put("window", targetWindow);
            result.put("class", simpleClass(target));
            String view = viewId(target);
            if (!view.isEmpty()) {
                result.put("view", view);
            }
            Rect bounds = new Rect();
            target.getBoundsInScreen(bounds);
            result.put("center", new JSONArray().put(bounds.centerX()).put(bounds.centerY()));
            return result;
        } finally {
            recycleAll(pool);
            recycleEntries(entries);
        }
    }

    private AccessibilityNodeInfo findEditableAt(AccessibilityNodeInfo node, int x, int y,
                                                 List<AccessibilityNodeInfo> pool,
                                                 boolean requireVisible) {
        if (node == null) {
            return null;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (!bounds.contains(x, y)) {
            return null;
        }
        if (node.isEditable() && node.isEnabled()
                && (!requireVisible || node.isVisibleToUser())) {
            return node;
        }
        int children = node.getChildCount();
        for (int i = 0; i < children; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child == null) {
                    continue;
                }
                pool.add(child);
                AccessibilityNodeInfo found =
                        findEditableAt(child, x, y, pool, requireVisible);
                if (found != null) {
                    return found;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node,
                                                    List<AccessibilityNodeInfo> pool,
                                                    boolean requireVisible) {
        if (node == null) {
            return null;
        }
        if (node.isEditable() && node.isEnabled()
                && (!requireVisible || node.isVisibleToUser())) {
            return node;
        }
        int children = node.getChildCount();
        for (int i = 0; i < children; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child == null) {
                    continue;
                }
                pool.add(child);
                AccessibilityNodeInfo found = findFirstEditable(child, pool, requireVisible);
                if (found != null) {
                    return found;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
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
        final int globalAction = action;
        return runOnMain(() -> {
            boolean accepted = performGlobalAction(globalAction);
            JSONObject result = accepted ? Json.ok() : Json.error("global_action_rejected");
            result.put("key", name);
            return result;
        }, 5000);
    }

    // ------------------------------------------------------------------
    // 截图（Android 11+）
    // ------------------------------------------------------------------

    public Bitmap takeScreenshotBitmap() throws Exception {
        IllegalStateException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return takeScreenshotOnce();
            } catch (IllegalStateException failure) {
                last = failure;
                String message = failure.getMessage() == null ? "" : failure.getMessage();
                boolean retryable = message.contains("screenshot_failed:2")
                        || message.contains("screenshot_failed:3")
                        || message.contains("screenshot_timeout")
                        || message.contains("screenshot_unavailable");
                if (!retryable || attempt == 2) {
                    throw failure;
                }
                try {
                    Thread.sleep(500L * (attempt + 1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
        throw last == null ? new IllegalStateException("screenshot_failed") : last;
    }

    private Bitmap takeScreenshotOnce() throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> bitmapRef = new AtomicReference<>();
        final AtomicReference<String> failureRef = new AtomicReference<>();
        try {
            runOnMain(() -> {
                takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor,
                        new AccessibilityService.TakeScreenshotCallback() {
                            @Override
                            public void onSuccess(AccessibilityService.ScreenshotResult screenshot) {
                                HardwareBuffer buffer = null;
                                try {
                                    buffer = screenshot.getHardwareBuffer();
                                    Bitmap wrapped = Bitmap.wrapHardwareBuffer(
                                            buffer, screenshot.getColorSpace());
                                    if (wrapped == null) {
                                        failureRef.set("bitmap_wrap_failed");
                                    } else {
                                        Bitmap copy = wrapped.copy(Bitmap.Config.ARGB_8888, false);
                                        if (copy == null) {
                                            failureRef.set("bitmap_copy_failed");
                                        } else {
                                            bitmapRef.set(copy);
                                        }
                                    }
                                } catch (Throwable t) {
                                    failureRef.set("screenshot_error:"
                                            + t.getClass().getSimpleName());
                                } finally {
                                    if (buffer != null) {
                                        try {
                                            buffer.close();
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    latch.countDown();
                                }
                            }

                            @Override
                            public void onFailure(int errorCode) {
                                failureRef.set("screenshot_failed:" + errorCode);
                                latch.countDown();
                            }
                        });
                return null;
            }, 3000);
        } catch (Throwable t) {
            failureRef.set("screenshot_invoke_failed");
            latch.countDown();
        }
        if (!latch.await(6000, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("screenshot_timeout");
        }
        String failure = failureRef.get();
        if (failure != null) {
            throw new IllegalStateException(failure);
        }
        Bitmap bitmap = bitmapRef.get();
        if (bitmap == null) {
            throw new IllegalStateException("screenshot_unavailable");
        }
        return bitmap;
    }

    // ------------------------------------------------------------------
    // 应用
    // ------------------------------------------------------------------

    /** 60 秒应用清单缓存；launch 与副屏 resolveLaunch 共用，避免每次全量枚举。 */
    private List<AppIndex.Entry> launchableCached() {
        long now = SystemClock.elapsedRealtime();
        List<AppIndex.Entry> cached = launchableCache;
        if (cached != null && now - launchableCacheAt < APP_CACHE_TTL_MS) {
            return cached;
        }
        List<AppIndex.Entry> fresh = AppIndex.launchable(this);
        launchableCache = fresh;
        launchableCacheAt = now;
        return fresh;
    }

    /** 按包名或应用名启动应用。无障碍服务上下文可绕过后台启动 Activity 的限制。 */
    public JSONObject launchApp(String query) throws JSONException {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Json.error("missing_query");
        }
        List<AppIndex.Entry> launchable = launchableCached();
        AppIndex.Entry chosen = AppIndex.find(launchable, q);
        if (chosen == null) {
            JSONObject error = Json.error("app_not_found");
            error.put("query", q);
            error.put("launchable_apps", launchable.size());
            JSONArray candidates = new JSONArray();
            String lower = q.toLowerCase(Locale.ROOT);
            for (AppIndex.Entry entry : launchable) {
                if (entry.label.toLowerCase(Locale.ROOT).contains(lower)
                        || entry.packageName.toLowerCase(Locale.ROOT).contains(lower)) {
                    JSONObject item = new JSONObject();
                    item.put("package", entry.packageName);
                    item.put("label", entry.label);
                    candidates.put(item);
                    if (candidates.length() >= 5) {
                        break;
                    }
                }
            }
            error.put("candidates", candidates);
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
        startActivity(intent);
        JSONObject result = Json.ok();
        result.put("package", chosen.packageName);
        result.put("label", chosen.label);
        return result;
    }

    // ------------------------------------------------------------------
    // 当前窗口信息
    // ------------------------------------------------------------------

    public JSONObject currentWindow() throws Exception {
        return currentWindow(0);
    }

    public JSONObject currentWindow(int display) throws Exception {
        final int targetDisplay = Math.max(0, display);
        return runOnMain(() -> {
            List<WindowEntry> entries = collectWindowEntries(targetDisplay, false, "");
            try {
                List<WindowEntry> included = includedEntries(entries);
                JSONArray windows = windowsJson(entries);
                if (included.isEmpty()) {
                    JSONObject error = Json.error("no_active_window");
                    error.put("display", targetDisplay);
                    error.put("windows", windows);
                    return error;
                }
                String topPackage = preferredPackage(included);
                JSONObject result = Json.ok();
                result.put("package", topPackage);
                result.put("activity", lastEventPackage.equals(topPackage) ? lastEventClass : "");
                result.put("display", targetDisplay);
                result.put("screen", screenSizeJson(targetDisplay));
                result.put("windowCount", included.size());
                result.put("windows", windows);
                AccessibilityNodeInfo focused = null;
                for (WindowEntry entry : included) {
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
                        focused.recycle();
                    }
                } else {
                    result.put("input_focused", false);
                }
                return result;
            } finally {
                recycleEntries(entries);
            }
        }, 8000);
    }

    /** 只解析启动目标，不真正启动；供副屏启动接口换取 component。 */
    public JSONObject resolveLaunch(String query) throws JSONException {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return Json.error("missing_query");
        }
        List<AppIndex.Entry> launchable = launchableCached();
        AppIndex.Entry chosen = AppIndex.find(launchable, q);
        if (chosen == null) {
            JSONObject error = Json.error("app_not_found");
            error.put("query", q);
            error.put("launchable_apps", launchable.size());
            JSONArray candidates = new JSONArray();
            String lower = q.toLowerCase(Locale.ROOT);
            for (AppIndex.Entry entry : launchable) {
                if (entry.label.toLowerCase(Locale.ROOT).contains(lower)
                        || entry.packageName.toLowerCase(Locale.ROOT).contains(lower)) {
                    JSONObject item = new JSONObject();
                    item.put("package", entry.packageName);
                    item.put("label", entry.label);
                    candidates.put(item);
                    if (candidates.length() >= 5) {
                        break;
                    }
                }
            }
            error.put("candidates", candidates);
            return error;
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
