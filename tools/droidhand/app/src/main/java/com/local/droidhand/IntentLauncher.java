package com.local.droidhand;

import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.provider.MediaStore;
import android.provider.Settings;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 系统直达 Intent 启动器、App Shortcuts 管理与文件分享器（Wave 2）：
 * - startIntent：预设别名、严格拦截 file:// / content://com.local.droidhand* / intent:// / ACTION_CALL，
 *   去除 selector 与 grant flags，PackageManager 全量解析后强制过 ProtectedPackages，支持副屏路由；
 * - getShortcuts / launchShortcut：查询并拦截支付/收款/转账快捷方式；
 * - shareFile：校验 MIME 与 <=32MB 上限，拒绝自身 dataDir 与符号链接，经 DroidFileProvider 授权分享。
 */
final class IntentLauncher {

    private static final Pattern PKG_PATTERN = Pattern.compile("^[A-Za-z0-9_.]+$");
    private static final Pattern MIME_PATTERN =
            Pattern.compile("^[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+$");
    private static final Pattern PAYMENT_SHORTCUT_PATTERN = Pattern.compile(
            "(付款|收款|转账|pay|wallet|transfer)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static final int GRANT_FLAGS_MASK =
            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    private static final Map<String, String> SETTINGS_ALIASES = new LinkedHashMap<>();
    static {
        SETTINGS_ALIASES.put("settings", Settings.ACTION_SETTINGS);
        SETTINGS_ALIASES.put("wifi", Settings.ACTION_WIFI_SETTINGS);
        SETTINGS_ALIASES.put("bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS);
        SETTINGS_ALIASES.put("accessibility", Settings.ACTION_ACCESSIBILITY_SETTINGS);
        SETTINGS_ALIASES.put("display", Settings.ACTION_DISPLAY_SETTINGS);
        SETTINGS_ALIASES.put("sound", Settings.ACTION_SOUND_SETTINGS);
        SETTINGS_ALIASES.put("location", Settings.ACTION_LOCATION_SOURCE_SETTINGS);
        SETTINGS_ALIASES.put("date", Settings.ACTION_DATE_SETTINGS);
        SETTINGS_ALIASES.put("storage", Settings.ACTION_INTERNAL_STORAGE_SETTINGS);
        SETTINGS_ALIASES.put("developer", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        SETTINGS_ALIASES.put("dev", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        SETTINGS_ALIASES.put("apps", Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS);
        SETTINGS_ALIASES.put("notifications", Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS);
    }

    private IntentLauncher() {
    }

    static JSONObject startIntent(Context context, DroidAccessibilityService service,
                                  JSONObject body) throws JSONException {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (context == null) {
            return Json.error("missing_context");
        }
        JSONObject req = body == null ? new JSONObject() : body;
        String uriStr = req.optString("uri", "").trim();
        String alias = req.optString("alias", "").trim().toLowerCase(Locale.ROOT);
        String action = req.optString("action", "").trim();
        String pkg = req.optString("package", "").trim();
        String componentStr = req.optString("component", "").trim();
        String mime = req.optString("mime", "").trim();
        int display = Math.max(0, req.optInt("display", 0));
        boolean multipleTask = req.optBoolean("multiple_task", false);

        if (alias.isEmpty() && !uriStr.isEmpty() && !uriStr.contains(":")
                && !uriStr.contains("/")) {
            String candidate = uriStr.toLowerCase(Locale.ROOT);
            if (isKnownAlias(candidate)) {
                alias = candidate;
                uriStr = "";
            }
        }

        if (!alias.isEmpty()) {
            if (SETTINGS_ALIASES.containsKey(alias)) {
                if (action.isEmpty()) {
                    action = SETTINGS_ALIASES.get(alias);
                }
            } else if ("app_info".equals(alias) || "app_details".equals(alias)) {
                if (pkg.isEmpty() && uriStr.isEmpty()) {
                    action = Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS;
                } else {
                    action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS;
                    if (uriStr.isEmpty()) {
                        uriStr = "package:" + pkg;
                    }
                    pkg = "";
                }
            } else if ("browser".equals(alias)) {
                if (action.isEmpty()) {
                    action = Intent.ACTION_VIEW;
                }
                if (uriStr.isEmpty()) {
                    uriStr = "https://www.example.com";
                }
            } else if ("dial".equals(alias) || "phone".equals(alias)) {
                action = Intent.ACTION_DIAL;
                if (uriStr.isEmpty()) {
                    uriStr = "tel:";
                }
            } else if ("camera".equals(alias)) {
                action = MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA;
            } else if ("files".equals(alias)) {
                action = Intent.ACTION_MAIN;
            } else if ("calculator".equals(alias) || "calendar".equals(alias)
                    || "contacts".equals(alias) || "email".equals(alias)
                    || "gallery".equals(alias) || "messaging".equals(alias)
                    || "music".equals(alias)) {
                action = Intent.ACTION_MAIN;
            } else {
                return Json.error("unknown_alias");
            }
        }

        if (uriStr.isEmpty() && action.isEmpty() && componentStr.isEmpty()
                && alias.isEmpty() && pkg.isEmpty()) {
            return Json.error("missing_target");
        }

        // 安全校验：解析 URI 并严格禁止 file / intent / android-app 协议及内部 FileProvider 权威域
        if (!uriStr.isEmpty()) {
            String lowerUri = uriStr.toLowerCase(Locale.ROOT);
            Uri parsedCheck = null;
            try {
                parsedCheck = Uri.parse(uriStr);
            } catch (Throwable ignored) {
            }
            String scheme = parsedCheck != null && parsedCheck.getScheme() != null
                    ? parsedCheck.getScheme().trim().toLowerCase(Locale.ROOT)
                    : "";
            boolean forbiddenScheme = "file".equals(scheme)
                    || "intent".equals(scheme)
                    || "android-app".equals(scheme)
                    || lowerUri.startsWith("file:")
                    || lowerUri.startsWith("intent:")
                    || lowerUri.startsWith("android-app:");
            boolean forbiddenContent = false;
            if ("content".equals(scheme) && parsedCheck != null) {
                String auth = parsedCheck.getAuthority();
                if (auth != null) {
                    int at = auth.lastIndexOf('@');
                    if (at >= 0) {
                        auth = auth.substring(at + 1);
                    }
                    String lowerAuth = auth.trim().toLowerCase(Locale.ROOT);
                    if (lowerAuth.startsWith("com.local.droidhand")) {
                        forbiddenContent = true;
                    }
                }
                String host = parsedCheck.getHost();
                if (host != null && host.trim().toLowerCase(Locale.ROOT)
                        .startsWith("com.local.droidhand")) {
                    forbiddenContent = true;
                }
            } else if (lowerUri.startsWith("content://com.local.droidhand")) {
                forbiddenContent = true;
            }
            if (forbiddenScheme || forbiddenContent) {
                JSONObject err = Json.error("uri_scheme_forbidden");
                err.put("uri", uriStr);
                return err;
            }
        }
        if ("android.intent.action.CALL".equalsIgnoreCase(action)
                || Intent.ACTION_CALL.equalsIgnoreCase(action)) {
            return Json.error("action_forbidden");
        }
        if (!uriStr.isEmpty() && uriStr.toLowerCase(Locale.ROOT).startsWith("tel:")) {
            if (action.isEmpty()) {
                action = Intent.ACTION_DIAL;
            } else if (!Intent.ACTION_DIAL.equals(action) && !Intent.ACTION_VIEW.equals(action)) {
                return Json.error("action_forbidden");
            }
        }

        if (!pkg.isEmpty() && ProtectedPackages.isBlockedOrProtected(context, pkg)) {
            return WindowCollector.protectedBlockedError(pkg);
        }
        ComponentName explicitComponent = null;
        if (!componentStr.isEmpty()) {
            explicitComponent = ComponentName.unflattenFromString(componentStr);
            if (explicitComponent == null) {
                return Json.error("invalid_component");
            }
            if (ProtectedPackages.isBlockedOrProtected(
                    context, explicitComponent.getPackageName())) {
                return WindowCollector.protectedBlockedError(explicitComponent.getPackageName());
            }
        }

        Intent intent = buildCategoryOrActionIntent(alias, action);
        if (!uriStr.isEmpty()) {
            Uri parsed = Uri.parse(uriStr);
            if (!mime.isEmpty()) {
                intent.setDataAndType(parsed, mime);
            } else {
                intent.setData(parsed);
            }
        } else if (!mime.isEmpty()) {
            intent.setType(mime);
        }

        if (explicitComponent != null) {
            intent.setComponent(explicitComponent);
        } else if (!pkg.isEmpty()) {
            intent.setPackage(pkg);
        }

        // 强制清除任何 selector 与 URI 授权 flags，防止 Intent.parseUri 类绕过
        intent.setSelector(null);
        intent.removeFlags(GRANT_FLAGS_MASK);

        JSONObject extrasObj = req.optJSONObject("extras");
        if (extrasObj != null) {
            applyJsonExtras(intent, extrasObj);
        }

        // 强制 PackageManager 全量解析所有候选 Activity 并过 ProtectedPackages 校验
        PackageManager pm = context.getPackageManager();
        String resolvedPkg = pkg;
        if (explicitComponent != null) {
            resolvedPkg = explicitComponent.getPackageName();
        }
        String resolvedComponent = componentStr;
        if (pm != null) {
            List<ResolveInfo> candidates = pm.queryIntentActivities(
                    intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (candidates != null) {
                for (ResolveInfo ri : candidates) {
                    if (ri != null && ri.activityInfo != null) {
                        String cPkg = ri.activityInfo.packageName;
                        if (ProtectedPackages.isBlockedOrProtected(context, cPkg)) {
                            return WindowCollector.protectedBlockedError(cPkg);
                        }
                        if (resolvedPkg.isEmpty()) {
                            resolvedPkg = cPkg;
                        }
                        if (resolvedComponent.isEmpty()) {
                            resolvedComponent = new ComponentName(
                                    cPkg, ri.activityInfo.name).flattenToShortString();
                        }
                    }
                }
            }
            ResolveInfo single = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (single != null && single.activityInfo != null) {
                String sPkg = single.activityInfo.packageName;
                if (ProtectedPackages.isBlockedOrProtected(context, sPkg)) {
                    return WindowCollector.protectedBlockedError(sPkg);
                }
                if (resolvedPkg.isEmpty()) {
                    resolvedPkg = sPkg;
                }
                if (resolvedComponent.isEmpty()) {
                    resolvedComponent = new ComponentName(
                            sPkg, single.activityInfo.name).flattenToShortString();
                }
            } else if ((candidates == null || candidates.isEmpty()) && explicitComponent == null) {
                JSONObject notFound = Json.error("activity_not_found");
                if (!uriStr.isEmpty()) {
                    notFound.put("uri", uriStr);
                }
                if (!action.isEmpty()) {
                    notFound.put("action", action);
                }
                return notFound;
            }
        }

        if (display > 0) {
            boolean forceRelaunch = req.optBoolean("force_relaunch", false);
            boolean allowMainConflict = req.optBoolean("allow_main_conflict", false);
            if (!resolvedPkg.isEmpty() && !ProtectedPackages.isVscreenAppAllowed(context, resolvedPkg)) {
                JSONObject denied = Json.error("vscreen_app_not_allowed");
                denied.put("package", resolvedPkg);
                denied.put("allowlist_mode", ProtectedPackages.isVscreenAllowlistMode(context));
                denied.put("hint", "目标应用不在虚拟屏白名单内（或已被用户加入黑名单），请在 DroidHand 主界面调整应用管控策略");
                return denied;
            }
            if (!resolvedPkg.isEmpty() && !allowMainConflict
                    && service != null && service.isPackageOnMainDisplay(resolvedPkg)) {
                if (!forceRelaunch) {
                    JSONObject conflict = Json.error("app_active_on_main_display");
                    conflict.put("package", resolvedPkg);
                    conflict.put("display", display);
                    conflict.put("active_on_display", 0);
                    conflict.put("hint", "目标应用正在主屏前台运行，已拦截以防抢走用户窗口；请先在主屏切走该应用，或在用户授权后传 force_relaunch=true");
                    return conflict;
                }
                if (!SafetyPolicy.isAutoApproveRelaunch(context)) {
                    JSONObject needApproval = Json.error("relaunch_approval_required");
                    needApproval.put("package", resolvedPkg);
                    needApproval.put("display", display);
                    needApproval.put("active_on_display", 0);
                    needApproval.put("hint", "目标应用正在主屏运行，当前未开启「主屏冲突自动重启授权」；请让用户在 DroidHand 主界面授权，或手动切走该应用");
                    return needApproval;
                }
            }
            boolean effectiveForceRelaunch = forceRelaunch
                    && SafetyPolicy.isAutoApproveRelaunch(context);
            JSONObject spec = new JSONObject();
            if (!uriStr.isEmpty()) {
                spec.put("uri", uriStr);
            }
            if (!action.isEmpty()) {
                spec.put("action", action);
            }
            if (!componentStr.isEmpty()) {
                spec.put("component", componentStr);
            } else if (!pkg.isEmpty()) {
                spec.put("package", pkg);
            }
            if (!mime.isEmpty()) {
                spec.put("mime", mime);
            }
            if (extrasObj != null) {
                spec.put("extras", extrasObj);
            }
            spec.put("display_id", display);
            spec.put("multiple_task", multipleTask);
            if (effectiveForceRelaunch) {
                spec.put("force_relaunch", true);
            }
            if (allowMainConflict) {
                spec.put("allow_main_conflict", true);
            }
            spec.put("grant_read_uri", false);
            try {
                JSONObject vsRes = VscreenManager.startActivity(context, spec);
                if (vsRes == null) {
                    return Json.error("core_unreachable");
                }
                if (!vsRes.optBoolean("ok", false)
                        && "app_active_on_main_display".equals(vsRes.optString("error"))
                        && forceRelaunch && !effectiveForceRelaunch) {
                    vsRes.put("error", "relaunch_approval_required");
                    vsRes.put("hint", "目标应用正在主屏运行，当前未开启「主屏冲突自动重启授权」；请让用户在 DroidHand 主界面授权");
                }
                vsRes.put("display", display);
                if (!resolvedPkg.isEmpty() && !vsRes.has("package")) {
                    vsRes.put("package", resolvedPkg);
                }
                if (!resolvedComponent.isEmpty()) {
                    vsRes.put("component", resolvedComponent);
                }
                DroidAccessibilityService.invalidateRequestScope();
                return vsRes;
            } catch (Exception e) {
                JSONObject err = Json.error("start_activity_failed");
                err.put("detail", String.valueOf(e.getMessage()));
                return err;
            }
        }

        if (isKeyguardLocked(context)) {
            JSONObject err = Json.error("keyguard_locked");
            err.put("hint", "设备处于锁屏状态，请先解锁后再启动页面");
            return err;
        }

        int flags = Intent.FLAG_ACTIVITY_NEW_TASK
                | (multipleTask ? Intent.FLAG_ACTIVITY_MULTIPLE_TASK : 0);
        intent.addFlags(flags);
        Context launcher = service != null ? service : context;
        try {
            launcher.startActivity(intent);
            DroidAccessibilityService.invalidateRequestScope();
            JSONObject ok = Json.ok();
            ok.put("display", 0);
            ok.put("package", resolvedPkg);
            if (!resolvedComponent.isEmpty()) {
                ok.put("component", resolvedComponent);
            }
            if (!action.isEmpty()) {
                ok.put("action", action);
            }
            if (!uriStr.isEmpty()) {
                ok.put("uri", uriStr);
            }
            return ok;
        } catch (ActivityNotFoundException e) {
            JSONObject err = Json.error("activity_not_found");
            err.put("detail", String.valueOf(e.getMessage()));
            return err;
        } catch (SecurityException e) {
            JSONObject err = Json.error("launch_security_exception");
            err.put("detail", String.valueOf(e.getMessage()));
            return err;
        } catch (Throwable t) {
            JSONObject err = Json.error("launch_failed");
            err.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
            return err;
        }
    }

    private static boolean isKnownAlias(String alias) {
        if (SETTINGS_ALIASES.containsKey(alias)) {
            return true;
        }
        return "app_info".equals(alias) || "app_details".equals(alias)
                || "browser".equals(alias) || "dial".equals(alias)
                || "phone".equals(alias) || "camera".equals(alias)
                || "files".equals(alias) || "calculator".equals(alias)
                || "calendar".equals(alias) || "contacts".equals(alias)
                || "email".equals(alias) || "gallery".equals(alias)
                || "messaging".equals(alias) || "music".equals(alias);
    }

    private static Intent buildCategoryOrActionIntent(String alias, String action) {
        if ("files".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_FILES);
            return i;
        }
        if ("calculator".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_CALCULATOR);
            return i;
        }
        if ("calendar".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_CALENDAR);
            return i;
        }
        if ("contacts".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_CONTACTS);
            return i;
        }
        if ("email".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_EMAIL);
            return i;
        }
        if ("gallery".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_GALLERY);
            return i;
        }
        if ("messaging".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_MESSAGING);
            return i;
        }
        if ("music".equals(alias)) {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_APP_MUSIC);
            return i;
        }
        Intent intent = new Intent();
        if (!action.isEmpty()) {
            intent.setAction(action);
        } else {
            intent.setAction(Intent.ACTION_VIEW);
        }
        return intent;
    }

    static JSONObject getShortcuts(Context context, String pkg) throws JSONException {
        if (context == null) {
            return Json.error("missing_context");
        }
        String p = pkg == null ? "" : pkg.trim();
        if (p.isEmpty()) {
            return Json.error("missing_package");
        }
        if (!PKG_PATTERN.matcher(p).matches()) {
            return Json.error("invalid_package");
        }
        if (ProtectedPackages.isBlockedOrProtected(context, p)) {
            return WindowCollector.protectedBlockedError(p);
        }
        try {
            JSONObject res = VscreenManager.shortcuts(context, p);
            if (res == null) {
                return Json.error("core_unreachable");
            }
            JSONArray arr = res.optJSONArray("shortcuts");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String text = item.optString("label", "") + " "
                            + item.optString("short_label", "") + " "
                            + item.optString("long_label", "") + " "
                            + item.optString("id", "");
                    if (isSensitiveShortcutText(text)) {
                        item.put("blocked", true);
                    }
                }
            }
            return res;
        } catch (Exception e) {
            JSONObject err = Json.error("shortcuts_query_failed");
            err.put("detail", String.valueOf(e.getMessage()));
            return err;
        }
    }

    static JSONObject launchShortcut(Context context, String pkg, String id, int display)
            throws JSONException {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (context == null) {
            return Json.error("missing_context");
        }
        String p = pkg == null ? "" : pkg.trim();
        String shortcutId = id == null ? "" : id.trim();
        if (p.isEmpty()) {
            return Json.error("missing_package");
        }
        if (!PKG_PATTERN.matcher(p).matches()) {
            return Json.error("invalid_package");
        }
        if (shortcutId.isEmpty()) {
            return Json.error("missing_shortcut_id");
        }
        if (ProtectedPackages.isBlockedOrProtected(context, p)) {
            return WindowCollector.protectedBlockedError(p);
        }
        if (isSensitiveShortcutText(shortcutId)) {
            JSONObject err = Json.error("shortcut_blocked");
            err.put("package", p);
            err.put("id", shortcutId);
            err.put("hint", "支付/收款/转账/扫一扫付款类快捷方式已被安全策略拦截");
            return err;
        }

        // 若核心在线，先核对快捷方式列表中的真实 label 是否命中拦截词
        try {
            JSONObject listRes = getShortcuts(context, p);
            if (listRes != null && listRes.optBoolean("ok", false)) {
                JSONArray arr = listRes.optJSONArray("shortcuts");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item != null && shortcutId.equals(item.optString("id", ""))) {
                            if (item.optBoolean("blocked", false)) {
                                JSONObject err = Json.error("shortcut_blocked");
                                err.put("package", p);
                                err.put("id", shortcutId);
                                err.put("label", item.optString("label", ""));
                                return err;
                            }
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (display == 0 && isKeyguardLocked(context)) {
            return Json.error("keyguard_locked");
        }

        try {
            LauncherApps launcherApps =
                    (LauncherApps) context.getSystemService(Context.LAUNCHER_APPS_SERVICE);
            if (launcherApps == null) {
                return Json.error("launcher_apps_unavailable");
            }
            Bundle optsBundle = null;
            if (display > 0) {
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(display);
                optsBundle = opts.toBundle();
            }
            launcherApps.startShortcut(p, shortcutId, null, optsBundle, Process.myUserHandle());
            DroidAccessibilityService.invalidateRequestScope();
            JSONObject ok = Json.ok();
            ok.put("package", p);
            ok.put("id", shortcutId);
            ok.put("display", Math.max(0, display));
            return ok;
        } catch (SecurityException se) {
            JSONObject err = Json.error("shortcut_launch_forbidden");
            err.put("package", p);
            err.put("id", shortcutId);
            err.put("detail", String.valueOf(se.getMessage()));
            return err;
        } catch (ActivityNotFoundException | IllegalStateException e) {
            JSONObject err = Json.error("shortcut_not_found");
            err.put("package", p);
            err.put("id", shortcutId);
            err.put("detail", String.valueOf(e.getMessage()));
            return err;
        } catch (Throwable t) {
            JSONObject err = Json.error("shortcut_launch_failed");
            err.put("package", p);
            err.put("id", shortcutId);
            err.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
            return err;
        }
    }

    static boolean isSensitiveShortcutText(String text) {
        return text != null && PAYMENT_SHORTCUT_PATTERN.matcher(text).find();
    }

    static JSONObject shareFile(Context context, JSONObject body) throws JSONException {
        return shareFile(context, null, body);
    }

    static JSONObject shareFile(Context context, DroidAccessibilityService service,
                                JSONObject body) throws JSONException {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (context == null) {
            return Json.error("missing_context");
        }
        JSONObject req = body == null ? new JSONObject() : body;
        String filePath = req.optString("file_path", "").trim();
        if (filePath.isEmpty()) {
            filePath = req.optString("path", "").trim();
        }
        String base64 = req.optString("base64", "").trim();
        String filename = req.optString("filename", "").trim();
        String mime = req.optString("mime", "").trim();
        String targetPkg = req.optString("package", "").trim();
        int display = Math.max(0, req.optInt("display", 0));

        if (filePath.isEmpty() && base64.isEmpty()) {
            return Json.error("missing_file");
        }
        if (!targetPkg.isEmpty() && ProtectedPackages.isBlockedOrProtected(context, targetPkg)) {
            return WindowCollector.protectedBlockedError(targetPkg);
        }
        if (display > 0 && !targetPkg.isEmpty()
                && !ProtectedPackages.isVscreenAppAllowed(context, targetPkg)) {
            JSONObject denied = Json.error("vscreen_app_not_allowed");
            denied.put("package", targetPkg);
            denied.put("allowlist_mode", ProtectedPackages.isVscreenAllowlistMode(context));
            denied.put("hint", "目标应用不在虚拟屏白名单内（或已被用户加入黑名单）");
            return denied;
        }

        if (mime.isEmpty()) {
            mime = inferMimeType(filename, filePath);
        }
        if (!MIME_PATTERN.matcher(mime).matches()) {
            JSONObject err = Json.error("invalid_mime");
            err.put("mime", mime);
            return err;
        }

        if (!filePath.isEmpty()) {
            File src = new File(filePath);
            try {
                if (Files.isSymbolicLink(src.toPath())) {
                    return Json.error("forbidden_symlink");
                }
                File canonicalSrc = src.getCanonicalFile();
                if (isInsideOwnDataDir(context, src) || isInsideOwnDataDir(context, canonicalSrc)) {
                    return Json.error("forbidden_path");
                }
                if (!canonicalSrc.exists() || !canonicalSrc.isFile()) {
                    return Json.error("file_not_found");
                }
                if (canonicalSrc.length() > DroidFileProvider.MAX_FILE_BYTES) {
                    return Json.error("file_too_large");
                }
            } catch (IOException e) {
                JSONObject err = Json.error("share_prepare_failed");
                err.put("detail", String.valueOf(e.getMessage()));
                return err;
            }
        }

        Uri contentUri;
        try {
            if (!filePath.isEmpty()) {
                contentUri = DroidFileProvider.prepareSharedFile(
                        context, filePath, null, filename);
            } else {
                contentUri = DroidFileProvider.prepareSharedBase64(context, base64, filename);
            }
        } catch (SecurityException se) {
            JSONObject err = Json.error("forbidden_path");
            err.put("detail", String.valueOf(se.getMessage()));
            return err;
        } catch (FileNotFoundException fnfe) {
            return Json.error("file_not_found");
        } catch (IOException ioe) {
            String msg = String.valueOf(ioe.getMessage());
            if (msg.contains("32MB")) {
                return Json.error("file_too_large");
            }
            JSONObject err = Json.error("share_prepare_failed");
            err.put("detail", msg);
            return err;
        }

        Intent sendIntent = new Intent(Intent.ACTION_SEND);
        sendIntent.setType(mime);
        sendIntent.putExtra(Intent.EXTRA_STREAM, contentUri);
        String clipLabel = filename.isEmpty() ? contentUri.getLastPathSegment() : filename;
        sendIntent.setClipData(ClipData.newUri(
                context.getContentResolver(), clipLabel, contentUri));
        String extraText = req.optString("text", "");
        if (!extraText.isEmpty()) {
            sendIntent.putExtra(Intent.EXTRA_TEXT, extraText);
        }
        String subject = req.optString("subject", "");
        if (!subject.isEmpty()) {
            sendIntent.putExtra(Intent.EXTRA_SUBJECT, subject);
        }
        sendIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!targetPkg.isEmpty()) {
            sendIntent.setPackage(targetPkg);
        }

        PackageManager pm = context.getPackageManager();
        if (pm != null) {
            List<ResolveInfo> resolved = pm.queryIntentActivities(
                    sendIntent, PackageManager.MATCH_DEFAULT_ONLY);
            if (resolved != null) {
                for (ResolveInfo ri : resolved) {
                    if (ri != null && ri.activityInfo != null) {
                        String rPkg = ri.activityInfo.packageName;
                        if (ProtectedPackages.isBlockedOrProtected(context, rPkg)) {
                            return WindowCollector.protectedBlockedError(rPkg);
                        }
                    }
                }
            }
            ResolveInfo single = pm.resolveActivity(sendIntent, PackageManager.MATCH_DEFAULT_ONLY);
            if (single != null && single.activityInfo != null) {
                String rPkg = single.activityInfo.packageName;
                if (ProtectedPackages.isBlockedOrProtected(context, rPkg)) {
                    return WindowCollector.protectedBlockedError(rPkg);
                }
                if (display > 0 && !ProtectedPackages.isVscreenAppAllowed(context, rPkg)) {
                    JSONObject denied = Json.error("vscreen_app_not_allowed");
                    denied.put("package", rPkg);
                    denied.put("allowlist_mode", ProtectedPackages.isVscreenAllowlistMode(context));
                    denied.put("hint", "目标应用不在虚拟屏白名单内（或已被用户加入黑名单）");
                    return denied;
                }
            } else if ((resolved == null || resolved.isEmpty()) && !targetPkg.isEmpty()) {
                return Json.error("share_target_not_found");
            }
        }

        if (display == 0 && isKeyguardLocked(context)) {
            return Json.error("keyguard_locked");
        }

        if (!targetPkg.isEmpty()) {
            try {
                context.grantUriPermission(
                        targetPkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {
            }
        }

        Context launcher = service != null ? service : context;
        try {
            if (display > 0) {
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(display);
                launcher.startActivity(sendIntent, opts.toBundle());
            } else {
                launcher.startActivity(sendIntent);
            }
            DroidAccessibilityService.invalidateRequestScope();
            JSONObject ok = Json.ok();
            ok.put("uri", contentUri.toString());
            ok.put("mime", mime);
            ok.put("display", display);
            if (!targetPkg.isEmpty()) {
                ok.put("package", targetPkg);
            }
            return ok;
        } catch (ActivityNotFoundException e) {
            return Json.error("share_target_not_found");
        } catch (SecurityException e) {
            JSONObject err = Json.error("share_security_exception");
            err.put("detail", String.valueOf(e.getMessage()));
            return err;
        } catch (Throwable t) {
            JSONObject err = Json.error("share_failed");
            err.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
            return err;
        }
    }

    private static boolean isInsideOwnDataDir(Context ctx, File targetFile) throws IOException {
        if (ctx == null || targetFile == null) {
            return false;
        }
        String rawPath = targetFile.getPath();
        String canonicalPath = targetFile.getCanonicalPath();
        ApplicationInfo info = ctx.getApplicationInfo();
        if (info != null && info.dataDir != null && !info.dataDir.isEmpty()) {
            if (matchesDirPrefix(rawPath, canonicalPath, new File(info.dataDir))) {
                return true;
            }
        }
        File filesParent = ctx.getFilesDir() != null ? ctx.getFilesDir().getParentFile() : null;
        if (filesParent != null && matchesDirPrefix(rawPath, canonicalPath, filesParent)) {
            return true;
        }
        String pkg = "";
        try {
            pkg = ctx.getPackageName();
        } catch (Throwable ignored) {
        }
        if (pkg != null && !pkg.isEmpty()) {
            String[] knownRoots = new String[]{
                    "/data/data/" + pkg,
                    "/data/user/0/" + pkg,
                    "/data/user_de/0/" + pkg
            };
            for (String root : knownRoots) {
                if (matchesDirPrefix(rawPath, canonicalPath, new File(root))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesDirPrefix(String rawPath, String canonicalPath, File dir)
            throws IOException {
        String rawDir = dir.getPath();
        String rawPrefix = rawDir.endsWith(File.separator) ? rawDir : rawDir + File.separator;
        if (rawPath.equals(rawDir) || rawPath.startsWith(rawPrefix)) {
            return true;
        }
        String canonDir = dir.getCanonicalPath();
        String canonPrefix = canonDir.endsWith(File.separator)
                ? canonDir : canonDir + File.separator;
        return canonicalPath.equals(canonDir) || canonicalPath.startsWith(canonPrefix);
    }

    private static String inferMimeType(String filename, String filePath) {
        String name = !filename.isEmpty() ? filename : new File(filePath).getName();
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < name.length()) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime != null && !mime.isEmpty()) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    private static boolean isKeyguardLocked(Context context) {
        try {
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void applyJsonExtras(Intent intent, JSONObject extrasObj) {
        JSONArray keys = extrasObj.names();
        if (keys == null) {
            return;
        }
        for (int i = 0; i < keys.length(); i++) {
            String k = keys.optString(i, "");
            if (k.isEmpty()) {
                continue;
            }
            Object v = extrasObj.opt(k);
            if (v instanceof Boolean) {
                intent.putExtra(k, (Boolean) v);
            } else if (v instanceof Integer) {
                intent.putExtra(k, (Integer) v);
            } else if (v instanceof Long) {
                intent.putExtra(k, (Long) v);
            } else if (v instanceof Double) {
                intent.putExtra(k, (Double) v);
            } else if (v != null && v != JSONObject.NULL) {
                intent.putExtra(k, String.valueOf(v));
            }
        }
    }
}
