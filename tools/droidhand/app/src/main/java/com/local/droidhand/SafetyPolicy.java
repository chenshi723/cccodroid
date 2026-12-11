package com.local.droidhand;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 运行期安全策略（M1B）：
 * - 通知栏「急停 AI」Kill Switch（熔断所有写操作）
 * - L2 高危动作关键字识别（支付/转账/删除/卸载/确认购买/密码/安全/发送/发布/授权）
 * - --policy safe / --dry-run 红框预览图 + 30s 单次有效确认令牌（绑定 display/action/targetDigest）
 */
final class SafetyPolicy {

    static final long CONFIRM_TOKEN_TTL_MS = 30_000L;
    static final int MAX_TOKEN_CACHE_SIZE = 32;
    private static final int PREVIEW_MAX_DIM = 768;
    private static final int PREVIEW_JPEG_QUALITY = 65;

    private static final AtomicBoolean KILL_SWITCH = new AtomicBoolean(false);
    private static volatile Runnable killSwitchListener;

    private static final Object TOKEN_LOCK = new Object();
    private static final LinkedHashMap<String, ConfirmEntry> TOKEN_CACHE =
            new LinkedHashMap<>(MAX_TOKEN_CACHE_SIZE, 0.75f, false);
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final String[] ZH_L2_KEYWORDS = new String[]{
            "支付", "付款", "转账", "汇款", "充值", "提现",
            "购买", "下单", "提交订单", "确认订单", "确认支付", "确认付款",
            "确认购买", "确认转账", "立即购买", "去支付", "发红包", "结算",
            "删除", "确认删除", "清空", "卸载", "注销", "解绑",
            "授权", "同意并授权", "发送", "确认发送", "发布", "确认发布",
            "拨打", "密码", "安全", "交易"
    };

    private static final Pattern EN_L2_PATTERN = Pattern.compile(
            "\\b(?:pay|payment|pay\\s+now|purchase|confirm\\s+purchase|buy|buy\\s+now|"
                    + "checkout|place\\s+order|submit\\s+order|transfer|remit|withdraw|"
                    + "deposit|delete|erase|uninstall|remove\\s+account|deactivate|"
                    + "password|passcode|pin\\s+code|security|send|publish|authorize|"
                    + "grant\\s+permission|dial)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final class ConfirmEntry {
        final int display;
        final String action;
        final String targetDigest;
        final long expiresAtMs;

        ConfirmEntry(int display, String action, String targetDigest, long expiresAtMs) {
            this.display = display;
            this.action = action;
            this.targetDigest = targetDigest;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private SafetyPolicy() {
    }

    static boolean isKillSwitchActive() {
        return KILL_SWITCH.get();
    }

    static void setKillSwitchActive(boolean active) {
        KILL_SWITCH.set(active);
        notifyKillSwitchListener();
    }

    static boolean toggleKillSwitch() {
        boolean next;
        while (true) {
            boolean current = KILL_SWITCH.get();
            next = !current;
            if (KILL_SWITCH.compareAndSet(current, next)) {
                break;
            }
        }
        notifyKillSwitchListener();
        return next;
    }

    static void setKillSwitchListener(Runnable listener) {
        killSwitchListener = listener;
    }

    private static void notifyKillSwitchListener() {
        Runnable listener = killSwitchListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Throwable ignored) {
            }
        }
    }

    static boolean isL2HighRiskText(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        for (String kw : ZH_L2_KEYWORDS) {
            if (trimmed.contains(kw)) {
                return true;
            }
        }
        return EN_L2_PATTERN.matcher(trimmed).find();
    }

    /**
     * 检查是否允许立即执行：
     * - 返回 null 表示允许放行；
     * - 返回非 null JSONObject 表示拦截（dry_run_preview 或 confirmation_required）。
     */
    static JSONObject checkOrCreateConfirmation(Bitmap previewSource, Rect targetBounds,
                                              int display, String action, String targetDesc,
                                              String policy, boolean dryRun,
                                              String confirmToken) {
        return checkOrCreateConfirmation(
                previewSource, targetBounds, 0, 0, display, action, targetDesc,
                policy, dryRun, confirmToken);
    }

