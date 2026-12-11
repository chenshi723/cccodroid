package com.local.droidhand;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 应用清单与统一缓存。
 *
 * <p>部分国产 ROM（含 MIUI/HyperOS）即使授予了 QUERY_ALL_PACKAGES，也会过滤
 * getInstalledPackages 的结果。这里按三条通道合并：
 * LauncherApps（桌面能看到的应用）→ queryIntentActivities(MATCH_ALL) → getInstalledPackages。
 * 只要任一通道能看到，应用就能出现在列表里并被按名称启动。
 */
final class AppIndex {

    static final long CACHE_TTL_MS = 60_000L;

    private static final Object LOAD_LOCK = new Object();
    private static final Object CACHE_LOCK = new Object();
    private static final Object RECEIVER_LOCK = new Object();
    private static final AtomicLong CACHE_GEN = new AtomicLong(0L);

    private static List<Entry> cachedEntries;
    private static long cachedAtMs;
    private static BroadcastReceiver packageReceiver;
    private static Context registeredAppContext;

    static final class Entry {
        final String packageName;
        String label;
        boolean system;
        boolean launchable;
        ComponentName component;
        long versionCode;

        Entry(String packageName, String label, boolean system, boolean launchable,
              ComponentName component) {
            this(packageName, label, system, launchable, component, 0L);
        }

        Entry(String packageName, String label, boolean system, boolean launchable,
              ComponentName component, long versionCode) {
            this.packageName = packageName;
            this.label = label == null || label.isEmpty() ? packageName : label;
            this.system = system;
            this.launchable = launchable;
            this.component = component;
            this.versionCode = versionCode;
        }

        JSONObject toJson() throws JSONException {
            JSONObject item = new JSONObject();
            item.put("package", packageName);
            item.put("label", label);
            item.put("system", system);
            item.put("launchable", launchable);
            item.put("version_code", versionCode);
            return item;
        }
    }

    private AppIndex() {
    }

    static List<Entry> getCached(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        synchronized (CACHE_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (cachedEntries != null && now >= cachedAtMs && (now - cachedAtMs) < CACHE_TTL_MS) {
                return cachedEntries;
            }
        }
        synchronized (LOAD_LOCK) {
            synchronized (CACHE_LOCK) {
                long now = SystemClock.elapsedRealtime();
                if (cachedEntries != null && now >= cachedAtMs
                        && (now - cachedAtMs) < CACHE_TTL_MS) {
                    return cachedEntries;
                }
            }
            return refreshLocked(context);
        }
    }

    static List<Entry> refresh(Context context) {
        if (context == null) {
            return Collections.emptyList();
        }
        synchronized (LOAD_LOCK) {
            return refreshLocked(context);
        }
    }

    private static List<Entry> refreshLocked(Context context) {
        List<Entry> fresh = Collections.emptyList();
        for (int attempt = 0; attempt < 2; attempt++) {
            long genBefore = CACHE_GEN.get();
            fresh = Collections.unmodifiableList(load(context));
            synchronized (CACHE_LOCK) {
                if (CACHE_GEN.get() == genBefore) {
                    cachedEntries = fresh;
                    cachedAtMs = SystemClock.elapsedRealtime();
                    return fresh;
                }
            }
        }
        synchronized (CACHE_LOCK) {
            cachedEntries = fresh;
            cachedAtMs = SystemClock.elapsedRealtime();
        }
        return fresh;
    }

    static void invalidate() {
        synchronized (CACHE_LOCK) {
            CACHE_GEN.incrementAndGet();
            cachedEntries = null;
            cachedAtMs = 0L;
        }
    }

