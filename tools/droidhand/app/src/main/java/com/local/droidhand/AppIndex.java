package com.local.droidhand;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Process;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 应用清单。
 *
 * <p>部分国产 ROM（含 MIUI/HyperOS）即使授予了 QUERY_ALL_PACKAGES，也会过滤
 * getInstalledPackages 的结果。这里按三条通道合并：
 * LauncherApps（桌面能看到的应用）→ queryIntentActivities(MATCH_ALL) → getInstalledPackages。
 * 只要任一通道能看到，应用就能出现在列表里并被按名称启动。
 */
final class AppIndex {

    static final class Entry {
        final String packageName;
        String label;
        boolean system;
        boolean launchable;
        ComponentName component;

        Entry(String packageName, String label, boolean system, boolean launchable,
              ComponentName component) {
            this.packageName = packageName;
            this.label = label == null || label.isEmpty() ? packageName : label;
            this.system = system;
            this.launchable = launchable;
            this.component = component;
        }
    }

    private AppIndex() {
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

        // 3) 常规包清单：补上不可启动的应用（可能被 ROM 过滤，有多少算多少）。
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
                                new Entry(info.packageName, label, system, false, null));
                    } else {
                        entry.system = entry.system || system;
                        if (entry.label.equals(info.packageName)
                                && !label.equals(info.packageName)) {
                            entry.label = label;
                        }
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
        List<Entry> all = load(context);
        List<Entry> result = new ArrayList<>();
        for (Entry entry : all) {
            if (entry.launchable) {
                result.add(entry);
            }
        }
        return result;
    }

    /** 按包名或应用名查找；精确匹配优先，其次包含匹配。只返回可启动的应用。 */
    static Entry find(List<Entry> entries, String query) {
        if (query == null) {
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

    private static String stringOf(CharSequence value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? fallback : text;
    }

    private static boolean isSystem(ApplicationInfo app) {
        return app != null && (app.flags
                & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
    }
}
