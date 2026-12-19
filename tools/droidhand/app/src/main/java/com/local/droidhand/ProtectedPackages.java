package com.local.droidhand;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 共享安全包名策略：
 * - PROTECTED_PACKAGES：支付、网银、2FA、密码管理器、系统权限/安装器/VPN/凭据授权界面（与 hachimia/A11y.java 对齐）。
 * - HOST_PACKAGES：宿主应用（ha.chi.neo、ha.chi.codnexture、ha.chi.mia、cc.codroid、cc.fork.v4），防止自激/跨 App 操控宿主确认框。
 *   注：Android/Java 侧始终默认保护上述全部宿主包（含伴生宿主 ha.chi.neo / ha.chi.codnexture）；
 *   若需 Java 侧运行期调试开关，统一归入 Stage 5 架构演进，不在 Stage 0 热修中放开。
 * - SYSTEM_BLOCKED_PACKAGES：默认屏蔽的系统窗口（com.android.systemui + 自身包名）。
 * - SharedPreferences（MainActivity.PREFS）支持：
 *   1) 增量黑名单（extra_protected_packages / extra_blocked_packages），不可移除内置受保护包或宿主包；
 *   2) 虚拟屏应用白名单模式（vscreen_allowlist_mode / vscreen_allowlist_packages），开启后仅白名单 App 可进虚拟屏。
 * - 同时维护运行期内存镜像（applyRuntimePolicy），供无 SharedPreferences 的 VsCore（uid 2000）同步执行同一策略。
 */
final class ProtectedPackages {

    static final String KEY_EXTRA_PROTECTED = "extra_protected_packages";
    static final String KEY_EXTRA_BLOCKED = "extra_blocked_packages";
    static final String KEY_VSCREEN_ALLOWLIST_MODE = "vscreen_allowlist_mode";
    static final String KEY_VSCREEN_ALLOWLIST = "vscreen_allowlist_packages";
    static final String KEEPASS2ANDROID_PREFIX = "keepass2android.";

