package com.local.droidhand;

import android.graphics.Rect;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按 displayId 隔离的语义快照缓存（仅存描述符，不持有任何 AccessibilityNodeInfo 引用）：
 * - 分配稳定紧凑句柄 @e1..@eN，并对可点击非滚动卡片下的纯文本子节点做子树折叠；
 * - 计算 8 位十六进制 sig() 指纹并在点击/输入前通过 resolve() 做反误触校验；
 * - 基于单调递增版本号 rev 计算同包名增量 Diff（+ / - / ~）；
 * - 遇到受保护包/宿主包时立即 clear(displayId) 防泄露。
 */
final class SnapshotCache {

    private static final int MAX_LABEL_LEN = 120;
    private static final int MAX_HISTORY = 8;
    private static final ConcurrentHashMap<Integer, DisplayState> DISPLAYS =
            new ConcurrentHashMap<>();

    private SnapshotCache() {
    }

    private static final class DisplayState {
        long revCounter;
        DisplaySnapshot current;
        final LinkedHashMap<Long, DisplaySnapshot> history =
                new LinkedHashMap<Long, DisplaySnapshot>(16, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(
                            Map.Entry<Long, DisplaySnapshot> eldest) {
                        return size() > MAX_HISTORY;
                    }
                };
    }

    static final class SnapshotEntry {
        final int numId;
        final String ref;
        final String sig;
        final String structKey;
        final int sourceNodeId;
        final int windowId;
        final String pkg;
        final String role;
        final String label;
        final String text;
        final String desc;
        final String agg;
        final String className;
        final String viewId;
        final Rect bounds;
        final int centerX;
        final int centerY;
        final boolean clickable;
        final boolean longClickable;
        final boolean editable;
        final boolean scrollable;
        final boolean checkable;
        final boolean checked;
        final boolean selected;
        final boolean enabled;
        final boolean visible;
        final boolean password;
        final boolean actionable;

        SnapshotEntry(int numId, String ref, String sig, String structKey, int sourceNodeId,
                      int windowId, String pkg, String role, String label, String text,
                      String desc, String agg, String className, String viewId, Rect bounds,
                      int centerX, int centerY, boolean clickable, boolean longClickable,
                      boolean editable, boolean scrollable, boolean checkable, boolean checked,
                      boolean selected, boolean enabled, boolean visible, boolean password,
                      boolean actionable) {
            this.numId = numId;
            this.ref = ref;
            this.sig = sig;
            this.structKey = structKey;
            this.sourceNodeId = sourceNodeId;
            this.windowId = windowId;
            this.pkg = pkg;
            this.role = role;
            this.label = label;
            this.text = text;
            this.desc = desc;
            this.agg = agg;
            this.className = className;
            this.viewId = viewId;
            this.bounds = new Rect(bounds);
            this.centerX = centerX;
            this.centerY = centerY;
            this.clickable = clickable;
            this.longClickable = longClickable;
            this.editable = editable;
            this.scrollable = scrollable;
            this.checkable = checkable;
            this.checked = checked;
            this.selected = selected;
            this.enabled = enabled;
            this.visible = visible;
            this.password = password;
            this.actionable = actionable;
        }

        String toCompactLine(boolean norm, int screenW, int screenH) {
            StringBuilder sb = new StringBuilder();
            sb.append(ref).append(' ').append(role);
            if (!label.isEmpty()) {
                String clean = label.replace('\n', ' ').replace('"', '\'');
                if (clean.length() > MAX_LABEL_LEN) {
                    clean = clean.substring(0, MAX_LABEL_LEN);
                }
                sb.append(" \"").append(clean).append('"');
            } else if (!viewId.isEmpty()) {
                sb.append(" #").append(viewId);
            }
            int cx = (norm && screenW > 0) ? TreeWalker.pxToNorm(centerX, screenW) : centerX;
            int cy = (norm && screenH > 0) ? TreeWalker.pxToNorm(centerY, screenH) : centerY;
            sb.append(" (").append(cx).append(',').append(cy).append(')');
            if (checkable) {
                sb.append(checked ? " [checked]" : " [unchecked]");
            }
            if (selected) {
                sb.append(" [selected]");
            }
            if (!enabled) {
                sb.append(" [disabled]");
            }
            if (longClickable && !clickable) {
                sb.append(" [long]");
            }
            if (scrollable && (clickable || editable)) {
                sb.append(" [scroll]");
            }
            if (!editable && !scrollable && screenW > 0 && screenH > 0
                    && bounds.width() * 100 >= screenW * 65
                    && bounds.height() > 0 && bounds.height() <= Math.max(180, screenH / 8)
                    && !label.isEmpty() && label.length() <= 32) {
                int bx1 = norm ? TreeWalker.pxToNorm(bounds.left, screenW) : bounds.left;
                int bx2 = norm ? TreeWalker.pxToNorm(bounds.right, screenW) : bounds.right;
                sb.append(" [wide:").append(bx1).append('-').append(bx2).append(']');
            }
            return sb.toString();
        }