    /**
     * 检查是否允许立即执行，支持显式传入屏幕原始分辨率（screenW, screenH），
     * 确保 previewSource 已被预缩放（如 max=768）时仍按 screen -> preview 比例准确绘制红框。
     */
    static JSONObject checkOrCreateConfirmation(Bitmap previewSource, Rect targetBounds,
                                              int screenW, int screenH,
                                              int display, String action, String targetDesc,
                                              String policy, boolean dryRun,
                                              String confirmToken) {
        String normalizedPolicy = policy == null
                ? "normal" : policy.trim().toLowerCase(Locale.ROOT);
        String normalizedAction = action == null
                ? "" : action.trim().toLowerCase(Locale.ROOT);
        String desc = targetDesc == null ? "" : targetDesc.trim();
        boolean highRisk = isL2HighRiskText(desc) || isL2HighRiskText(normalizedAction);

        if (dryRun) {
            JSONObject res = Json.error("dry_run_preview");
            Json.put(res, "dry_run", true);
            Json.put(res, "executed", false);
            Json.put(res, "policy", normalizedPolicy);
            Json.put(res, "display", display);
            Json.put(res, "action", normalizedAction);
            Json.put(res, "target", desc);
            Json.put(res, "high_risk", highRisk);
            if (targetBounds != null) {
                Json.put(res, "bounds", boundsArray(targetBounds));
            }
            String preview = previewWithRedBoxBase64(previewSource, targetBounds, screenW, screenH);
            if (preview != null && !preview.isEmpty()) {
                Json.put(res, "preview_base64", preview);
                Json.put(res, "preview_mime", "image/jpeg");
            }
            Json.put(res, "hint", "dry-run 预览模式：未执行任何真实操作");
            return res;
        }

        if (!"safe".equals(normalizedPolicy) || !highRisk) {
            return null;
        }

        String targetDigest = computeTargetDigest(desc, targetBounds);
        long now = SystemClock.elapsedRealtime();

        if (confirmToken != null && !confirmToken.trim().isEmpty()) {
            if (consumeMatchingToken(confirmToken.trim(), display, normalizedAction,
                    targetDigest, now)) {
                return null;
            }
        }

        String issuedToken = issueToken(display, normalizedAction, targetDigest, now);
        JSONObject res = Json.error("confirmation_required");
        Json.put(res, "policy", normalizedPolicy);
        Json.put(res, "display", display);
        Json.put(res, "action", normalizedAction);
        Json.put(res, "target", desc);
        Json.put(res, "target_digest", targetDigest);
        Json.put(res, "confirm_token", issuedToken);
        Json.put(res, "expires_in_ms", CONFIRM_TOKEN_TTL_MS);
        if (targetBounds != null) {
            Json.put(res, "bounds", boundsArray(targetBounds));
        }
        String preview = previewWithRedBoxBase64(previewSource, targetBounds, screenW, screenH);
        if (preview != null && !preview.isEmpty()) {
            Json.put(res, "preview_base64", preview);
            Json.put(res, "preview_mime", "image/jpeg");
        }
        Json.put(res, "hint", "命中高危操作策略，请在 30s 内携带 confirm_token 重新提交确认");
        return res;
    }

    /**
     * 在截图副本上绘制红框与准星并返回 JPEG Base64。
     * source == null 或无效时安全返回 null，不抛 NPE。
     */
    static String previewWithRedBoxBase64(Bitmap source, Rect targetBounds) {
        return previewWithRedBoxBase64(source, targetBounds, 0, 0);
    }