    static void registerReceiver(Context context) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        if (appCtx == null) {
            appCtx = context;
        }
        synchronized (RECEIVER_LOCK) {
            if (packageReceiver != null) {
                return;
            }
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    invalidate();
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            filter.addDataScheme("package");
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    appCtx.registerReceiver(receiver, filter);
                }
                packageReceiver = receiver;
                registeredAppContext = appCtx;
            } catch (Throwable ignored) {
            }
        }
    }

    static void unregisterReceiver(Context context) {
        synchronized (RECEIVER_LOCK) {
            if (packageReceiver == null) {
                return;
            }
            Context target = registeredAppContext;
            if (target == null && context != null) {
                target = context.getApplicationContext();
                if (target == null) {
                    target = context;
                }
            }
            try {
                if (target != null) {
                    target.unregisterReceiver(packageReceiver);
                }
            } catch (Throwable ignored) {
            } finally {
                packageReceiver = null;
                registeredAppContext = null;
            }
        }
    }

    static List<Entry> filterLaunchable(List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        List<Entry> result = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry != null && entry.launchable) {
                result.add(entry);
            }
        }
        return result;
    }

    static List<Entry> load(Context context) {
        PackageManager pm = context.getPackageManager();
        Map<String, Entry> byPackage = new LinkedHashMap<>();

        // 1) LauncherApps：桌面可见的应用，最接近“用户能打开的应用”。
        try {
            LauncherApps launcherApps =
                    (LauncherApps) context.getSystemService(Context.LAUNCHER_APPS_SERVICE);
            if (launcherApps != null) {
                List<LauncherActivityInfo> activities =
                        launcherApps.getActivityList(null, Process.myUserHandle());
                if (activities != null) {
                    for (LauncherActivityInfo activity : activities) {
                        if (activity == null) {
                            continue;
                        }
                        ComponentName component = activity.getComponentName();
                        if (component == null) {
                            continue;
                        }
                        String packageName = component.getPackageName();
                        String label = stringOf(activity.getLabel(), packageName);
                        boolean system = isSystem(activity.getApplicationInfo());
                        Entry entry = byPackage.get(packageName);
                        if (entry == null) {
                            byPackage.put(packageName,
                                    new Entry(packageName, label, system, true, component));
                        } else {
                            entry.launchable = true;
                            if (entry.component == null) {
                                entry.component = component;
                            }
                            if (entry.label.equals(packageName) && !label.equals(packageName)) {
                                entry.label = label;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 2) queryIntentActivities + MATCH_ALL：显式要求不做可见性过滤。
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> resolved =
                    pm.queryIntentActivities(intent, PackageManager.MATCH_ALL);
            if (resolved != null) {
                for (ResolveInfo info : resolved) {
                    if (info == null || info.activityInfo == null
                            || info.activityInfo.packageName == null) {
                        continue;
                    }
                    String packageName = info.activityInfo.packageName;
                    String label = stringOf(info.loadLabel(pm), packageName);
                    boolean system = isSystem(info.activityInfo.applicationInfo);
                    ComponentName component =
                            new ComponentName(packageName, info.activityInfo.name);
                    Entry entry = byPackage.get(packageName);
                    if (entry == null) {
                        byPackage.put(packageName,
                                new Entry(packageName, label, system, true, component));
                    } else {
                        entry.launchable = true;
                        if (entry.component == null) {
                            entry.component = component;
                        }
                        if (entry.label.equals(packageName) && !label.equals(packageName)) {
                            entry.label = label;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 3) 常规包清单：补上不可启动的应用（若前两步已拿到有效 label，跳过冗余 getApplicationLabel IPC）。
        try {
            List<PackageInfo> packages = pm.getInstalledPackages(0);
            if (packages != null) {
                for (PackageInfo info : packages) {
                    if (info == null || info.packageName == null) {
                        continue;
                    }
                    Entry entry = byPackage.get(info.packageName);
                    ApplicationInfo app = info.applicationInfo;
                    boolean system = isSystem(app);
                    long versionCode = extractVersionCode(info);
                    if (entry != null) {
                        entry.system = entry.system || system;
                        if (versionCode > 0L) {
                            entry.versionCode = versionCode;
                        }
                        if (!entry.label.equals(info.packageName)) {
                            continue;
                        }
                    }
                    String label = info.packageName;
                    if (app != null) {
                        try {
                            CharSequence value = pm.getApplicationLabel(app);
                            if (value != null && value.length() > 0) {
                                label = value.toString();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    if (entry == null) {
                        byPackage.put(info.packageName,
                                new Entry(info.packageName, label, system, false, null,
                                        versionCode));
                    } else if (!label.equals(info.packageName)) {
                        entry.label = label;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        List<Entry> result = new ArrayList<>(byPackage.values());
        Collections.sort(result,
                (a, b) -> a.label.compareToIgnoreCase(b.label));
        return result;
    }

    static List<Entry> launchable(Context context) {
        return filterLaunchable(load(context));
    }

    /** 按包名或应用名查找；精确匹配优先，其次包含匹配。 */
    static Entry find(List<Entry> entries, String query) {
        if (entries == null || query == null) {
            return null;
        }
        String q = query.trim();
        if (q.isEmpty()) {
            return null;
        }
        for (Entry entry : entries) {
            if (entry.packageName.equalsIgnoreCase(q)) {
                return entry;
            }
        }
        for (Entry entry : entries) {
            if (entry.label.equalsIgnoreCase(q)) {
                return entry;
            }
        }
        String lower = q.toLowerCase(Locale.ROOT);
        for (Entry entry : entries) {
            if (entry.label.toLowerCase(Locale.ROOT).contains(lower)) {
                return entry;
            }
        }
        for (Entry entry : entries) {
            if (entry.packageName.toLowerCase(Locale.ROOT).contains(lower)) {
                return entry;
            }
        }
        return null;
    }

    /** 模糊候选推荐：支持前缀、多词分词、有序子序列与字符二元组相似度评分。 */
    static List<Entry> findCandidates(Context context, List<Entry> entries, String query,
                                      int maxCandidates) {
        if (entries == null || entries.isEmpty() || query == null || maxCandidates <= 0) {
            return Collections.emptyList();
        }
        String q = query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            return Collections.emptyList();
        }
        String[] queryTokens = tokenize(q);
        List<ScoredEntry> scored = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry == null || ProtectedPackages.isBlockedOrProtected(context, entry.packageName)) {
                continue;
            }
            int score = scoreCandidate(entry, q, queryTokens);
            if (score > 0) {
                scored.add(new ScoredEntry(entry, score));
            }
        }
        Collections.sort(scored, new Comparator<ScoredEntry>() {
            @Override
            public int compare(ScoredEntry a, ScoredEntry b) {
                int cmp = Integer.compare(b.score, a.score);
                if (cmp != 0) {
                    return cmp;
                }
                return a.entry.label.compareToIgnoreCase(b.entry.label);
            }
        });
        int limit = Math.min(maxCandidates, scored.size());
        List<Entry> result = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            result.add(scored.get(i).entry);
        }
        return result;
    }

    private static final class ScoredEntry {
        final Entry entry;
        final int score;

        ScoredEntry(Entry entry, int score) {
            this.entry = entry;
            this.score = score;
        }
    }

    private static int scoreCandidate(Entry entry, String q, String[] queryTokens) {
        String label = entry.label.toLowerCase(Locale.ROOT);
        String pkg = entry.packageName.toLowerCase(Locale.ROOT);
        String compactQ = q.replaceAll("[\\s._-]+", "");
        String compactLabel = label.replaceAll("[\\s._-]+", "");
        String compactPkg = pkg.replaceAll("[\\s._-]+", "");

        int score = 0;

        // 1) 前缀匹配（含包名分段前缀）
        if (label.startsWith(q) || compactLabel.startsWith(compactQ)) {
            score += 120;
        }
        String[] pkgParts = tokenize(pkg);
        for (String part : pkgParts) {
            if (part.startsWith(q) || (!compactQ.isEmpty() && part.startsWith(compactQ))) {
                score += 90;
                break;
            }
        }

        // 2) 分词匹配（如 "file manager" 命中多段标签或包名）
        if (queryTokens.length > 0) {
            int matchedTokens = 0;
            for (String token : queryTokens) {
                if (token.isEmpty()) {
                    continue;
                }
                if (label.contains(token) || pkg.contains(token)) {
                    matchedTokens++;
                }
            }
            if (matchedTokens > 0) {
                score += matchedTokens * 45;
            }
        }

        // 3) 有序子序列（如 "wx" -> "weixin", "ali" -> "alipay"）
        if (compactQ.length() >= 2) {
            if (isSubsequence(compactQ, compactLabel)) {
                score += 55;
            } else if (isSubsequence(compactQ, compactPkg)) {
                score += 40;
            }
        }

        // 4) 字符二元组相似度（容忍拼写偏差）
        int simLabel = bigramDicePercent(compactQ, compactLabel);
        int simPkg = 0;
        for (String part : pkgParts) {
            simPkg = Math.max(simPkg, bigramDicePercent(compactQ, part));
        }
        int bestSim = Math.max(simLabel, simPkg);
        if (bestSim >= 35) {
            score += bestSim;
        }

        return score;
    }

    private static String[] tokenize(String value) {
        if (value == null || value.isEmpty()) {
            return new String[0];
        }
        String[] raw = value.split("[\\s._-]+");
        List<String> out = new ArrayList<>(raw.length);
        for (String part : raw) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out.toArray(new String[0]);
    }

    private static boolean isSubsequence(String needle, String haystack) {
        if (needle.isEmpty() || haystack.isEmpty() || needle.length() > haystack.length()) {
            return false;
        }
        int ni = 0;
        for (int hi = 0; hi < haystack.length() && ni < needle.length(); hi++) {
            if (needle.charAt(ni) == haystack.charAt(hi)) {
                ni++;
            }
        }
        return ni == needle.length();
    }

    private static int bigramDicePercent(String a, String b) {
        if (a.length() < 2 || b.length() < 2) {
            return 0;
        }
        Set<String> setA = new HashSet<>();
        for (int i = 0; i < a.length() - 1; i++) {
            setA.add(a.substring(i, i + 2));
        }
        Set<String> setB = new HashSet<>();
        for (int i = 0; i < b.length() - 1; i++) {
            setB.add(b.substring(i, i + 2));
        }
        int overlap = 0;
        for (String bg : setA) {
            if (setB.contains(bg)) {
                overlap++;
            }
        }
        if (overlap == 0) {
            return 0;
        }
        return (200 * overlap) / (setA.size() + setB.size());
    }

    private static String stringOf(CharSequence value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? fallback : text;
    }

    @SuppressWarnings("deprecation")
    private static long extractVersionCode(PackageInfo info) {
        if (info == null) {
            return 0L;
        }
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                return info.getLongVersionCode();
            }
            return info.versionCode;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static boolean isSystem(ApplicationInfo app) {
        return app != null && (app.flags
                & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
    }
}