        JSONObject toJson(boolean norm, int screenW, int screenH) throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("id", numId);
            obj.put("ref", ref);
            obj.put("sig", sig);
            obj.put("role", role);
            if (!label.isEmpty()) {
                obj.put("text", label);
            }
            if (!desc.isEmpty() && !desc.equals(label)) {
                obj.put("desc", desc);
            }
            if (!className.isEmpty()) {
                obj.put("class", className);
            }
            if (!viewId.isEmpty()) {
                obj.put("view", viewId);
            }
            obj.put("bounds", new JSONArray().put(bounds.left).put(bounds.top)
                    .put(bounds.right).put(bounds.bottom));
            obj.put("center", new JSONArray().put(centerX).put(centerY));
            if (norm && screenW > 0 && screenH > 0) {
                obj.put("norm_center", new JSONArray()
                        .put(TreeWalker.pxToNorm(centerX, screenW))
                        .put(TreeWalker.pxToNorm(centerY, screenH)));
                obj.put("norm_bounds", new JSONArray()
                        .put(TreeWalker.pxToNorm(bounds.left, screenW))
                        .put(TreeWalker.pxToNorm(bounds.top, screenH))
                        .put(TreeWalker.pxToNorm(bounds.right, screenW))
                        .put(TreeWalker.pxToNorm(bounds.bottom, screenH)));
            }
            if (clickable) {
                obj.put("clickable", true);
            }
            if (longClickable) {
                obj.put("long_clickable", true);
            }
            if (editable) {
                obj.put("editable", true);
            }
            if (scrollable) {
                obj.put("scrollable", true);
            }
            if (checkable) {
                obj.put("checkable", true);
                obj.put("checked", checked);
            }
            if (selected) {
                obj.put("selected", true);
            }
            if (!enabled) {
                obj.put("enabled", false);
            }
            if (password) {
                obj.put("password", true);
            }
            return obj;
        }
    }

    static final class DiffEntry {
        final String op;
        final String ref;
        final String sig;
        final String role;
        final String text;
        final Rect bounds;
        final int centerX;
        final int centerY;
        final boolean checkable;
        final boolean checked;
        final boolean enabled;

        DiffEntry(String op, SnapshotEntry entry) {
            this.op = op;
            this.ref = entry.ref;
            this.sig = entry.sig;
            this.role = entry.role;
            this.text = entry.label;
            this.bounds = new Rect(entry.bounds);
            this.centerX = entry.centerX;
            this.centerY = entry.centerY;
            this.checkable = entry.checkable;
            this.checked = entry.checked;
            this.enabled = entry.enabled;
        }

        JSONObject toJson(boolean norm, int screenW, int screenH) throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("op", op);
            obj.put("ref", ref);
            obj.put("sig", sig);
            obj.put("role", role);
            if (!text.isEmpty()) {
                obj.put("text", text);
            }
            if (!"-".equals(op)) {
                if (norm && screenW > 0 && screenH > 0) {
                    obj.put("center", new JSONArray()
                            .put(TreeWalker.pxToNorm(centerX, screenW))
                            .put(TreeWalker.pxToNorm(centerY, screenH)));
                } else {
                    obj.put("center", new JSONArray().put(centerX).put(centerY));
                }
                if (checkable) {
                    obj.put("checked", checked);
                }
                if (!enabled) {
                    obj.put("enabled", false);
                }
            }
            return obj;
        }

        String toCompactLine(boolean norm, int screenW, int screenH) {
            StringBuilder sb = new StringBuilder();
            sb.append(op).append(' ').append(ref).append(' ').append(role);
            if (!text.isEmpty()) {
                sb.append(" \"").append(text.replace('\n', ' ').replace('"', '\'')).append('"');
            }
            if (!"-".equals(op)) {
                int cx = (norm && screenW > 0) ? TreeWalker.pxToNorm(centerX, screenW) : centerX;
                int cy = (norm && screenH > 0) ? TreeWalker.pxToNorm(centerY, screenH) : centerY;
                sb.append(" (").append(cx).append(',').append(cy).append(')');
                if (checkable) {
                    sb.append(checked ? " [checked]" : " [unchecked]");
                }
                if (!enabled) {
                    sb.append(" [disabled]");
                }
            }
            return sb.toString();
        }
    }

    static final class DisplaySnapshot {
        final int displayId;
        final long rev;
        final long prevRev;
        final String packageName;
        final String activity;
        final int screenWidth;
        final int screenHeight;
        final List<SnapshotEntry> nodes;
        final Map<String, SnapshotEntry> byRef;
        final Map<Integer, SnapshotEntry> bySourceId;
        final int actionableCount;
        final int unlabelledActionableCount;

        DisplaySnapshot(int displayId, long rev, long prevRev, String packageName, String activity,
                        int screenWidth, int screenHeight, List<SnapshotEntry> nodes,
                        Map<String, SnapshotEntry> byRef, Map<Integer, SnapshotEntry> bySourceId,
                        int actionableCount, int unlabelledActionableCount) {
            this.displayId = displayId;
            this.rev = rev;
            this.prevRev = prevRev;
            this.packageName = packageName == null ? "" : packageName;
            this.activity = activity == null ? "" : activity;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.nodes = Collections.unmodifiableList(nodes);
            this.byRef = Collections.unmodifiableMap(byRef);
            this.bySourceId = Collections.unmodifiableMap(bySourceId);
            this.actionableCount = actionableCount;
            this.unlabelledActionableCount = unlabelledActionableCount;
        }
    }

    static final class SnapshotResult {
        final long rev;
        final long prevRev;
        final String mode;
        final boolean packageChanged;
        final String packageName;
        final String activity;
        final int screenWidth;
        final int screenHeight;
        final String compactText;
        final List<SnapshotEntry> nodes;
        final List<DiffEntry> diff;
        final int actionableCount;
        final int unlabelledActionableCount;
        private final Map<Integer, SnapshotEntry> bySourceId;

        SnapshotResult(DisplaySnapshot snapshot, String mode, boolean packageChanged,
                       String compactText, List<DiffEntry> diff) {
            this.rev = snapshot.rev;
            this.prevRev = snapshot.prevRev;
            this.mode = mode;
            this.packageChanged = packageChanged;
            this.packageName = snapshot.packageName;
            this.activity = snapshot.activity;
            this.screenWidth = snapshot.screenWidth;
            this.screenHeight = snapshot.screenHeight;
            this.compactText = compactText;
            this.nodes = snapshot.nodes;
            this.diff = Collections.unmodifiableList(diff);
            this.actionableCount = snapshot.actionableCount;
            this.unlabelledActionableCount = snapshot.unlabelledActionableCount;
            this.bySourceId = snapshot.bySourceId;
        }

        SnapshotEntry findBySourceId(int sourceId) {
            return bySourceId.get(sourceId);
        }

        String formatCompactText(boolean norm) {
            if (!norm) {
                return compactText;
            }
            return buildCompactText(nodes, true, screenWidth, screenHeight);
        }

        String formatDiffText(boolean norm) {
            StringBuilder sb = new StringBuilder();
            for (DiffEntry entry : diff) {
                sb.append(entry.toCompactLine(norm, screenWidth, screenHeight)).append('\n');
            }
            return sb.toString();
        }

        JSONArray diffJson(boolean norm) throws JSONException {
            JSONArray arr = new JSONArray();
            for (DiffEntry entry : diff) {
                arr.put(entry.toJson(norm, screenWidth, screenHeight));
            }
            return arr;
        }

        JSONArray compactNodesJson(boolean norm) throws JSONException {
            JSONArray arr = new JSONArray();
            for (SnapshotEntry entry : nodes) {
                arr.put(entry.toJson(norm, screenWidth, screenHeight));
            }
            return arr;
        }
    }

    static final class ResolvedRef {
        final boolean ok;
        final String error;
        final String ref;
        final long rev;
        final long expectedRev;
        final String expectedSig;
        final String actualSig;
        final String snapshotPackage;
        final SnapshotEntry entry;

        private ResolvedRef(boolean ok, String error, String ref, long rev, long expectedRev,
                            String expectedSig, String actualSig, String snapshotPackage,
                            SnapshotEntry entry) {
            this.ok = ok;
            this.error = error == null ? "" : error;
            this.ref = ref == null ? "" : ref;
            this.rev = rev;
            this.expectedRev = expectedRev;
            this.expectedSig = expectedSig == null ? "" : expectedSig;
            this.actualSig = actualSig == null ? "" : actualSig;
            this.snapshotPackage = snapshotPackage == null ? "" : snapshotPackage;
            this.entry = entry;
        }

        static ResolvedRef ok(SnapshotEntry entry, long rev, String snapshotPackage) {
            return new ResolvedRef(true, "", entry.ref, rev, rev, entry.sig, entry.sig,
                    snapshotPackage, entry);
        }

        static ResolvedRef stale(String ref, long expectedRev, long actualRev,
                                 String expectedSig, String actualSig, SnapshotEntry entry) {
            return new ResolvedRef(false, "stale_element_ref", ref, actualRev, expectedRev,
                    expectedSig, actualSig, "", entry);
        }

        static ResolvedRef error(String error, String ref, long rev, String expectedSig) {
            return new ResolvedRef(false, error, ref, rev, 0L, expectedSig, "", "", null);
        }

        String targetPackage() {
            if (entry != null && entry.pkg != null && !entry.pkg.isEmpty()) {
                return entry.pkg;
            }
            return snapshotPackage;
        }

        JSONObject toErrorJson() throws JSONException {
            JSONObject obj = Json.error(error);
            if (!ref.isEmpty()) {
                obj.put("ref", ref);
            }
            if (rev > 0L) {
                obj.put("rev", rev);
            }
            if (expectedRev > 0L) {
                obj.put("expected_rev", expectedRev);
            }
            if (!expectedSig.isEmpty()) {
                obj.put("expected_sig", expectedSig);
            }
            if (!actualSig.isEmpty()) {
                obj.put("actual_sig", actualSig);
            }
            return obj;
        }
    }

    private static DisplayState stateFor(int displayId) {
        int key = Math.max(0, displayId);
        DisplayState state = DISPLAYS.get(key);
        if (state == null) {
            DisplayState created = new DisplayState();
            DisplayState existing = DISPLAYS.putIfAbsent(key, created);
            state = existing != null ? existing : created;
        }
        return state;
    }

    static void clear(int displayId) {
        DisplayState state = DISPLAYS.get(Math.max(0, displayId));
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.current = null;
            state.history.clear();
        }
    }

    static long currentRev(int displayId) {
        DisplayState state = DISPLAYS.get(Math.max(0, displayId));
        if (state == null) {
            return 0L;
        }
        synchronized (state) {
            return state.current != null ? state.current.rev : state.revCounter;
        }
    }

    static DisplaySnapshot getSnapshot(int displayId) {
        DisplayState state = DISPLAYS.get(Math.max(0, displayId));
        if (state == null) {
            return null;
        }
        synchronized (state) {
            return state.current;
        }
    }

    static String packageForRev(int displayId, long rev) {
        if (rev <= 0L) {
            return "";
        }
        DisplayState state = DISPLAYS.get(Math.max(0, displayId));
        if (state == null) {
            return "";
        }
        synchronized (state) {
            if (state.current != null && state.current.rev == rev) {
                return state.current.packageName;
            }
            DisplaySnapshot base = state.history.get(rev);
            return base != null ? base.packageName : "";
        }
    }

    /**
     * 为 scroll 快捷动作选择最佳滚动容器：
     * - 指定了 ref 且其裁剪跨度足够（>= 160px）时直接使用该节点外框；
     * - 指定了较小子项 ref 时，自动向上找包含其中心点的最小可见 scrollable 容器；
     * - 未指定 ref 时，选取当前快照中可视面积最大的 scrollable 容器（若无则返回 null 退回全屏）。
     */
    static SnapshotEntry findScrollContainer(int displayId, SnapshotEntry refEntry,
                                             boolean vertical, int screenW, int screenH) {
        int safeW = Math.max(1, screenW);
        int safeH = Math.max(1, screenH);
        if (refEntry != null) {
            Rect clipped = new Rect(refEntry.bounds);
            if (clipped.intersect(0, 0, safeW, safeH)) {
                int span = vertical ? clipped.height() : clipped.width();
                if (span >= 160) {
                    return refEntry;
                }
            }
        }
        DisplaySnapshot snap = getSnapshot(displayId);
        if (snap == null || snap.nodes.isEmpty()) {
            return refEntry;
        }
        if (refEntry != null) {
            SnapshotEntry bestAncestor = null;
            long bestArea = Long.MAX_VALUE;
            for (SnapshotEntry cand : snap.nodes) {
                if (cand == null || !cand.scrollable || !cand.visible) {
                    continue;
                }
                if (!cand.bounds.contains(refEntry.centerX, refEntry.centerY)) {
                    continue;
                }
                Rect clipped = new Rect(cand.bounds);
                if (!clipped.intersect(0, 0, safeW, safeH)) {
                    continue;
                }
                int span = vertical ? clipped.height() : clipped.width();
                if (span < 160) {
                    continue;
                }
                long area = (long) Math.max(1, clipped.width()) * Math.max(1, clipped.height());
                if (area < bestArea) {
                    bestArea = area;
                    bestAncestor = cand;
                }
            }
            return bestAncestor != null ? bestAncestor : refEntry;
        }
        SnapshotEntry largest = null;
        long largestArea = 0L;
        for (SnapshotEntry cand : snap.nodes) {
            if (cand == null || !cand.scrollable || !cand.visible) {
                continue;
            }
            Rect clipped = new Rect(cand.bounds);
            if (!clipped.intersect(0, 0, safeW, safeH)) {
                continue;
            }
            int span = vertical ? clipped.height() : clipped.width();
            if (span < 160 || clipped.width() < 80 || clipped.height() < 80) {
                continue;
            }
            long area = (long) clipped.width() * clipped.height();
            if (area > largestArea) {
                largestArea = area;
                largest = cand;
            }
        }
        return largest;
    }

    static boolean hasSnapshotRev(int displayId, long rev, String currentPkg) {
        if (rev <= 0L) {
            return false;
        }
        DisplayState state = DISPLAYS.get(Math.max(0, displayId));
        if (state == null) {
            return false;
        }
        String safePkg = currentPkg == null ? "" : currentPkg.trim();
        synchronized (state) {
            DisplaySnapshot cur = state.current;
            if (cur == null || !cur.packageName.equals(safePkg)) {
                return false;
            }
            if (cur.rev == rev) {
                return true;
            }
            DisplaySnapshot base = state.history.get(rev);
            return base != null && base.packageName.equals(safePkg);
        }
    }

    static List<DiffEntry> computeDiffBetween(int displayId, long diffFromRev, String currentPkg) {
        if (diffFromRev <= 0L) {
            return null;
        }
        DisplayState state = DISPLAYS.get(Math.max(0, displayId));
        if (state == null) {
            return null;
        }
        String safePkg = currentPkg == null ? "" : currentPkg.trim();
        DisplaySnapshot base;
        DisplaySnapshot cur;
        synchronized (state) {
            cur = state.current;
            if (cur == null || !cur.packageName.equals(safePkg)) {
                return null;
            }
            if (cur.rev == diffFromRev) {
                return Collections.emptyList();
            }
            base = state.history.get(diffFromRev);
            if (base == null || !base.packageName.equals(safePkg)) {
                return null;
            }
        }
        return computeDiff(base.nodes, cur.nodes);
    }

    static JSONArray computeDiffJson(int displayId, long diffFromRev, String currentPkg,
                                     boolean norm) throws JSONException {
        List<DiffEntry> entries = computeDiffBetween(displayId, diffFromRev, currentPkg);
        if (entries == null) {
            return null;
        }
        DisplaySnapshot cur = getSnapshot(displayId);
        int w = cur != null ? cur.screenWidth : 0;
        int h = cur != null ? cur.screenHeight : 0;
        JSONArray arr = new JSONArray();
        for (DiffEntry entry : entries) {
            arr.put(entry.toJson(norm, w, h));
        }
        return arr;
    }

    static String computeDiffText(int displayId, long diffFromRev, String currentPkg,
                                  boolean norm) {
        List<DiffEntry> entries = computeDiffBetween(displayId, diffFromRev, currentPkg);
        if (entries == null) {
            return null;
        }
        DisplaySnapshot cur = getSnapshot(displayId);
        int w = cur != null ? cur.screenWidth : 0;
        int h = cur != null ? cur.screenHeight : 0;
        StringBuilder sb = new StringBuilder();
        for (DiffEntry entry : entries) {
            sb.append(entry.toCompactLine(norm, w, h)).append('\n');
        }
        return sb.toString();
    }

    static SnapshotResult update(int displayId, String pkg, String activity, int screenW,
                                 int screenH, List<TreeWalker.CompactNode> rawNodes) {
        String safePkg = pkg == null ? "" : pkg.trim();
        if (ProtectedPackages.isBlockedOrProtected(safePkg)) {
            clear(displayId);
            DisplaySnapshot empty = new DisplaySnapshot(
                    Math.max(0, displayId), currentRev(displayId), 0L, "", "",
                    screenW, screenH, Collections.emptyList(), Collections.emptyMap(),
                    Collections.emptyMap(), 0, 0);
            return new SnapshotResult(empty, "full", true, "", Collections.emptyList());
        }

        List<TreeWalker.CompactNode> input = rawNodes == null ? Collections.emptyList() : rawNodes;
        // 1. 子树折叠：可点击/长按/可勾选的非滚动容器内的非交互子文本归并至祖先节点。
        IdentityHashMap<TreeWalker.CompactNode, TreeWalker.CompactNode> foldedTo =
                new IdentityHashMap<>();
        IdentityHashMap<TreeWalker.CompactNode, StringBuilder> extraFoldedLabels =
                new IdentityHashMap<>();

        for (TreeWalker.CompactNode cn : input) {
            if (cn == null || cn.actionable || cn.password) {
                continue;
            }
            TreeWalker.CompactNode foldTarget = findFoldableAncestor(cn);
            if (foldTarget != null) {
                foldedTo.put(cn, foldTarget);
                String childLabel = cn.effectiveLabel();
                if (!childLabel.isEmpty()) {
                    String existingAncText = foldTarget.effectiveLabel();
                    if (!containsTextToken(existingAncText, childLabel)) {
                        StringBuilder sb = extraFoldedLabels.get(foldTarget);
                        if (sb == null) {
                            sb = new StringBuilder();
                            extraFoldedLabels.put(foldTarget, sb);
                        }
                        if (sb.length() < MAX_LABEL_LEN && !containsTextToken(sb.toString(), childLabel)) {
                            if (sb.length() > 0) {
                                sb.append(" · ");
                            }
                            int remain = MAX_LABEL_LEN - sb.length();
                            sb.append(childLabel.length() <= remain
                                    ? childLabel : childLabel.substring(0, remain));
                        }
                    }
                }
            }
        }

        List<SnapshotEntry> entries = new ArrayList<>();
        Map<String, SnapshotEntry> byRef = new HashMap<>();
        Map<Integer, SnapshotEntry> bySourceId = new HashMap<>();
        int actionableCount = 0;
        int unlabelledActionableCount = 0;

        int nextId = 1;
        for (TreeWalker.CompactNode cn : input) {
            if (cn == null || foldedTo.containsKey(cn)) {
                continue;
            }
            int numId = nextId++;
            String ref = "@e" + numId;
            String baseLabel = cn.effectiveLabel();
            StringBuilder extra = extraFoldedLabels.get(cn);
            String label = baseLabel;
            if (extra != null && extra.length() > 0) {
                label = baseLabel.isEmpty() ? extra.toString() : (baseLabel + " · " + extra);
            }
            if (label.length() > MAX_LABEL_LEN) {
                label = label.substring(0, MAX_LABEL_LEN);
            }
            String role = cn.roleTag();
            String structKey = computeStructKey(cn.pkg, cn.className, cn.viewId, cn.bounds,
                    cn.centerX, cn.centerY);
            int stateFlags = stateFlags(cn);
            String sig = computeSig(cn.pkg, cn.className, label, cn.viewId, cn.bounds,
                    cn.centerX, cn.centerY, stateFlags);
            SnapshotEntry entry = new SnapshotEntry(
                    numId, ref, sig, structKey, cn.id, cn.windowId, cn.pkg, role, label,
                    cn.text, cn.desc, cn.agg, cn.className, cn.viewId, cn.bounds,
                    cn.centerX, cn.centerY, cn.clickable, cn.longClickable, cn.editable,
                    cn.scrollable, cn.checkable, cn.checked, cn.selected, cn.enabled,
                    cn.visible, cn.password, cn.actionable);
            entries.add(entry);
            byRef.put(ref, entry);
            bySourceId.put(cn.id, entry);

            if (cn.actionable) {
                actionableCount++;
                if (label.isEmpty()) {
                    unlabelledActionableCount++;
                }
            }
        }

        // 将被折叠子节点的 sourceId 映射至宿主条目，便于调用方关联 ref/sig。
        for (Map.Entry<TreeWalker.CompactNode, TreeWalker.CompactNode> pair : foldedTo.entrySet()) {
            SnapshotEntry parentEntry = bySourceId.get(pair.getValue().id);
            if (parentEntry != null) {
                bySourceId.put(pair.getKey().id, parentEntry);
            }
        }

        String safeActivity = activity == null ? "" : activity;
        DisplayState state = stateFor(displayId);
        synchronized (state) {
            DisplaySnapshot prev = state.current;
            boolean samePackage = prev != null && prev.packageName.equals(safePkg);
            boolean unchanged = samePackage
                    && prev.activity.equals(safeActivity)
                    && prev.screenWidth == screenW
                    && prev.screenHeight == screenH
                    && areEntriesIdentical(prev.nodes, entries);
            if (unchanged) {
                String compactText = buildCompactText(prev.nodes, false, screenW, screenH);
                return new SnapshotResult(prev, "diff", false, compactText,
                        Collections.emptyList());
            }
            List<DiffEntry> diff = samePackage
                    ? computeDiff(prev.nodes, entries)
                    : Collections.emptyList();
            long prevRev = prev != null ? prev.rev : 0L;
            long rev = ++state.revCounter;
            DisplaySnapshot snapshot = new DisplaySnapshot(
                    Math.max(0, displayId), rev, prevRev, safePkg, safeActivity, screenW, screenH,
                    entries, byRef, bySourceId, actionableCount, unlabelledActionableCount);
            state.current = snapshot;
            state.history.put(rev, snapshot);
            String mode = samePackage ? "diff" : "full";
            String compactText = buildCompactText(snapshot.nodes, false, screenW, screenH);
            return new SnapshotResult(snapshot, mode, !samePackage, compactText, diff);
        }
    }

    private static boolean areEntriesIdentical(List<SnapshotEntry> a, List<SnapshotEntry> b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            SnapshotEntry ea = a.get(i);
            SnapshotEntry eb = b.get(i);
            if (!ea.sig.equals(eb.sig)
                    || !ea.structKey.equals(eb.structKey)
                    || !ea.label.equals(eb.label)
                    || !ea.bounds.equals(eb.bounds)
                    || ea.actionable != eb.actionable
                    || ea.clickable != eb.clickable
                    || ea.longClickable != eb.longClickable
                    || ea.editable != eb.editable
                    || ea.scrollable != eb.scrollable
                    || ea.checkable != eb.checkable
                    || ea.checked != eb.checked
                    || ea.selected != eb.selected
                    || ea.enabled != eb.enabled
                    || ea.password != eb.password) {
                return false;
            }
        }
        return true;
    }

    static ResolvedRef resolve(int displayId, String rawRef, long expectedRev, String expectedSig) {
        String normRef = normalizeRef(rawRef);
        if (normRef.isEmpty()) {
            return ResolvedRef.error("invalid_ref", rawRef, currentRev(displayId), expectedSig);
        }
        DisplayState state = DISPLAYS.get(Math.max(0, displayId));
        DisplaySnapshot snapshot;
        if (state == null) {
            return ResolvedRef.error("no_cached_snapshot", normRef, 0L, expectedSig);
        }
        synchronized (state) {
            snapshot = state.current;
        }
        if (snapshot == null) {
            return ResolvedRef.error("no_cached_snapshot", normRef, currentRev(displayId), expectedSig);
        }
        SnapshotEntry entry = snapshot.byRef.get(normRef);
        if (expectedRev > 0L && expectedRev != snapshot.rev) {
            return ResolvedRef.stale(normRef, expectedRev, snapshot.rev, expectedSig,
                    entry != null ? entry.sig : "", entry);
        }
        if (entry == null) {
            return ResolvedRef.error("ref_not_found", normRef, snapshot.rev, expectedSig);
        }
        if (expectedSig != null && !expectedSig.trim().isEmpty()
                && !expectedSig.trim().equalsIgnoreCase(entry.sig)) {
            return ResolvedRef.stale(normRef, expectedRev, snapshot.rev, expectedSig.trim(),
                    entry.sig, entry);
        }
        return ResolvedRef.ok(entry, snapshot.rev, snapshot.packageName);
    }

    static String normalizeRef(String rawRef) {
        if (rawRef == null) {
            return "";
        }
        String s = rawRef.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("@e")) {
            s = s.substring(2);
        } else if (s.startsWith("e")) {
            s = s.substring(1);
        } else {
            return "";
        }
        if (s.isEmpty()) {
            return "";
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return "";
            }
        }
        try {
            int n = Integer.parseInt(s);
            return n > 0 ? ("@e" + n) : "";
        } catch (NumberFormatException ignored) {
            return "";
        }
    }

    private static TreeWalker.CompactNode findFoldableAncestor(TreeWalker.CompactNode cn) {
        TreeWalker.CompactNode cur = cn.parent;
        for (int hop = 0; hop < 8 && cur != null; hop++, cur = cur.parent) {
            if (cur.password || cur.scrollable) {
                continue;
            }
            if (cur.clickable || cur.longClickable || cur.checkable) {
                if (cur.bounds.contains(cn.bounds)
                        || Rect.intersects(cur.bounds, cn.bounds)) {
                    return cur;
                }
            }
        }
        return null;
    }

    private static boolean containsTextToken(String haystack, String needle) {
        if (haystack == null || needle == null || needle.isEmpty()) {
            return false;
        }
        return haystack.contains(needle);
    }

    private static String buildCompactText(List<SnapshotEntry> nodes, boolean norm,
                                           int screenW, int screenH) {
        StringBuilder sb = new StringBuilder();
        for (SnapshotEntry entry : nodes) {
            sb.append(entry.toCompactLine(norm, screenW, screenH)).append('\n');
        }
        return sb.toString();
    }

    private static List<DiffEntry> computeDiff(List<SnapshotEntry> prev,
                                               List<SnapshotEntry> curr) {
        Map<String, Deque<Integer>> prevBySig = new HashMap<>();
        for (int i = 0; i < prev.size(); i++) {
            String sig = prev.get(i).sig;
            Deque<Integer> q = prevBySig.get(sig);
            if (q == null) {
                q = new ArrayDeque<>();
                prevBySig.put(sig, q);
            }
            q.addLast(i);
        }

        boolean[] prevMatched = new boolean[prev.size()];
        boolean[] currMatched = new boolean[curr.size()];

        // Pass 1: 精确 sig 匹配（未发生变化）。
        for (int j = 0; j < curr.size(); j++) {
            Deque<Integer> q = prevBySig.get(curr.get(j).sig);
            if (q != null && !q.isEmpty()) {
                int pi = q.removeFirst();
                prevMatched[pi] = true;
                currMatched[j] = true;
            }
        }

        // Pass 2: 结构键匹配（同位置控件文本/选中态变化 -> ~）。
        Map<String, Deque<Integer>> prevByStruct = new HashMap<>();
        for (int i = 0; i < prev.size(); i++) {
            if (prevMatched[i]) {
                continue;
            }
            String sk = prev.get(i).structKey;
            Deque<Integer> q = prevByStruct.get(sk);
            if (q == null) {
                q = new ArrayDeque<>();
                prevByStruct.put(sk, q);
            }
            q.addLast(i);
        }

        List<DiffEntry> diff = new ArrayList<>();
        for (int j = 0; j < curr.size(); j++) {
            if (currMatched[j]) {
                continue;
            }
            Deque<Integer> q = prevByStruct.get(curr.get(j).structKey);
            if (q != null && !q.isEmpty()) {
                int pi = q.removeFirst();
                prevMatched[pi] = true;
                currMatched[j] = true;
                diff.add(new DiffEntry("~", curr.get(j)));
            }
        }

        // Pass 3: 移除 (-) 与新增 (+)。
        for (int i = 0; i < prev.size(); i++) {
            if (!prevMatched[i]) {
                diff.add(new DiffEntry("-", prev.get(i)));
            }
        }
        for (int j = 0; j < curr.size(); j++) {
            if (!currMatched[j]) {
                diff.add(new DiffEntry("+", curr.get(j)));
            }
        }
        return diff;
    }

    private static int stateFlags(TreeWalker.CompactNode cn) {
        int f = 0;
        if (cn.clickable) f |= 1;
        if (cn.longClickable) f |= 2;
        if (cn.editable) f |= 4;
        if (cn.scrollable) f |= 8;
        if (cn.checkable) f |= 16;
        if (cn.checked) f |= 32;
        if (cn.selected) f |= 64;
        if (cn.enabled) f |= 128;
        if (cn.password) f |= 256;
        return f;
    }

    private static String computeStructKey(String pkg, String className, String viewId,
                                           Rect bounds, int cx, int cy) {
        return (pkg == null ? "" : pkg) + "|"
                + (className == null ? "" : className) + "|"
                + (viewId == null ? "" : viewId) + "|"
                + (bounds.left >> 2) + "," + (bounds.top >> 2) + ","
                + (bounds.right >> 2) + "," + (bounds.bottom >> 2) + "|"
                + (cx >> 2) + "," + (cy >> 2);
    }

    static String computeSig(String pkg, String className, String label, String viewId,
                             Rect bounds, int cx, int cy, int flags) {
        int qL = bounds == null ? 0 : (bounds.left >> 2);
        int qT = bounds == null ? 0 : (bounds.top >> 2);
        int qR = bounds == null ? 0 : (bounds.right >> 2);
        int qB = bounds == null ? 0 : (bounds.bottom >> 2);
        int h = 0x811c9dc5;
        h = fnv1a(h, pkg);
        h = fnv1a(h, "|");
        h = fnv1a(h, className);
        h = fnv1a(h, "|");
        h = fnv1a(h, label);
        h = fnv1a(h, "|");
        h = fnv1a(h, viewId);
        h = fnv1aInt(h, qL);
        h = fnv1aInt(h, qT);
        h = fnv1aInt(h, qR);
        h = fnv1aInt(h, qB);
        h = fnv1aInt(h, cx >> 2);
        h = fnv1aInt(h, cy >> 2);
        h = fnv1aInt(h, flags);
        return String.format(Locale.ROOT, "%08x", h);
    }

    private static int fnv1a(int h, String s) {
        if (s == null) {
            return h;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            h ^= (c & 0xff);
            h *= 0x01000193;
            if ((c >>> 8) != 0) {
                h ^= ((c >>> 8) & 0xff);
                h *= 0x01000193;
            }
        }
        return h;
    }

    private static int fnv1aInt(int h, int v) {
        h ^= (v & 0xff);
        h *= 0x01000193;
        h ^= ((v >>> 8) & 0xff);
        h *= 0x01000193;
        h ^= ((v >>> 16) & 0xff);
        h *= 0x01000193;
        h ^= ((v >>> 24) & 0xff);
        h *= 0x01000193;
        return h;
    }
}
