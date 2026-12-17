package com.local.droidhand;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 多窗口采集、Z-order 遮挡剪枝与安全策略判定（受保护包 / 宿主窗口）。
 */
final class WindowCollector {

    private static final String TAG = "DroidHand";
    private static final ThreadLocal<RequestScope> REQUEST_SCOPE = new ThreadLocal<>();

    private WindowCollector() {
    }

    private static final class RequestScope {
        int depth;
        final Map<String, Snapshot> snapshots = new HashMap<>();

        void recycleAll() {
            for (Snapshot s : snapshots.values()) {
                if (s != null) {
                    s.recycleNow();
                }
            }
            snapshots.clear();
        }
    }

    static void beginRequestScope() {
        RequestScope scope = REQUEST_SCOPE.get();
        if (scope == null) {
            scope = new RequestScope();
            REQUEST_SCOPE.set(scope);
        }
        scope.depth++;
    }

    static void endRequestScope() {
        RequestScope scope = REQUEST_SCOPE.get();
        if (scope == null) {
            return;
        }
        scope.depth--;
        if (scope.depth <= 0) {
            REQUEST_SCOPE.remove();
            scope.recycleAll();
        }
    }

    static void invalidateRequestScope() {
        RequestScope scope = REQUEST_SCOPE.get();
        if (scope != null) {
            scope.recycleAll();
        }
    }

    static final class WindowEntry {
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

    static final class Snapshot {
        final List<WindowEntry> entries;
        final String protectedPackage;
        final boolean hostActiveOrFocused;
        final List<Rect> hostBounds;
        final int screenWidth;
        final int screenHeight;
        boolean managedByScope;
        private boolean recycled;

        Snapshot(List<WindowEntry> entries, String protectedPackage, boolean hostActiveOrFocused,
                 List<Rect> hostBounds, int screenWidth, int screenHeight) {
            this.entries = entries;
            this.protectedPackage = protectedPackage == null ? "" : protectedPackage;
            this.hostActiveOrFocused = hostActiveOrFocused;
            this.hostBounds = hostBounds;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
        }

        boolean hasProtectedPackage() {
            return !protectedPackage.isEmpty();
        }

        List<WindowEntry> includedEntries() {
            List<WindowEntry> result = new ArrayList<>();
            for (WindowEntry entry : entries) {
                if (entry.included()) {
                    result.add(entry);
                }
            }
            return result;
        }

        JSONObject checkActionSafety(int x, int y) {
            if (hasProtectedPackage()) {
                return protectedBlockedError(protectedPackage);
            }
            if (hostActiveOrFocused) {
                return hostBlockedError();
            }
            if (x >= 0 && y >= 0) {
                for (Rect rect : hostBounds) {
                    if (rect.contains(x, y)) {
                        return hostBlockedError();
                    }
                }
            }
            return null;
        }

        JSONObject checkScreenshotSafety() {
            if (hasProtectedPackage()) {
                return protectedBlockedError(protectedPackage);
            }
            if (hostActiveOrFocused) {
                return hostBlockedError();
            }
            return null;
        }

        void recycle() {
            if (managedByScope) {
                return;
            }
            recycleNow();
        }

        void recycleNow() {
            if (recycled) {
                return;
            }
            recycled = true;
            recycleEntries(entries);
        }
    }