    /**
     * 在截图副本上按屏幕坐标（screenW x screenH）到预览图（outW x outH）的准确缩放比例绘制红框与准星。
     * 当 screenW/screenH <= 0 时回退使用 source 自身宽高。
     */
    static String previewWithRedBoxBase64(Bitmap source, Rect targetBounds,
                                          int screenW, int screenH) {
        if (source == null || source.isRecycled()) {
            return null;
        }
        int srcW = source.getWidth();
        int srcH = source.getHeight();
        if (srcW <= 0 || srcH <= 0) {
            return null;
        }

        float scale = 1.0f;
        int outW = srcW;
        int outH = srcH;
        int maxDim = Math.max(srcW, srcH);
        if (maxDim > PREVIEW_MAX_DIM) {
            scale = PREVIEW_MAX_DIM / (float) maxDim;
            outW = Math.max(1, Math.round(srcW * scale));
            outH = Math.max(1, Math.round(srcH * scale));
        }

        int baseW = screenW > 0 ? screenW : srcW;
        int baseH = screenH > 0 ? screenH : srcH;
        float scaleX = outW / (float) Math.max(1, baseW);
        float scaleY = outH / (float) Math.max(1, baseH);

        Bitmap work = null;
        boolean shouldRecycle = false;
        try {
            if (scale < 1.0f) {
                Bitmap scaled = Bitmap.createScaledBitmap(source, outW, outH, true);
                if (scaled != null) {
                    if (scaled.isMutable() && scaled.getConfig() == Bitmap.Config.ARGB_8888) {
                        work = scaled;
                        shouldRecycle = (scaled != source);
                    } else {
                        work = scaled.copy(Bitmap.Config.ARGB_8888, true);
                        shouldRecycle = (work != null && work != source);
                        if (scaled != source && scaled != work && !scaled.isRecycled()) {
                            scaled.recycle();
                        }
                    }
                }
            } else {
                work = source.copy(Bitmap.Config.ARGB_8888, true);
                shouldRecycle = (work != null && work != source);
            }
            if (work == null) {
                return null;
            }

            if (targetBounds != null) {
                Canvas canvas = new Canvas(work);
                float left = Math.max(0f, Math.min(targetBounds.left * scaleX, outW - 1f));
                float top = Math.max(0f, Math.min(targetBounds.top * scaleY, outH - 1f));
                float right = Math.max(left + 1f, Math.min(targetBounds.right * scaleX, outW));
                float bottom = Math.max(top + 1f, Math.min(targetBounds.bottom * scaleY, outH));

                Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(0x28FF1744);
                canvas.drawRect(left, top, right, bottom, fill);

                float strokeW = Math.max(3f, outW / 180f);
                Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
                halo.setStyle(Paint.Style.STROKE);
                halo.setColor(0xAA000000);
                halo.setStrokeWidth(strokeW + 2f);
                canvas.drawRect(left, top, right, bottom, halo);

                Paint red = new Paint(Paint.ANTI_ALIAS_FLAG);
                red.setStyle(Paint.Style.STROKE);
                red.setColor(0xFFFF1744);
                red.setStrokeWidth(strokeW);
                canvas.drawRect(left, top, right, bottom, red);

                float cx = (left + right) * 0.5f;
                float cy = (top + bottom) * 0.5f;
                float arm = Math.max(8f, Math.min(20f, Math.min(right - left, bottom - top) * 0.35f));
                canvas.drawLine(cx - arm, cy, cx + arm, cy, red);
                canvas.drawLine(cx, cy - arm, cx, cy + arm, red);
            }

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            if (!work.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, buffer)) {
                return null;
            }
            return Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (shouldRecycle && work != null && !work.isRecycled()) {
                work.recycle();
            }
        }
    }

    private static boolean consumeMatchingToken(String token, int display, String action,
                                                String targetDigest, long now) {
        synchronized (TOKEN_LOCK) {
            purgeExpiredLocked(now);
            ConfirmEntry entry = TOKEN_CACHE.get(token);
            if (entry == null) {
                return false;
            }
            if (entry.display == display
                    && entry.action.equals(action)
                    && entry.targetDigest.equals(targetDigest)) {
                TOKEN_CACHE.remove(token);
                return true;
            }
            return false;
        }
    }

    private static String issueToken(int display, String action, String targetDigest, long now) {
        byte[] raw = new byte[16];
        RANDOM.nextBytes(raw);
        String token = toHex(raw);
        ConfirmEntry entry = new ConfirmEntry(
                display, action, targetDigest, now + CONFIRM_TOKEN_TTL_MS);
        synchronized (TOKEN_LOCK) {
            purgeExpiredLocked(now);
            while (TOKEN_CACHE.size() >= MAX_TOKEN_CACHE_SIZE) {
                Iterator<String> it = TOKEN_CACHE.keySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
            TOKEN_CACHE.put(token, entry);
        }
        return token;
    }

    private static void purgeExpiredLocked(long now) {
        Iterator<Map.Entry<String, ConfirmEntry>> it = TOKEN_CACHE.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ConfirmEntry> entry = it.next();
            if (entry.getValue() == null || now > entry.getValue().expiresAtMs) {
                it.remove();
            }
        }
    }

    private static String computeTargetDigest(String desc, Rect bounds) {
        String rectStr = bounds == null
                ? "none"
                : bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom;
        String payload = desc + "|" + rectStr;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            byte[] prefix = new byte[8];
            System.arraycopy(digest, 0, prefix, 0, 8);
            return toHex(prefix);
        } catch (Throwable t) {
            return Integer.toHexString(payload.hashCode());
        }
    }

    private static JSONArray boundsArray(Rect bounds) {
        JSONArray arr = new JSONArray();
        arr.put(bounds.left);
        arr.put(bounds.top);
        arr.put(bounds.right);
        arr.put(bounds.bottom);
        return arr;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
