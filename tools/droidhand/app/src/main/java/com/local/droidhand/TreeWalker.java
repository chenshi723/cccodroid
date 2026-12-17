package com.local.droidhand;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 无障碍树遍历与文本查找：
 * - 单遍后序归约（避免 aggregateChildText 二次遍历，跳过 scrollable 容器聚合）；
 * - 受 TraversalGuard 深度 / 总节点数 / 超时 / 取消边界控制；
 * - collectFromRoot 优先走 findAccessibilityNodeInfosByText 快路径，未命中回退全树遍历；
 * - 支持服务端原生 norm / actionable / brief 与 CompactNode 语义紧凑输出；
 * - 检查根节点自身及 !raw 下的屏幕可见交集，输出 long_clickable 与 selected/checked 状态。
 */
final class TreeWalker {

    private static final int MAX_AGG_LEN = 100;
    private static final TwoLevelSummary EMPTY_SUMMARY = new TwoLevelSummary("", "");

    private TreeWalker() {
    }

    static final class CompactNode {
        int id;
        final int windowId;
        final String pkg;
        final String text;
        final String rawText;
        final String desc;
        String agg;
        final String className;
        final String viewId;
        final Rect bounds;
        final int centerX;
        final int centerY;
        final boolean hasArea;
        final boolean visible;
        final boolean clickable;
        final boolean longClickable;
        final boolean editable;
        final boolean scrollable;
        final boolean checkable;
        final boolean checked;
        final boolean selected;
        final boolean enabled;
        final boolean password;
        final boolean actionable;
        final List<String> actions;
        final int depth;
        CompactNode parent;

        CompactNode(int id, int windowId, String pkg, String text, String rawText, String desc,
                    String agg, String className, String viewId, Rect bounds,
                    boolean hasArea, boolean visible, boolean clickable, boolean longClickable,
                    boolean editable, boolean scrollable, boolean checkable, boolean checked,
                    boolean selected, boolean enabled, boolean password, boolean actionable,
                    List<String> actions, int depth, CompactNode parent) {
            this.id = id;
            this.windowId = windowId;
            this.pkg = pkg == null ? "" : pkg;
            this.text = text == null ? "" : text;
            this.rawText = rawText == null ? "" : rawText;
            this.desc = desc == null ? "" : desc;
            this.agg = agg == null ? "" : agg;
            this.className = className == null ? "" : className;
            this.viewId = viewId == null ? "" : viewId;
            this.bounds = bounds == null ? new Rect() : new Rect(bounds);
            this.centerX = this.bounds.centerX();
            this.centerY = this.bounds.centerY();
            this.hasArea = hasArea;
            this.visible = visible;
            this.clickable = clickable;
            this.longClickable = longClickable;
            this.editable = editable;
            this.scrollable = scrollable;
            this.checkable = checkable;
            this.checked = checked;
            this.selected = selected;
            this.enabled = enabled;
            this.password = password;
            this.actionable = actionable;
            this.actions = actions == null ? Collections.emptyList() : actions;
            this.depth = depth;
            this.parent = parent;
        }

        String effectiveLabel() {
            if (!text.isEmpty()) {
                return text;
            }
            if (!desc.isEmpty()) {
                return desc;
            }
            return agg;
        }

        String roleTag() {
            if (editable) {
                return "input";
            }
            if (checkable) {
                return "chk";
            }
            if (clickable || longClickable) {
                return "btn";
            }
            if (scrollable) {
                return "list";
            }
            if (!effectiveLabel().isEmpty()) {
                return "txt";
            }
            if (className.contains("Image")) {
                return "img";
            }
            return "node";
        }
    }

    private static final class TwoLevelSummary {
        final String own;
        final String childrenOwn;

        TwoLevelSummary(String own, String childrenOwn) {
            this.own = own;
            this.childrenOwn = childrenOwn;
        }
    }

    static final class NodeMatch {
        final AccessibilityNodeInfo node;
        final int windowId;
        final String packageName;
        final Rect windowBounds;

