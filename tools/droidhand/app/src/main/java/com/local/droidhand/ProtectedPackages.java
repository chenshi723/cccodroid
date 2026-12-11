package com.local.droidhand;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 共享安全包名策略：
 * - PROTECTED_PACKAGES：支付、网银、2FA、密码管理器、系统权限/安装器/VPN/凭据授权界面（与 hachimia/A11y.java 对齐）。
 * - HOST_PACKAGES：宿主应用（ha.chi.mia、cc.codroid、cc.fork.v4），防止自激/跨 App 操控宿主确认框。
 * - SYSTEM_BLOCKED_PACKAGES：默认屏蔽的系统窗口（com.android.systemui + 自身包名）。
 * - SharedPreferences（MainActivity.PREFS）仅支持增量追加（extra_protected_packages / extra_blocked_packages），
 *   不可移除内置受保护包或宿主包。
 */
final class ProtectedPackages {

    static final String KEY_EXTRA_PROTECTED = "extra_protected_packages";
    static final String KEY_EXTRA_BLOCKED = "extra_blocked_packages";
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
        return PROTECTED_PACKAGES.contains(p) || p.startsWith(KEEPASS2ANDROID_PREFIX);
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
        return isProtectedPackage(p) || isHostPackage(p) || isSystemBlockedPackage(p);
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
        return readExtraPackages(ctx, KEY_EXTRA_PROTECTED);
    }

    static Set<String> getExtraBlockedPackages(Context ctx) {
        return readExtraPackages(ctx, KEY_EXTRA_BLOCKED);
    }

    static void invalidateExtraCache() {
        synchronized (EXTRA_CACHE_LOCK) {
            cachedExtraProtected = null;
            cachedExtraBlocked = null;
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

    private static Set<String> readExtraPackages(Context ctx, String key) {
        if (ctx == null) {
            return Collections.emptySet();
        }
        Set<String> cached = KEY_EXTRA_PROTECTED.equals(key)
                ? cachedExtraProtected
                : (KEY_EXTRA_BLOCKED.equals(key) ? cachedExtraBlocked : null);
        if (cached != null) {
            return cached;
        }
        synchronized (EXTRA_CACHE_LOCK) {
            cached = KEY_EXTRA_PROTECTED.equals(key)
                    ? cachedExtraProtected
                    : (KEY_EXTRA_BLOCKED.equals(key) ? cachedExtraBlocked : null);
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

    private static void storeExtraCacheLocked(String key, Set<String> value) {
        if (KEY_EXTRA_PROTECTED.equals(key)) {
            cachedExtraProtected = value;
        } else if (KEY_EXTRA_BLOCKED.equals(key)) {
            cachedExtraBlocked = value;
        }
    }

    private static void clearExtraCacheLocked(String key) {
        if (KEY_EXTRA_PROTECTED.equals(key)) {
            cachedExtraProtected = null;
        } else if (KEY_EXTRA_BLOCKED.equals(key)) {
            cachedExtraBlocked = null;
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