    static AccessibilityNodeInfo getRootCompat(AccessibilityWindowInfo window) {
        if (window == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return window.getRoot(0);
            }
            return window.getRoot();
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Snapshot collect(AccessibilityService service, int display, boolean raw,
                            String packageFilter) {
        String filter = packageFilter == null ? "" : packageFilter;
        RequestScope scope = REQUEST_SCOPE.get();
        String scopeKey = null;
        if (scope != null && scope.depth > 0) {
            scopeKey = display + "|" + raw + "|" + filter;
            Snapshot cached = scope.snapshots.get(scopeKey);
            if (cached != null && !cached.recycled) {
                return cached;
            }
        }
        Snapshot snapshot = collectFresh(service, display, raw, filter);
        if (scope != null && scope.depth > 0 && scopeKey != null) {
            snapshot.managedByScope = true;
            scope.snapshots.put(scopeKey, snapshot);
        }
        return snapshot;
    }

    private static Snapshot collectFresh(AccessibilityService service, int display, boolean raw,
                                         String packageFilter) {
        int[] screen = screenSize(service, display);
        int screenW = screen[0];
        int screenH = screen[1];
        List<WindowEntry> entries = new ArrayList<>();
        Set<Integer> seenIds = new HashSet<>();
        String protectedPkg = "";
        boolean hostActiveOrFocused = false;
        List<Rect> hostBounds = new ArrayList<>();

        List<AccessibilityWindowInfo> windows = null;
        if (display > 0) {
            windows = windowsOnDisplay(service, display);
        } else {
            try {
                windows = service.getWindows();
            } catch (Throwable t) {
                Log.w(TAG, "getWindows failed", t);
            }
        }

        if (windows == null || windows.isEmpty()) {
            if (display > 0) {
                return new Snapshot(entries, protectedPkg, hostActiveOrFocused, hostBounds,
                        screenW, screenH);
            }
            AccessibilityNodeInfo activeRoot = null;
            String activePkg = "";
            try {
                activeRoot = service.getRootInActiveWindow();
                if (activeRoot != null) {
                    activePkg = str(activeRoot.getPackageName());
                    if (ProtectedPackages.isProtectedPackage(service, activePkg)) {
                        protectedPkg = activePkg;
                    }
                    if (ProtectedPackages.isHostPackage(activePkg)) {
                        hostActiveOrFocused = true;
                        Rect activeBounds = new Rect();
                        activeRoot.getBoundsInScreen(activeBounds);
                        if (activeBounds.width() > 0 && activeBounds.height() > 0) {
                            hostBounds.add(activeBounds);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            if (activeRoot == null) {
                return new Snapshot(entries, protectedPkg, hostActiveOrFocused, hostBounds,
                        screenW, screenH);
            }
            int id = -1;
            try {
                id = activeRoot.getWindowId();
            } catch (Throwable ignored) {
            }
            Rect bounds = new Rect();
            try {
                activeRoot.getBoundsInScreen(bounds);
            } catch (Throwable ignored) {
            }
            String reason = windowExclusionReason(service, raw, packageFilter,
                    AccessibilityWindowInfo.TYPE_APPLICATION, activePkg, bounds, activeRoot);
            if (reason != null) {
                safeRecycle(activeRoot);
                activeRoot = null;
            }
            entries.add(new WindowEntry(id, activePkg, AccessibilityWindowInfo.TYPE_APPLICATION,
                    0, true, true, bounds, activeRoot, reason, 0));
            return new Snapshot(entries, protectedPkg, hostActiveOrFocused, hostBounds,
                    screenW, screenH);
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
                    root = getRootCompat(window);
                    if (root != null) {
                        pkg = str(root.getPackageName());
                    }
                } catch (Throwable t) {
                    root = null;
                }

                // 安全策略按目标 display 作用域统计；raw=true 下副屏受保护包不跨屏误伤主屏。
                if (windowDisplay == display) {
                    if (protectedPkg.isEmpty()
                            && ProtectedPackages.isProtectedPackage(service, pkg)) {
                        protectedPkg = pkg;
                    }
                    if (ProtectedPackages.isHostPackage(pkg)) {
                        boolean significantHostApp =
                                type == AccessibilityWindowInfo.TYPE_APPLICATION
                                        && coversSignificantScreen(bounds, screenW, screenH);
                        if (active || focused || significantHostApp
                                || coversHalfScreen(bounds, screenW, screenH)) {
                            hostActiveOrFocused = true;
                        }
                        if (bounds.width() > 0 && bounds.height() > 0) {
                            hostBounds.add(new Rect(bounds));
                        }
                    }
                }

                String reason = windowExclusionReason(service, raw, packageFilter,
                        type, pkg, bounds, root);
                if (reason != null && root != null) {
                    safeRecycle(root);
                    root = null;
                }
                entries.add(new WindowEntry(id, pkg, type, layer, active, focused,
                        bounds, root, reason, windowDisplay));
            } catch (Throwable t) {
                Log.w(TAG, "window snapshot failed", t);
            } finally {
                safeRecycle(window);
            }
        }

        Collections.sort(entries, new Comparator<WindowEntry>() {
            @Override
            public int compare(WindowEntry a, WindowEntry b) {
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
            }
        });

        // P1-12: 非 raw 模式下按 layer 降序做 Z-order 全屏遮挡剪枝。
        if (!raw && entries.size() > 1) {
            List<Rect> occluders = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                WindowEntry entry = entries.get(i);
                if (!entry.included()) {
                    continue;
                }
                boolean occluded = false;
                if (entry.bounds.width() > 0 && entry.bounds.height() > 0) {
                    for (Rect upper : occluders) {
                        if (upper.contains(entry.bounds)) {
                            occluded = true;
                            break;
                        }
                    }
                }
                if (occluded) {
                    safeRecycle(entry.root);
                    entries.set(i, new WindowEntry(entry.id, entry.packageName, entry.type,
                            entry.layer, entry.active, entry.focused, entry.bounds,
                            null, "occluded", entry.displayId));
                } else if (entry.type == AccessibilityWindowInfo.TYPE_APPLICATION
                        || coversFullScreen(entry.bounds, screenW, screenH)) {
                    occluders.add(entry.bounds);
                }
            }
        }

        return new Snapshot(entries, protectedPkg, hostActiveOrFocused, hostBounds,
                screenW, screenH);
    }

    /** 轻量安全检查，只采集窗口元数据与安全判定后立即回收 root。 */
    static JSONObject checkActionSafety(AccessibilityService service, int display, int x, int y) {
        Snapshot snapshot = collect(service, display, false, "");
        try {
            return snapshot.checkActionSafety(x, y);
        } finally {
            snapshot.recycle();
        }
    }

    static JSONObject checkScreenshotSafety(AccessibilityService service, int display) {
        Snapshot snapshot = collect(service, display, false, "");
        try {
            return snapshot.checkScreenshotSafety();
        } finally {
            snapshot.recycle();
        }
    }

    static JSONObject protectedBlockedError(String pkg) {
        JSONObject error = Json.error("protected_package_blocked");
        if (pkg != null && !pkg.isEmpty()) {
            Json.put(error, "package", pkg);
        }
        Json.put(error, "hint", "受保护应用窗口（支付/银行/2FA/密码/系统授权）禁止读取或操控");
        return error;
    }

    static JSONObject hostBlockedError() {
        JSONObject error = Json.error("protected_package_blocked");
        Json.put(error, "reason", "host_window_blocked");
        Json.put(error, "hint", "宿主应用窗口禁止被读取、截图或模拟操控");
        return error;
    }

    private static List<AccessibilityWindowInfo> windowsOnDisplay(AccessibilityService service,
                                                                int display) {
        SparseArray<List<AccessibilityWindowInfo>> all = null;
        try {
            all = service.getWindowsOnAllDisplays();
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
                safeRecycle(window);
            }
        }
        return result;
    }

    private static String windowExclusionReason(Context ctx, boolean raw, String packageFilter,
                                                int type, String pkg, Rect bounds,
                                                AccessibilityNodeInfo root) {
        // 硬性不可绕过规则：raw=true 和 packageFilter 永不放行宿主包或受保护包。
        if (ProtectedPackages.isHostPackage(pkg)) {
            return "host_package";
        }
        if (ProtectedPackages.isProtectedPackage(ctx, pkg)) {
            return "protected_package";
        }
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
        String ownPkg = "";
        try {
            ownPkg = ctx.getPackageName();
        } catch (Throwable ignored) {
        }
        if (!ownPkg.isEmpty() && ownPkg.equals(pkg)) {
            return "own_package";
        }
        if (ProtectedPackages.isBlockedWindowPackage(ctx, pkg)) {
            return "blocked_package";
        }
        return null;
    }

    private static boolean coversHalfScreen(Rect bounds, int screenW, int screenH) {
        if (bounds == null || screenW <= 0 || screenH <= 0) {
            return false;
        }
        Rect clipped = new Rect(bounds);
        if (!clipped.intersect(0, 0, screenW, screenH)) {
            return false;
        }
        long area = (long) Math.max(0, clipped.width()) * (long) Math.max(0, clipped.height());
        long screenArea = (long) screenW * (long) screenH;
        return screenArea > 0L && area * 2L >= screenArea;
    }

    /** 小窗/分屏场景保护：宿主应用窗口面积占比 >= 8% 即视为可见并拦截截屏与操控。 */
    private static boolean coversSignificantScreen(Rect bounds, int screenW, int screenH) {
        if (bounds == null || screenW <= 0 || screenH <= 0) {
            return false;
        }
        Rect clipped = new Rect(bounds);
        if (!clipped.intersect(0, 0, screenW, screenH)) {
            return false;
        }
        long area = (long) Math.max(0, clipped.width()) * (long) Math.max(0, clipped.height());
        long screenArea = (long) screenW * (long) screenH;
        return screenArea > 0L && area * 12L >= screenArea;
    }

    private static boolean coversFullScreen(Rect bounds, int screenW, int screenH) {
        if (bounds == null || screenW <= 0 || screenH <= 0) {
            return false;
        }
        return bounds.left <= 0 && bounds.top <= 0
                && bounds.right >= screenW && bounds.bottom >= screenH;
    }

    static int[] screenSize(Context context, int displayId) {
        try {
            DisplayManager manager =
                    (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (manager != null) {
                Display display = manager.getDisplay(
                        displayId > 0 ? displayId : Display.DEFAULT_DISPLAY);
                if (display != null) {
                    DisplayMetrics metrics = new DisplayMetrics();
                    display.getRealMetrics(metrics);
                    if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                        return new int[]{metrics.widthPixels, metrics.heightPixels};
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        return new int[]{Math.max(1, metrics.widthPixels), Math.max(1, metrics.heightPixels)};
    }

    static JSONArray screenSizeJson(Context context, int displayId) {
        int[] size = screenSize(context, displayId);
        return new JSONArray().put(size[0]).put(size[1]);
    }

    static String preferredPackage(List<WindowEntry> included) {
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

    static JSONArray packagesJson(List<WindowEntry> included) {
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

    static JSONArray windowsJson(List<WindowEntry> entries) throws JSONException {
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

    static void recycleEntries(List<WindowEntry> entries) {
        if (entries == null) {
            return;
        }
        for (WindowEntry entry : entries) {
            safeRecycle(entry.root);
        }
    }

    static void safeRecycle(AccessibilityNodeInfo node) {
        if (node != null && Build.VERSION.SDK_INT < 33) {
            try {
                node.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    static void safeRecycle(AccessibilityWindowInfo window) {
        if (window != null && Build.VERSION.SDK_INT < 33) {
            try {
                window.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    static String str(CharSequence value) {
        return value == null ? "" : value.toString();
    }
}