        NodeMatch(AccessibilityNodeInfo node, int windowId, String packageName, Rect windowBounds) {
            this.node = node;
            this.windowId = windowId;
            this.packageName = packageName == null ? "" : packageName;
            this.windowBounds = windowBounds == null ? new Rect() : new Rect(windowBounds);
        }
    }

    static void walkTree(AccessibilityNodeInfo node, int windowId, String pkg, Rect windowBounds,
                         JSONArray nodes, int[] produced, StringBuilder text, int level, int limit,
                         int maxDepth, Set<String> seen, boolean raw, boolean multi,
                         boolean textOnly, TraversalGuard guard) throws JSONException {
        if (node == null || produced[0] >= limit || level > maxDepth) {
            return;
        }
        int remaining = Math.max(0, limit - produced[0]);
        List<CompactNode> collected = new ArrayList<>();
        walkNode(node, windowId, pkg, windowBounds, collected, remaining, maxDepth, seen, raw,
                !textOnly, guard, level, null);
        for (CompactNode cn : collected) {
            int index = ++produced[0];
            cn.id = index;
            if (!textOnly && nodes != null) {
                nodes.put(compactNodeToJson(cn, index, raw, multi, false, 0, 0, null, null));
            }
            if (!cn.text.isEmpty() || !cn.agg.isEmpty() || cn.actionable) {
                appendTextLine(text, index, windowId, multi, cn.text, cn.agg, cn.clickable,
                        cn.longClickable, cn.editable, cn.scrollable, cn.checkable, cn.checked,
                        cn.selected, cn.enabled, cn.bounds, cn.hasArea, cn.visible);
            }
        }
    }

    static void walkCompact(AccessibilityNodeInfo node, int windowId, String pkg, Rect windowBounds,
                            List<CompactNode> out, int limit, int maxDepth, Set<String> seen,
                            boolean raw, boolean needActions, TraversalGuard guard) {
        if (node == null || out == null || out.size() >= limit) {
            return;
        }
        walkNode(node, windowId, pkg, windowBounds, out, limit, maxDepth, seen, raw,
                needActions, guard, 0, null);
        for (int i = 0; i < out.size(); i++) {
            out.get(i).id = i + 1;
        }
    }

