package com.local.droidhand;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 内置通知监听服务：
 * - 维护最近 200 条非受保护通知的环形缓冲区。
 * - 严格按 ProtectedPackages.isBlockedOrProtected(ctx, pkg) 过滤（含宿主包与自身包名）。
 * - 对 2FA / OTP / 验证码 / 敏感金融验证码通知自动脱敏为 "[REDACTED_2FA]"，并剥离 PendingIntent/RemoteInput 引用。
 * - 在脱敏、环形淘汰、通知移除时立即清理 PendingIntent/RemoteInput 引用，防止内存滞留或越权重放。
 * - 支持 NOTIF_LOCK 长轮询等待新通知，以及通过 RemoteInput 后台直接回复（捕获 CanceledException -> notification_expired）。
 */
public class DroidNotificationListener extends NotificationListenerService {

    private static final String TAG = "DroidHandNotif";
    public static final int MAX_ENTRIES = 200;
    public static final String REDACTED_2FA = "[REDACTED_2FA]";
    public static final Object NOTIF_LOCK = new Object();

    private static final Pattern OTP_KEYWORD_PATTERN = Pattern.compile(
            "(验证码|校验码|动态码|安全码|动态口令|登录码|确认码|一次性密码"
                    + "|\\botp\\b|\\b2fa\\b|verification\\s*code|security\\s*code"
                    + "|auth(?:entication)?\\s*code|one[-\\s]*time\\s*(?:password|passcode|code)"
                    + "|passcode|pin\\s*code)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final String FINANCIAL_KEYWORDS =
            "(?:银行|信用卡|借记卡|储蓄卡|尾号|转账|汇款|扣款|交易|消费|支付密码|账户余额|余额|入账|支出|账单)";

    private static final Pattern FINANCIAL_OTP_PATTERN = Pattern.compile(
            "(?:"
                    + FINANCIAL_KEYWORDS
                    + ".{0,24}?(?:\\d{4,8}|\\d+(?:\\.\\d{1,2})?\\s*(?:元|rmb|cny)|密码|口令)"
                    + "|"
                    + "(?:\\d{4,8}|\\d+(?:\\.\\d{1,2})?\\s*(?:元|rmb|cny)|密码|口令).{0,24}?"
                    + FINANCIAL_KEYWORDS
                    + "|尾号\\s*\\d{4}"
                    + ")",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Deque<NotifEntry> RING_BUFFER = new ArrayDeque<>(MAX_ENTRIES);
    private static long nextId = 1L;
    private static volatile boolean connected = false;

    static final class NotifEntry {
        final long id;
        final String key;
        final String pkg;
        final String title;
        final String text;
        final long time;
        final boolean redacted;
        boolean canReply;
        PendingIntent replyIntent;
        RemoteInput[] remoteInputs;

        NotifEntry(long id, String key, String pkg, String title, String text, long time,
                   boolean redacted, PendingIntent replyIntent, RemoteInput[] remoteInputs) {
            this.id = id;
            this.key = key == null ? "" : key;
            this.pkg = pkg == null ? "" : pkg;
            this.title = title == null ? "" : title;
            this.text = text == null ? "" : text;
            this.time = time;
            this.redacted = redacted;
            if (redacted) {
                this.replyIntent = null;
                this.remoteInputs = null;
                this.canReply = false;
            } else {
                this.replyIntent = replyIntent;
                this.remoteInputs = remoteInputs;
                this.canReply = replyIntent != null && remoteInputs != null
                        && remoteInputs.length > 0;
            }
        }

        void clearActionRefs() {
            this.replyIntent = null;
            this.remoteInputs = null;
            this.canReply = false;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            Json.put(o, "id", id);
            Json.put(o, "key", key);
            Json.put(o, "package", pkg);
            Json.put(o, "title", title);
            Json.put(o, "text", text);
            Json.put(o, "time", time);
            Json.put(o, "can_reply", canReply);
            Json.put(o, "redacted", redacted);
            return o;
        }
    }

    public static boolean isConnected() {
        return connected;
    }

    public static boolean isEnabledInSettings(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            String flat = Settings.Secure.getString(
                    ctx.getContentResolver(), "enabled_notification_listeners");
            if (flat == null || flat.isEmpty()) {
                return false;
            }
            ComponentName cn = new ComponentName(ctx, DroidNotificationListener.class);
            return flat.contains(cn.flattenToString())
                    || flat.contains(cn.flattenToShortString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        connected = true;
        Log.i(TAG, "DroidNotificationListener connected");
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        Log.i(TAG, "DroidNotificationListener disconnected");
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        connected = false;
        synchronized (NOTIF_LOCK) {
            for (NotifEntry entry : RING_BUFFER) {
                entry.clearActionRefs();
            }
            NOTIF_LOCK.notifyAll();
        }
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.isEmpty() || ProtectedPackages.isBlockedOrProtected(this, pkg)) {
            return;
        }
        Notification notif = sbn.getNotification();
        if (notif == null) {
            return;
        }

        Bundle extras = notif.extras;
        String title = extractCharSeq(extras, Notification.EXTRA_TITLE);
        String text = extractCharSeq(extras, Notification.EXTRA_BIG_TEXT);
        if (text.isEmpty()) {
            text = extractCharSeq(extras, Notification.EXTRA_TEXT);
        }
        if (text.isEmpty()) {
            text = extractCharSeq(extras, Notification.EXTRA_SUB_TEXT);
        }
        if (text.isEmpty() && notif.tickerText != null) {
            text = notif.tickerText.toString();
        }

        boolean sensitive = isSensitive2faOrFinancial(title, text);
        String storedTitle = title;
        String storedText = text;
        PendingIntent replyIntent = null;
        RemoteInput[] replyInputs = null;

        if (sensitive) {
            if (isSensitive2faOrFinancial(title, "")) {
                storedTitle = REDACTED_2FA;
            }
            storedText = REDACTED_2FA;
        } else if (notif.actions != null) {
            for (Notification.Action action : notif.actions) {
                if (action == null || action.actionIntent == null) {
                    continue;
                }
                RemoteInput[] inputs = action.getRemoteInputs();
                if (inputs != null && inputs.length > 0) {
                    replyIntent = action.actionIntent;
                    replyInputs = inputs;
                    break;
                }
            }
        }

        synchronized (NOTIF_LOCK) {
            while (RING_BUFFER.size() >= MAX_ENTRIES) {
                NotifEntry evicted = RING_BUFFER.pollFirst();
                if (evicted != null) {
                    evicted.clearActionRefs();
                }
            }
            NotifEntry entry = new NotifEntry(
                    nextId++,
                    sbn.getKey(),
                    pkg,
                    storedTitle,
                    storedText,
                    sbn.getPostTime(),
                    sensitive,
                    replyIntent,
                    replyInputs
            );
            RING_BUFFER.addLast(entry);
            NOTIF_LOCK.notifyAll();
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        String key = sbn.getKey();
        if (key == null || key.isEmpty()) {
            return;
        }
        synchronized (NOTIF_LOCK) {
            for (NotifEntry entry : RING_BUFFER) {
                if (key.equals(entry.key)) {
                    entry.clearActionRefs();
                }
            }
        }
    }

    static boolean isSensitive2faOrFinancial(String title, String text) {
        String combined = (title == null ? "" : title) + "\n" + (text == null ? "" : text);
        return OTP_KEYWORD_PATTERN.matcher(combined).find()
                || FINANCIAL_OTP_PATTERN.matcher(combined).find();
    }

    private static String extractCharSeq(Bundle extras, String key) {
        if (extras == null) {
            return "";
        }
        try {
            CharSequence cs = extras.getCharSequence(key);
            return cs == null ? "" : cs.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static JSONObject listNotifications(Context ctx, int limit,
                                             String pkgFilter, long sinceId) {
        if (pkgFilter != null && !pkgFilter.isEmpty()
                && ProtectedPackages.isBlockedOrProtected(ctx, pkgFilter)) {
            return Json.error("protected_package_blocked");
        }
        int clampedLimit = limit <= 0 ? 50 : Math.min(limit, MAX_ENTRIES);
        List<NotifEntry> matched = new ArrayList<>();
        long latestId = 0L;
        synchronized (NOTIF_LOCK) {
            for (NotifEntry entry : RING_BUFFER) {
                if (entry.id > latestId) {
                    latestId = entry.id;
                }
                if (entry.id <= sinceId) {
                    continue;
                }
                if (ProtectedPackages.isBlockedOrProtected(ctx, entry.pkg)) {
                    continue;
                }
                if (pkgFilter != null && !pkgFilter.isEmpty() && !pkgFilter.equals(entry.pkg)) {
                    continue;
                }
                matched.add(entry);
            }
        }
        int start = Math.max(0, matched.size() - clampedLimit);
        JSONArray arr = new JSONArray();
        for (int i = start; i < matched.size(); i++) {
            arr.put(matched.get(i).toJson());
        }
        JSONObject out = Json.ok();
        Json.put(out, "connected", isConnected());
        Json.put(out, "enabled", isEnabledInSettings(ctx));
        Json.put(out, "latest_id", latestId);
        Json.put(out, "count", arr.length());
        Json.put(out, "notifications", arr);
        return out;
    }

    public static JSONObject waitNotification(Context ctx, String pkgFilter,
                                            long afterId, long timeoutMs) {
        if (pkgFilter != null && !pkgFilter.isEmpty()
                && ProtectedPackages.isBlockedOrProtected(ctx, pkgFilter)) {
            return Json.error("protected_package_blocked");
        }
        long clampedTimeout = timeoutMs <= 0L ? 10000L : Math.min(timeoutMs, 25000L);
        long start = SystemClock.elapsedRealtime();
        long deadline = start + clampedTimeout;

        synchronized (NOTIF_LOCK) {
            while (true) {
                for (NotifEntry entry : RING_BUFFER) {
                    if (entry.id <= afterId) {
                        continue;
                    }
                    if (ProtectedPackages.isBlockedOrProtected(ctx, entry.pkg)) {
                        continue;
                    }
                    if (pkgFilter != null && !pkgFilter.isEmpty()
                            && !pkgFilter.equals(entry.pkg)) {
                        continue;
                    }
                    JSONObject ok = Json.ok();
                    Json.put(ok, "matched", true);
                    Json.put(ok, "waited_ms", SystemClock.elapsedRealtime() - start);
                    Json.put(ok, "notification", entry.toJson());
                    return ok;
                }
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) {
                    JSONObject timeout = Json.error("wait_timeout");
                    Json.put(timeout, "matched", false);
                    Json.put(timeout, "waited_ms", SystemClock.elapsedRealtime() - start);
                    return timeout;
                }
                try {
                    NOTIF_LOCK.wait(Math.min(remaining, 500L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Json.error("interrupted");
                }
            }
        }
    }

    public static JSONObject replyNotification(Context ctx, String key, long id,
                                             String replyText, String policy,
                                             String confirmToken) {
        if (ctx == null) {
            return Json.error("missing_context");
        }
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (replyText == null || replyText.isEmpty()) {
            return Json.error("empty_reply_text");
        }

        String targetPkg;
        String targetKey;
        long targetId;
        String targetTitle;
        boolean redacted;
        PendingIntent actionIntent;
        RemoteInput[] inputs;

        synchronized (NOTIF_LOCK) {
            NotifEntry found = null;
            for (NotifEntry entry : RING_BUFFER) {
                if (key != null && !key.isEmpty()) {
                    if (key.equals(entry.key)) {
                        found = entry;
                    }
                } else if (id > 0L && entry.id == id) {
                    found = entry;
                    break;
                }
            }
            if (found == null) {
                return Json.error("notification_not_found");
            }
            targetPkg = found.pkg;
            targetKey = found.key;
            targetId = found.id;
            targetTitle = found.title;
            redacted = found.redacted;
            actionIntent = found.replyIntent;
            inputs = found.remoteInputs;
        }

        if (ProtectedPackages.isBlockedOrProtected(ctx, targetPkg)) {
            return Json.error("protected_package_blocked");
        }
        if (redacted) {
            return Json.error("redacted_notification_blocked");
        }
        if (actionIntent == null || inputs == null || inputs.length == 0) {
            return Json.error("notification_not_replyable");
        }

        String targetDesc = targetPkg + " (" + targetTitle + "): " + replyText;
        JSONObject gate = SafetyPolicy.checkOrCreateConfirmation(
                null, null, 0, "notifications_reply", targetDesc,
                policy == null ? "normal" : policy, false, confirmToken);
        if (gate != null && !gate.optBoolean("ok", false)) {
            return gate;
        }

        Bundle results = new Bundle();
        for (RemoteInput ri : inputs) {
            if (ri != null && ri.getResultKey() != null) {
                results.putCharSequence(ri.getResultKey(), replyText);
            }
        }
        Intent fillIn = new Intent();
        RemoteInput.addResultsToIntent(inputs, fillIn, results);

        try {
            actionIntent.send(ctx, 0, fillIn);
        } catch (PendingIntent.CanceledException e) {
            synchronized (NOTIF_LOCK) {
                for (NotifEntry entry : RING_BUFFER) {
                    if (entry.id == targetId) {
                        entry.clearActionRefs();
                    }
                }
            }
            return Json.error("notification_expired");
        } catch (Throwable t) {
            JSONObject err = Json.error("notification_reply_failed");
            Json.put(err, "detail", t.getMessage());
            return err;
        }

        JSONObject ok = Json.ok();
        Json.put(ok, "replied", true);
        Json.put(ok, "id", targetId);
        Json.put(ok, "key", targetKey);
        Json.put(ok, "package", targetPkg);
        return ok;
    }
}