    static final Set<String> PROTECTED_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    // 系统权限、安装包确认、凭据与 VPN 授权框
                    "com.android.permissioncontroller",
                    "com.google.android.permissioncontroller",
                    "com.android.packageinstaller",
                    "com.google.android.packageinstaller",
                    "com.miui.packageinstaller",
                    "com.miui.securitycenter",
                    "com.oplus.appdetail",
                    "com.vivo.permissionmanager",
                    "com.huawei.systemmanager",
                    "com.android.vpndialogs",
                    "com.android.credentialmanager",
                    "com.android.keychain",
                    // 支付与数字钱包
                    "com.eg.android.AlipayGphone",
                    "com.unionpay",
                    "com.paypal.android.p2pmobile",
                    "com.google.android.apps.walletnfcrel",
                    "com.mipay.wallet",
                    "com.huawei.wallet",
                    "com.finshell.wallet",
                    "com.nearme.atlas",
                    "com.vivo.wallet",
                    // 手机银行与金融客户端
                    "com.icbc",
                    "com.chinamworld.main",
                    "com.chinamworld.bocmbci",
                    "com.android.bankabc",
                    "com.bankcomm.Bankcomm",
                    "cmb.pb",
                    "com.yitong.mbank.psbc",
                    "com.ecitic.bank.mobile",
                    "cn.com.spdb.mobilebank.per",
                    "cn.com.cmbc.newmbank",
                    "com.cebbank.mobile.cemb",
                    "com.pingan.paces.ccms",
                    "com.cib.cibmb",
                    "com.hxb.mobile.client",
                    "com.webank.wemoney",
                    "com.mybank.android.phone",
                    "hk.com.hsbc.hsbchkmobilebanking",
                    "com.chase.sig.android",
                    // 2FA 动态口令与密码管理器
                    "com.google.android.apps.authenticator2",
                    "com.azure.authenticator",
                    "com.duosecurity.duomobile",
                    "com.authy.authy",
                    "com.beemdevelopment.aegis",
                    "org.fedorahosted.freeotp",
                    "org.fedorahosted.freeotpplus",
                    "me.jmh.authenticatorpro",
                    "com.twofasapp",
                    "com.x8bit.bitwarden",
                    "com.agilebits.onepassword",
                    "com.dashlane",
                    "com.lastpass.lpandroid",
                    "proton.android.pass",
                    "com.kunzisoft.keepass.free",
                    "com.kunzisoft.keepass.libre"
            )));

    static final Set<String> HOST_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "ha.chi.neo",
                    "ha.chi.codnexture",
                    "ha.chi.mia",
                    "cc.codroid",
                    "cc.fork.v4"
            )));

    static final Set<String> SYSTEM_BLOCKED_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(Collections.singletonList(
                    "com.android.systemui"
            )));

    private static final Object EXTRA_CACHE_LOCK = new Object();
    private static volatile Set<String> cachedExtraProtected;
    private static volatile Set<String> cachedExtraBlocked;
    private static volatile Set<String> cachedVscreenAllowlist;
    private static volatile Boolean cachedVscreenAllowlistMode;

    // 供无 SharedPreferences 的 VsCore（shell uid 2000）同步使用的运行期策略快照。
    private static volatile boolean runtimePolicySynced;
    private static volatile boolean runtimeAllowlistMode;
    private static volatile Set<String> runtimeVscreenAllowlist = Collections.emptySet();
    private static volatile Set<String> runtimeExtraProtected = Collections.emptySet();
    private static volatile Set<String> runtimeExtraBlocked = Collections.emptySet();

    private ProtectedPackages() {
    }

    static Set<String> getProtectedPackages() {
        return PROTECTED_PACKAGES;
    }

    static Set<String> getHostPackages() {
        return HOST_PACKAGES;
    }

    static Set<String> getSystemBlockedPackages() {
        return SYSTEM_BLOCKED_PACKAGES;
    }

    static boolean isProtectedPackage(String pkg) {
        String p = normalize(pkg);
        if (p.isEmpty()) {
            return false;
        }
        if (PROTECTED_PACKAGES.contains(p) || p.startsWith(KEEPASS2ANDROID_PREFIX)) {
            return true;
        }
        return runtimePolicySynced && runtimeExtraProtected.contains(p);
    }

    static boolean isHostPackage(String pkg) {
        String p = normalize(pkg);
        return !p.isEmpty() && HOST_PACKAGES.contains(p);
    }

    static boolean isSystemBlockedPackage(String pkg) {
        String p = normalize(pkg);
        return !p.isEmpty() && SYSTEM_BLOCKED_PACKAGES.contains(p);
    }

    static boolean isBlockedOrProtected(String pkg) {
        String p = normalize(pkg);
        if (p.isEmpty()) {
            return false;
        }
        if (isProtectedPackage(p) || isHostPackage(p) || isSystemBlockedPackage(p)) {
            return true;
        }
        return runtimePolicySynced && runtimeExtraBlocked.contains(p);
    }

    static boolean isProtectedPackage(Context ctx, String pkg) {
        String p = normalize(pkg);
        if (p.isEmpty()) {
            return false;
        }
        if (isProtectedPackage(p)) {
            return true;
        }
        return readExtraPackages(ctx, KEY_EXTRA_PROTECTED).contains(p);
    }

    static boolean isBlockedWindowPackage(Context ctx, String pkg) {
        String p = normalize(pkg);
        if (p.isEmpty()) {
            return false;
        }
        if (isHostPackage(p) || isSystemBlockedPackage(p)) {
            return true;
        }
        if (ctx != null) {
            try {
                String self = ctx.getPackageName();
                if (p.equals(self)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return readExtraPackages(ctx, KEY_EXTRA_BLOCKED).contains(p);
    }

    static boolean isBlockedOrProtected(Context ctx, String pkg) {
        String p = normalize(pkg);
        if (p.isEmpty()) {
            return false;
        }
        return isProtectedPackage(ctx, p) || isBlockedWindowPackage(ctx, p);
    }

    static boolean isKeyAllowedOnProtected(String key) {
        if (key == null) {
            return false;
        }
        String k = key.trim().toLowerCase(Locale.ROOT);
        return "back".equals(k) || "home".equals(k)
                || "recents".equals(k) || "recent".equals(k);
    }

    static String firstProtectedPackage(Iterable<String> pkgs) {
        return firstProtectedPackage(null, pkgs);
    }

    static String firstProtectedPackage(Context ctx, Iterable<String> pkgs) {
        if (pkgs == null) {
            return null;
        }
        for (String pkg : pkgs) {
            if (isProtectedPackage(ctx, pkg)) {
                return normalize(pkg);
            }
        }
        return null;
    }

    static Set<String> getExtraProtectedPackages(Context ctx) {
        return ctx == null ? runtimeExtraProtected : readExtraPackages(ctx, KEY_EXTRA_PROTECTED);
    }

    static Set<String> getExtraBlockedPackages(Context ctx) {
        return ctx == null ? runtimeExtraBlocked : readExtraPackages(ctx, KEY_EXTRA_BLOCKED);
    }

    static boolean isVscreenAllowlistMode(Context ctx) {
        if (ctx == null) {
            return runtimeAllowlistMode;
        }
        Boolean cached = cachedVscreenAllowlistMode;
        if (cached != null) {
            return cached;
        }
        synchronized (EXTRA_CACHE_LOCK) {
            if (cachedVscreenAllowlistMode != null) {
                return cachedVscreenAllowlistMode;
            }
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(
                        MainActivity.PREFS, Context.MODE_PRIVATE);
                boolean enabled = prefs != null && prefs.getBoolean(KEY_VSCREEN_ALLOWLIST_MODE, false);
                cachedVscreenAllowlistMode = enabled;
                return enabled;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    static boolean setVscreenAllowlistMode(Context ctx, boolean enabled) {
        if (ctx == null) {
            return false;
        }
        synchronized (EXTRA_CACHE_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(
                        MainActivity.PREFS, Context.MODE_PRIVATE);
                if (prefs == null) {
                    return false;
                }
                boolean committed = prefs.edit()
                        .putBoolean(KEY_VSCREEN_ALLOWLIST_MODE, enabled)
                        .commit();
                cachedVscreenAllowlistMode = committed ? enabled : null;
                return committed;
            } catch (Throwable ignored) {
                cachedVscreenAllowlistMode = null;
                return false;
            }
        }
    }

    static Set<String> getVscreenAllowlist(Context ctx) {
        return ctx == null ? runtimeVscreenAllowlist : readExtraPackages(ctx, KEY_VSCREEN_ALLOWLIST);
    }

    static boolean setVscreenAllowlist(Context ctx, Collection<String> pkgs) {
        return replacePackageSet(ctx, KEY_VSCREEN_ALLOWLIST, pkgs);
    }

    static boolean setExtraBlockedPackages(Context ctx, Collection<String> pkgs) {
        return replacePackageSet(ctx, KEY_EXTRA_BLOCKED, pkgs);
    }

    /**
     * 判断包名是否允许在虚拟屏（display > 0）中启动或运行：
     * - 内置受保护包、宿主包、系统屏蔽包及用户自定义黑名单永远优先拒绝；
     * - 开启「仅白名单模式」后，仅在虚拟屏白名单中的包才允许放行。
     */
    static boolean isVscreenAppAllowed(Context ctx, String pkg) {
        String p = normalize(pkg);
        if (p.isEmpty()) {
            return false;
        }
        if (isBlockedOrProtected(ctx, p)) {
            return false;
        }
        if (isVscreenAllowlistMode(ctx)) {
            return getVscreenAllowlist(ctx).contains(p);
        }
        return true;
    }

    /** 无 Context 版本，供 VsCore（uid 2000）校验同步后的策略。 */
    static boolean isVscreenAppAllowed(String pkg) {
        String p = normalize(pkg);
        if (p.isEmpty()) {
            return false;
        }
        if (isBlockedOrProtected(p)) {
            return false;
        }
        if (runtimeAllowlistMode) {
            return runtimeVscreenAllowlist.contains(p);
        }
        return true;
    }

    static void applyRuntimePolicy(boolean allowlistMode,
                                   Collection<String> allowlist,
                                   Collection<String> extraProtected,
                                   Collection<String> extraBlocked) {
        Set<String> allow = new HashSet<>();
        addAllNormalized(allow, allowlist);
        Set<String> prot = new HashSet<>();
        addAllNormalized(prot, extraProtected);
        Set<String> block = new HashSet<>();
        addAllNormalized(block, extraBlocked);
        runtimeAllowlistMode = allowlistMode;
        runtimeVscreenAllowlist = Collections.unmodifiableSet(allow);
        runtimeExtraProtected = Collections.unmodifiableSet(prot);
        runtimeExtraBlocked = Collections.unmodifiableSet(block);
        runtimePolicySynced = true;
    }

    static boolean isRuntimePolicySynced() {
        return runtimePolicySynced;
    }

    static JSONObject exportPolicyJson(Context ctx) {
        JSONObject obj = Json.ok();
        boolean allowMode = isVscreenAllowlistMode(ctx);
        Set<String> allow = getVscreenAllowlist(ctx);
        Set<String> extraProt = getExtraProtectedPackages(ctx);
        Set<String> extraBlk = getExtraBlockedPackages(ctx);
        Json.put(obj, "vscreen_allowlist_mode", allowMode);
        Json.put(obj, "vscreen_allowlist", sortedJsonArray(allow));
        Json.put(obj, "extra_protected", sortedJsonArray(extraProt));
        Json.put(obj, "extra_blocked", sortedJsonArray(extraBlk));
        Json.put(obj, "host_packages", sortedJsonArray(HOST_PACKAGES));
        Json.put(obj, "builtin_protected_count", PROTECTED_PACKAGES.size());
        if (ctx == null) {
            Json.put(obj, "runtime_synced", runtimePolicySynced);
        }
        return obj;
    }

    private static JSONArray sortedJsonArray(Collection<String> items) {
        List<String> list = new ArrayList<>();
        if (items != null) {
            list.addAll(items);
        }
        Collections.sort(list);
        JSONArray arr = new JSONArray();
        for (String item : list) {
            arr.put(item);
        }
        return arr;
    }

    static void invalidateExtraCache() {
        synchronized (EXTRA_CACHE_LOCK) {
            cachedExtraProtected = null;
            cachedExtraBlocked = null;
            cachedVscreenAllowlist = null;
            cachedVscreenAllowlistMode = null;
        }
    }

    static boolean addExtraProtectedPackage(Context ctx, String pkg) {
        return addExtraPackage(ctx, KEY_EXTRA_PROTECTED, pkg);
    }

    static boolean addExtraBlockedPackage(Context ctx, String pkg) {
        return addExtraPackage(ctx, KEY_EXTRA_BLOCKED, pkg);
    }

    static boolean removeExtraProtectedPackage(Context ctx, String pkg) {
        return removeExtraPackage(ctx, KEY_EXTRA_PROTECTED, pkg);
    }

    static boolean removeExtraBlockedPackage(Context ctx, String pkg) {
        return removeExtraPackage(ctx, KEY_EXTRA_BLOCKED, pkg);
    }

    private static boolean addExtraPackage(Context ctx, String key, String pkg) {
        String p = normalize(pkg);
        if (ctx == null || p.isEmpty()) {
            return false;
        }
        synchronized (EXTRA_CACHE_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(
                        MainActivity.PREFS, Context.MODE_PRIVATE);
                if (prefs == null) {
                    return false;
                }
                Set<String> updated = new HashSet<>(readFromPrefs(prefs, key));
                if (!updated.add(p)) {
                    storeExtraCacheLocked(key, Collections.unmodifiableSet(updated));
                    return true;
                }
                boolean committed = prefs.edit().putStringSet(key, updated).commit();
                if (committed) {
                    storeExtraCacheLocked(key, Collections.unmodifiableSet(updated));
                } else {
                    clearExtraCacheLocked(key);
                }
                return committed;
            } catch (Throwable ignored) {
                clearExtraCacheLocked(key);
                return false;
            }
        }
    }

    private static boolean removeExtraPackage(Context ctx, String key, String pkg) {
        String p = normalize(pkg);
        if (ctx == null || p.isEmpty()) {
            return false;
        }
        synchronized (EXTRA_CACHE_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(
                        MainActivity.PREFS, Context.MODE_PRIVATE);
                if (prefs == null) {
                    return false;
                }
                Set<String> updated = new HashSet<>(readFromPrefs(prefs, key));
                if (!updated.remove(p)) {
                    storeExtraCacheLocked(key, Collections.unmodifiableSet(updated));
                    return true;
                }
                boolean committed = prefs.edit().putStringSet(key, updated).commit();
                if (committed) {
                    storeExtraCacheLocked(key, Collections.unmodifiableSet(updated));
                } else {
                    clearExtraCacheLocked(key);
                }
                return committed;
            } catch (Throwable ignored) {
                clearExtraCacheLocked(key);
                return false;
            }
        }
    }

    private static boolean replacePackageSet(Context ctx, String key, Collection<String> pkgs) {
        if (ctx == null) {
            return false;
        }
        synchronized (EXTRA_CACHE_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(
                        MainActivity.PREFS, Context.MODE_PRIVATE);
                if (prefs == null) {
                    return false;
                }
                Set<String> updated = new HashSet<>();
                addAllNormalized(updated, pkgs);
                boolean committed = prefs.edit().putStringSet(key, updated).commit();
                if (committed) {
                    storeExtraCacheLocked(key, Collections.unmodifiableSet(updated));
                } else {
                    clearExtraCacheLocked(key);
                }
                return committed;
            } catch (Throwable ignored) {
                clearExtraCacheLocked(key);
                return false;
            }
        }
    }

    private static Set<String> readExtraPackages(Context ctx, String key) {
        if (ctx == null) {
            return Collections.emptySet();
        }
        Set<String> cached = readExtraCache(key);
        if (cached != null) {
            return cached;
        }
        synchronized (EXTRA_CACHE_LOCK) {
            cached = readExtraCache(key);
            if (cached != null) {
                return cached;
            }
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(
                        MainActivity.PREFS, Context.MODE_PRIVATE);
                if (prefs == null) {
                    return Collections.emptySet();
                }
                Set<String> loaded = Collections.unmodifiableSet(readFromPrefs(prefs, key));
                storeExtraCacheLocked(key, loaded);
                return loaded;
            } catch (Throwable ignored) {
                return Collections.emptySet();
            }
        }
    }

    private static Set<String> readExtraCache(String key) {
        if (KEY_EXTRA_PROTECTED.equals(key)) {
            return cachedExtraProtected;
        }
        if (KEY_EXTRA_BLOCKED.equals(key)) {
            return cachedExtraBlocked;
        }
        if (KEY_VSCREEN_ALLOWLIST.equals(key)) {
            return cachedVscreenAllowlist;
        }
        return null;
    }

    private static void storeExtraCacheLocked(String key, Set<String> value) {
        if (KEY_EXTRA_PROTECTED.equals(key)) {
            cachedExtraProtected = value;
        } else if (KEY_EXTRA_BLOCKED.equals(key)) {
            cachedExtraBlocked = value;
        } else if (KEY_VSCREEN_ALLOWLIST.equals(key)) {
            cachedVscreenAllowlist = value;
        }
    }

    private static void clearExtraCacheLocked(String key) {
        if (KEY_EXTRA_PROTECTED.equals(key)) {
            cachedExtraProtected = null;
        } else if (KEY_EXTRA_BLOCKED.equals(key)) {
            cachedExtraBlocked = null;
        } else if (KEY_VSCREEN_ALLOWLIST.equals(key)) {
            cachedVscreenAllowlist = null;
        }
    }

    private static Set<String> readFromPrefs(SharedPreferences prefs, String key) {
        Set<String> out = new HashSet<>();
        try {
            Set<String> set = prefs.getStringSet(key, null);
            if (set != null) {
                addAllNormalized(out, set);
            }
            return out;
        } catch (ClassCastException ignored) {
            // Fall through to comma-separated string parsing.
        } catch (Throwable ignored) {
            return out;
        }
        try {
            String csv = prefs.getString(key, null);
            if (csv != null && !csv.isEmpty()) {
                addAllNormalized(out, Arrays.asList(csv.split(",")));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void addAllNormalized(Set<String> out, Collection<String> items) {
        if (items == null) {
            return;
        }
        for (String item : items) {
            String p = normalize(item);
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
    }

    private static String normalize(String pkg) {
        return pkg == null ? "" : pkg.trim();
    }
}