    private static TwoLevelSummary walkNode(AccessibilityNodeInfo node, int windowId, String pkg,
                                            Rect windowBounds, List<CompactNode> out, int limit,
                                            int maxDepth, Set<String> seen, boolean raw,
                                            boolean needActions, TraversalGuard guard, int level,
                                            CompactNode parentReported) {
        if (node == null || level > maxDepth) {
            return EMPTY_SUMMARY;
        }
        if (guard != null && !guard.checkAndEnter(level)) {
            return EMPTY_SUMMARY;
        }
        boolean atLimit = out.size() >= limit;

        boolean password = safeIsPassword(node);
        boolean clickable = safeIsClickable(node);
        boolean longClickable = safeIsLongClickable(node);
        boolean editable = safeIsEditable(node);
        boolean scrollable = safeIsScrollable(node);
        boolean checkable = safeIsCheckable(node);
        boolean checked = safeIsChecked(node);
        boolean selected = safeIsSelected(node);
        boolean enabled = safeIsEnabled(node);
        boolean visible = safeIsVisibleToUser(node);

        String rawText = password ? "" : trim(safeGetText(node), 300);
        String desc = password ? "" : trim(safeGetContentDesc(node), 200);
        String label = password ? "[PASSWORD]" : (rawText.isEmpty() ? desc : rawText);
        String ownShort = password ? "" : (rawText.isEmpty() ? trim(desc, 80) : trim(rawText, 80));

        Rect bounds = new Rect();
        safeGetBoundsInScreen(node, bounds);
        boolean ordered = bounds.right >= bounds.left && bounds.bottom >= bounds.top;
        boolean hasArea = bounds.width() > 0 && bounds.height() > 0;
        boolean hasText = label.length() > 0;
        boolean actionable = clickable || longClickable || editable || scrollable || checkable;

        boolean onScreen;
        if (hasArea) {
            onScreen = Rect.intersects(bounds, windowBounds);
        } else {
            onScreen = windowBounds.contains(bounds.left, bounds.top);
        }

        boolean report = !atLimit && (raw || (ordered && onScreen && (hasText || (actionable && hasArea))));
        boolean needAgg = report && !password && !hasText && actionable && !scrollable;

        CompactNode currentNode = null;
        int reservedSlot = -1;
        CompactNode nextParent = parentReported;

        if (report) {
            String cls = simpleClass(node);
            if (!needAgg) {
                String dedupe = buildDedupeKey(windowId, label, "", bounds, clickable,
                        longClickable, editable, checkable, checked, selected, cls);
                if (raw || seen.add(dedupe)) {
                    String view = viewId(node);
                    List<String> actions = needActions ? actionNameList(node) : Collections.emptyList();
                    currentNode = new CompactNode(out.size() + 1, windowId, pkg, label, rawText,
                            desc, "", cls, view, bounds, hasArea, visible, clickable, longClickable,
                            editable, scrollable, checkable, checked, selected, enabled, password,
                            actionable, actions, level, parentReported);
                    out.add(currentNode);
                    nextParent = currentNode;
                }
            } else {
                String view = viewId(node);
                List<String> actions = needActions ? actionNameList(node) : Collections.emptyList();
                currentNode = new CompactNode(out.size() + 1, windowId, pkg, label, rawText,
                        desc, "", cls, view, bounds, hasArea, visible, clickable, longClickable,
                        editable, scrollable, checkable, checked, selected, enabled, password,
                        actionable, actions, level, parentReported);
                reservedSlot = out.size();
                out.add(currentNode);
                nextParent = currentNode;
            }
        }

        StringBuilder aggBuf = needAgg ? new StringBuilder() : null;
        StringBuilder directChildrenBuf = new StringBuilder();

        if (!password && out.size() < limit) {
            int children;
            try {
                children = node.getChildCount();
            } catch (Throwable ignored) {
                children = 0;
            }
            for (int i = 0; i < children && out.size() < limit; i++) {
                if (guard != null) {
                    guard.throwIfCancelled();
                    if (guard.shouldStopSoft()) {
                        break;
                    }
                }
                AccessibilityNodeInfo child = null;
                try {
                    child = node.getChild(i);
                    if (child != null) {
                        TwoLevelSummary childSummary = walkNode(child, windowId, pkg, windowBounds,
                                out, limit, maxDepth, seen, raw, needActions, guard, level + 1,
                                nextParent);
                        if (childSummary != null) {
                            appendSummaryToken(directChildrenBuf, childSummary.own, MAX_AGG_LEN);
                            if (aggBuf != null && aggBuf.length() < MAX_AGG_LEN) {
                                appendSummaryToken(aggBuf, childSummary.own, MAX_AGG_LEN);
                                appendSummaryToken(aggBuf, childSummary.childrenOwn, MAX_AGG_LEN);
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

        if (needAgg && currentNode != null) {
            String agg = aggBuf == null ? "" : aggBuf.toString().trim();
            currentNode.agg = agg;
            String dedupe = buildDedupeKey(windowId, label, agg, bounds, clickable, longClickable,
                    editable, checkable, checked, selected, currentNode.className);
            if (!raw && !seen.add(dedupe)) {
                if (reservedSlot >= 0 && reservedSlot < out.size()
                        && out.get(reservedSlot) == currentNode) {
                    out.remove(reservedSlot);
                    for (int j = reservedSlot; j < out.size(); j++) {
                        CompactNode descNode = out.get(j);
                        if (descNode.parent == currentNode) {
                            descNode.parent = parentReported;
                        }
                    }
                }
            }
        }

        if (password || scrollable) {
            return new TwoLevelSummary(ownShort, "");
        }
        return new TwoLevelSummary(ownShort, directChildrenBuf.toString().trim());
    }

    private static String buildDedupeKey(int windowId, String label, String agg, Rect bounds,
                                         boolean clickable, boolean longClickable,
                                         boolean editable, boolean checkable, boolean checked,
                                         boolean selected, String cls) {
        return windowId + "|" + label + "|" + agg + "|" + bounds.left + ","
                + bounds.top + "," + bounds.right + "," + bounds.bottom + "|"
                + clickable + "|" + longClickable + "|" + editable + "|"
                + checkable + "|" + checked + "|" + selected + "|" + cls;
    }

    private static void appendSummaryToken(StringBuilder sb, String value, int maxLen) {
        if (value == null || value.isEmpty() || sb.length() >= maxLen) {
            return;
        }
        if (sb.length() > 0) {
            sb.append(' ');
        }
        int remaining = maxLen - sb.length();
        if (value.length() <= remaining) {
            sb.append(value);
        } else {
            sb.append(value, 0, remaining);
        }
    }

    static int pxToNorm(int value, int size) {
        if (size <= 1) {
            return 0;
        }
        int norm = Math.round((value * 1000.0f) / (size - 1));
        return Math.max(0, Math.min(1000, norm));
    }

    static List<CompactNode> filterActionable(List<CompactNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return Collections.emptyList();
        }
        List<CompactNode> filtered = new ArrayList<>();
        for (CompactNode node : nodes) {
            if (node != null && node.actionable) {
                filtered.add(node);
            }
        }
        return filtered;
    }

    static JSONObject compactNodeToJson(CompactNode cn, int index, boolean raw, boolean multi,
                                        boolean norm, int screenW, int screenH,
                                        String ref, String sig) throws JSONException {
        JSONObject item = new JSONObject();
        item.put("id", index);
        if (ref != null && !ref.isEmpty()) {
            item.put("ref", ref);
        }
        if (sig != null && !sig.isEmpty()) {
            item.put("sig", sig);
        }
        if (raw || multi) {
            item.put("window", cn.windowId);
            item.put("pkg", cn.pkg);
        }
        if (!cn.text.isEmpty()) {
            item.put("text", cn.text);
        }
        if (!cn.desc.isEmpty()) {
            item.put("desc", cn.desc);
        }
        if (!cn.agg.isEmpty()) {
            item.put("agg", cn.agg);
        }
        if (!cn.className.isEmpty()) {
            item.put("class", cn.className);
        }
        if (!cn.viewId.isEmpty()) {
            item.put("view", cn.viewId);
        }
        item.put("bounds", new JSONArray().put(cn.bounds.left).put(cn.bounds.top)
                .put(cn.bounds.right).put(cn.bounds.bottom));
        item.put("center", new JSONArray().put(cn.centerX).put(cn.centerY));
        if (norm && screenW > 0 && screenH > 0) {
            item.put("norm_center", new JSONArray()
                    .put(pxToNorm(cn.centerX, screenW))
                    .put(pxToNorm(cn.centerY, screenH)));
            item.put("norm_bounds", new JSONArray()
                    .put(pxToNorm(cn.bounds.left, screenW))
                    .put(pxToNorm(cn.bounds.top, screenH))
                    .put(pxToNorm(cn.bounds.right, screenW))
                    .put(pxToNorm(cn.bounds.bottom, screenH)));
        }
        if (raw) {
            item.put("area", cn.hasArea);
            item.put("visible", cn.visible);
        } else if (!cn.visible) {
            item.put("visible", false);
        }
        if (cn.clickable) {
            item.put("clickable", true);
        }
        if (cn.longClickable) {
            item.put("long_clickable", true);
        }
        if (cn.editable) {
            item.put("editable", true);
        }
        if (cn.scrollable) {
            item.put("scrollable", true);
        }
        if (cn.checkable) {
            item.put("checkable", true);
            item.put("checked", cn.checked);
        }
        if (cn.selected) {
            item.put("selected", true);
        }
        if (!cn.enabled) {
            item.put("enabled", false);
        }
        if (cn.password) {
            item.put("password", true);
        }
        if (!cn.actions.isEmpty()) {
            JSONArray actions = new JSONArray();
            for (String act : cn.actions) {
                actions.put(act);
            }
            item.put("actions", actions);
        }
        return item;
    }

    static void appendFormattedLine(StringBuilder text, CompactNode cn, int index, boolean multi,
                                    boolean norm, boolean brief, int screenW, int screenH) {
        if (cn == null) {
            return;
        }
        if (cn.text.isEmpty() && cn.agg.isEmpty() && !cn.actionable) {
            return;
        }
        text.append('[').append(index).append(']');
        if (multi) {
            text.append("[w").append(cn.windowId).append(']');
        }
        if (!cn.text.isEmpty()) {
            text.append(" \"").append(cn.text.replace('\n', ' ').replace('"', '\'')).append('"');
        }
        if (!cn.agg.isEmpty()) {
            text.append(" 子文本=\"").append(cn.agg.replace('\n', ' ').replace('"', '\'')).append('"');
        }
        if (cn.clickable) {
            text.append(" 可点击");
        }
        if (cn.longClickable) {
            text.append(" 可长按");
        }
        if (cn.editable) {
            text.append(" 可输入");
        }
        if (cn.scrollable) {
            text.append(" 可滚动");
        }
        if (cn.checkable) {
            text.append(cn.checked ? " 已勾选" : " 未勾选");
        }
        if (cn.selected) {
            text.append(" 已选中");
        }
        if (!cn.enabled) {
            text.append(" 已禁用");
        }
        if (!cn.visible) {
            text.append(" 不可见");
        }
        if (!cn.hasArea) {
            text.append(" 无面积");
        }
        int cx = (norm && screenW > 0) ? pxToNorm(cn.centerX, screenW) : cn.centerX;
        int cy = (norm && screenH > 0) ? pxToNorm(cn.centerY, screenH) : cn.centerY;
        text.append(" 中心=(").append(cx).append(',').append(cy).append(')');
        if (!brief) {
            int l = (norm && screenW > 0) ? pxToNorm(cn.bounds.left, screenW) : cn.bounds.left;
            int t = (norm && screenH > 0) ? pxToNorm(cn.bounds.top, screenH) : cn.bounds.top;
            int r = (norm && screenW > 0) ? pxToNorm(cn.bounds.right, screenW) : cn.bounds.right;
            int b = (norm && screenH > 0) ? pxToNorm(cn.bounds.bottom, screenH) : cn.bounds.bottom;
            text.append(" 区域=(").append(l).append(',').append(t).append(',')
                    .append(r).append(',').append(b).append(')');
        }
        text.append('\n');
    }

    static void collectFromRoot(WindowCollector.WindowEntry entry, String query, boolean exact,
                                boolean raw, List<NodeMatch> out, int cap, TraversalGuard guard) {
        if (entry == null || entry.root == null || out.size() >= cap) {
            return;
        }
        if (guard != null) {
            guard.throwIfCancelled();
        }
        if (query != null && !query.isEmpty()) {
            int before = out.size();
            List<AccessibilityNodeInfo> fastNodes = null;
            boolean[] ownershipTransferred = null;
            try {
                fastNodes = entry.root.findAccessibilityNodeInfosByText(query);
                if (guard != null) {
                    guard.throwIfCancelled();
                }
                if (fastNodes != null && !fastNodes.isEmpty()) {
                    ownershipTransferred = new boolean[fastNodes.size()];
                    for (int i = 0; i < fastNodes.size(); i++) {
                        if (out.size() >= cap) {
                            break;
                        }
                        AccessibilityNodeInfo candidate = fastNodes.get(i);
                        if (candidate == null || safeIsPassword(candidate)) {
                            continue;
                        }
                        Rect bounds = new Rect();
                        safeGetBoundsInScreen(candidate, bounds);
                        boolean ordered = bounds.right >= bounds.left
                                && bounds.bottom >= bounds.top;
                        boolean hasArea = bounds.width() > 0 && bounds.height() > 0;
                        boolean onScreen = hasArea
                                ? Rect.intersects(bounds, entry.bounds)
                                : entry.bounds.contains(bounds.left, bounds.top);
                        if (raw || (ordered && onScreen)) {
                            String text = WindowCollector.str(safeGetText(candidate));
                            String desc = WindowCollector.str(safeGetContentDesc(candidate));
                            if (matchesText(text, query, exact)
                                    || matchesText(desc, query, exact)) {
                                if (candidate == entry.root) {
                                    AccessibilityNodeInfo copy =
                                            AccessibilityNodeInfo.obtain(candidate);
                                    if (copy != null) {
                                        out.add(new NodeMatch(copy, entry.id,
                                                entry.packageName, entry.bounds));
                                    }
                                } else {
                                    out.add(new NodeMatch(candidate, entry.id,
                                            entry.packageName, entry.bounds));
                                    ownershipTransferred[i] = true;
                                }
                            }
                        }
                    }
                }
            } catch (TraversalGuard.TraversalAbortedException abort) {
                throw abort;
            } catch (Throwable ignored) {
            } finally {
                if (fastNodes != null) {
                    for (int i = 0; i < fastNodes.size(); i++) {
                        if (ownershipTransferred == null || !ownershipTransferred[i]) {
                            AccessibilityNodeInfo candidate = fastNodes.get(i);
                            if (candidate != null && candidate != entry.root) {
                                WindowCollector.safeRecycle(candidate);
                            }
                        }
                    }
                }
            }
            if (out.size() > before) {
                return;
            }
        }
        collectMatches(entry.root, entry.id, entry.packageName, entry.bounds, query, exact,
                raw, out, cap, guard, 0);
        if (guard != null) {
            guard.throwIfCancelled();
        }
    }

    /**
     * 递归查找匹配节点。
     * 返回 true 表示调用方传入的 {@code node} 已被放入 {@code out}（所有权已转移，调用方不可回收）；
     * depth==0 为 WindowEntry 持有的 root，命中时复制一份加入 {@code out}，自身仍返回 false。
     * 一旦 out.add(...) 执行成功，此方法绝不再向外抛出异常。
     */
    static boolean collectMatches(AccessibilityNodeInfo node, int windowId, String pkg,
                                  Rect windowBounds, String query, boolean exact, boolean raw,
                                  List<NodeMatch> out, int cap, TraversalGuard guard, int depth) {
        if (node == null || out.size() >= cap) {
            return false;
        }
        if (guard != null) {
            try {
                if (!guard.checkAndEnter(depth)) {
                    return false;
                }
            } catch (TraversalGuard.TraversalAbortedException abort) {
                return false;
            }
        }
        if (safeIsPassword(node)) {
            return false;
        }

        boolean ownedByOut = false;
        try {
            Rect bounds = new Rect();
            safeGetBoundsInScreen(node, bounds);
            boolean ordered = bounds.right >= bounds.left && bounds.bottom >= bounds.top;
            boolean hasArea = bounds.width() > 0 && bounds.height() > 0;
            boolean onScreen = hasArea
                    ? Rect.intersects(bounds, windowBounds)
                    : windowBounds.contains(bounds.left, bounds.top);

            if (raw || (ordered && onScreen)) {
                String text = WindowCollector.str(safeGetText(node));
                String desc = WindowCollector.str(safeGetContentDesc(node));
                boolean self = matchesText(text, query, exact)
                        || matchesText(desc, query, exact);
                if (!self && text.isEmpty() && desc.isEmpty() && safeIsClickable(node)) {
                    self = matchesText(aggregateChildText(node, 1, 100, guard), query, exact);
                }
                if (self) {
                    if (depth == 0) {
                        AccessibilityNodeInfo copy = AccessibilityNodeInfo.obtain(node);
                        if (copy != null) {
                            out.add(new NodeMatch(copy, windowId, pkg, windowBounds));
                        }
                    } else {
                        out.add(new NodeMatch(node, windowId, pkg, windowBounds));
                        ownedByOut = true;
                    }
                }
            }
        } catch (Throwable ignored) {
            return ownedByOut;
        }

        if (out.size() >= cap) {
            return ownedByOut;
        }
        if (guard != null && (guard.isCancelled() || guard.isTimedOut())) {
            return ownedByOut;
        }

        int children;
        try {
            children = node.getChildCount();
        } catch (Throwable ignored) {
            return ownedByOut;
        }
        for (int i = 0; i < children && out.size() < cap; i++) {
            if (guard != null && (guard.isCancelled() || guard.isTimedOut())) {
                break;
            }
            AccessibilityNodeInfo child = null;
            boolean childOwnedByOut = false;
            try {
                child = node.getChild(i);
                if (child != null) {
                    childOwnedByOut = collectMatches(child, windowId, pkg, windowBounds, query,
                            exact, raw, out, cap, guard, depth + 1);
                }
            } catch (Throwable ignored) {
            } finally {
                if (child != null && !childOwnedByOut) {
                    WindowCollector.safeRecycle(child);
                }
            }
        }
        return ownedByOut;
    }

    static JSONObject matchToJson(NodeMatch match, int index) throws JSONException {
        AccessibilityNodeInfo node = match.node;
        boolean password = safeIsPassword(node);
        Rect bounds = new Rect();
        safeGetBoundsInScreen(node, bounds);
        JSONObject item = new JSONObject();
        item.put("id", index);
        item.put("window", match.windowId);
        item.put("package", match.packageName);
        String text = password ? "[PASSWORD]" : trim(safeGetText(node), 300);
        String desc = password ? "" : trim(safeGetContentDesc(node), 200);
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
        if (safeIsClickable(node)) {
            item.put("clickable", true);
        }
        if (safeIsLongClickable(node)) {
            item.put("long_clickable", true);
        }
        if (safeIsEditable(node)) {
            item.put("editable", true);
        }
        if (safeIsCheckable(node)) {
            item.put("checkable", true);
            item.put("checked", safeIsChecked(node));
        }
        if (safeIsSelected(node)) {
            item.put("selected", true);
        }
        if (password) {
            item.put("password", true);
        }
        return item;
    }

    static void recycleMatches(List<NodeMatch> matches) {
        if (matches == null) {
            return;
        }
        for (NodeMatch match : matches) {
            if (match != null) {
                WindowCollector.safeRecycle(match.node);
            }
        }
    }

    static void appendTextLine(StringBuilder text, int index, int windowId, boolean multi,
                               String label, String agg, boolean clickable, boolean longClickable,
                               boolean editable, boolean scrollable, boolean checkable,
                               boolean checked, boolean selected, boolean enabled, Rect bounds,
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
        if (longClickable) {
            text.append(" 可长按");
        }
        if (editable) {
            text.append(" 可输入");
        }
        if (scrollable) {
            text.append(" 可滚动");
        }
        if (checkable) {
            text.append(checked ? " 已勾选" : " 未勾选");
        }
        if (selected) {
            text.append(" 已选中");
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

    static String aggregateChildText(AccessibilityNodeInfo node, int maxDepth, int maxLen,
                                       TraversalGuard guard) {
        StringBuilder out = new StringBuilder();
        collectChildText(node, 0, maxDepth, maxLen, out, guard);
        return out.toString().trim();
    }

    private static void collectChildText(AccessibilityNodeInfo node, int level, int maxDepth,
                                         int maxLen, StringBuilder out, TraversalGuard guard) {
        if (node == null || level > maxDepth || out.length() >= maxLen) {
            return;
        }
        if (guard != null && (guard.isCancelled() || guard.isTimedOut())) {
            return;
        }
        int children;
        try {
            children = node.getChildCount();
        } catch (Throwable ignored) {
            return;
        }
        for (int i = 0; i < children && out.length() < maxLen; i++) {
            if (guard != null && (guard.isCancelled() || guard.isTimedOut())) {
                return;
            }
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child == null || safeIsPassword(child)) {
                    continue;
                }
                String value = trim(safeGetText(child), 80);
                if (value.isEmpty()) {
                    value = trim(safeGetContentDesc(child), 80);
                }
                if (!value.isEmpty()) {
                    if (out.length() > 0) {
                        out.append(' ');
                    }
                    out.append(value);
                }
                collectChildText(child, level + 1, maxDepth, maxLen, out, guard);
            } catch (Throwable ignored) {
            } finally {
                WindowCollector.safeRecycle(child);
            }
        }
    }

    static boolean matchesText(CharSequence value, String query, boolean exact) {
        if (value == null || query == null || query.isEmpty()) {
            return false;
        }
        String text = value.toString();
        if (exact) {
            return text.equalsIgnoreCase(query);
        }
        return text.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
    }

    static String trim(CharSequence value, int max) {
        if (value == null) {
            return "";
        }
        String text = value.toString().trim();
        if (text.length() > max) {
            text = text.substring(0, max);
        }
        return text;
    }

    static String simpleClass(AccessibilityNodeInfo node) {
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

    static String viewId(AccessibilityNodeInfo node) {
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

    private static List<String> actionNameList(AccessibilityNodeInfo node) {
        List<String> result = new ArrayList<>();
        try {
            List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
            if (actions == null) {
                return Collections.emptyList();
            }
            for (AccessibilityNodeInfo.AccessibilityAction action : actions) {
                if (action == null) {
                    continue;
                }
                switch (action.getId()) {
                    case AccessibilityNodeInfo.ACTION_CLICK:
                        result.add("click");
                        break;
                    case AccessibilityNodeInfo.ACTION_LONG_CLICK:
                        result.add("long_click");
                        break;
                    case AccessibilityNodeInfo.ACTION_SCROLL_FORWARD:
                        result.add("scroll_forward");
                        break;
                    case AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD:
                        result.add("scroll_backward");
                        break;
                    case AccessibilityNodeInfo.ACTION_FOCUS:
                        result.add("focus");
                        break;
                    case AccessibilityNodeInfo.ACTION_SET_TEXT:
                        result.add("set_text");
                        break;
                    default:
                        break;
                }
            }
        } catch (Throwable ignored) {
        }
        return result.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(result);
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

    private static boolean safeIsPassword(AccessibilityNodeInfo node) {
        try {
            return node.isPassword();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsClickable(AccessibilityNodeInfo node) {
        try {
            return node.isClickable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsLongClickable(AccessibilityNodeInfo node) {
        try {
            return node.isLongClickable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsEditable(AccessibilityNodeInfo node) {
        try {
            return node.isEditable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsScrollable(AccessibilityNodeInfo node) {
        try {
            return node.isScrollable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsCheckable(AccessibilityNodeInfo node) {
        try {
            return node.isCheckable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsChecked(AccessibilityNodeInfo node) {
        try {
            return node.isChecked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsSelected(AccessibilityNodeInfo node) {
        try {
            return node.isSelected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsEnabled(AccessibilityNodeInfo node) {
        try {
            return node.isEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean safeIsVisibleToUser(AccessibilityNodeInfo node) {
        try {
            return node.isVisibleToUser();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static CharSequence safeGetText(AccessibilityNodeInfo node) {
        try {
            return node.getText();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CharSequence safeGetContentDesc(AccessibilityNodeInfo node) {
        try {
            return node.getContentDescription();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void safeGetBoundsInScreen(AccessibilityNodeInfo node, Rect out) {
        try {
            node.getBoundsInScreen(out);
        } catch (Throwable ignored) {
            out.setEmpty();
        }
    }
}
