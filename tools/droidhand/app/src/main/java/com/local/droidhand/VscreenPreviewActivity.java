package com.local.droidhand;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.Rational;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * 虚拟屏实时只读预览与画中画（PiP）窗口：
 * - 以低开销 JPEG 增量轮询（since_seq + 304）实时显示后台虚拟屏画面；
 * - 支持一键缩成角落画中画小窗，主屏照常使用手机；
 * - 提供「一键接管（急停 AI + 吊销控制租约）」与「销毁副屏」按钮。
 */
public class VscreenPreviewActivity extends Activity {

    public static final String EXTRA_DISPLAY_ID = "display_id";

    private static final long POLL_INTERVAL_MS = 380L;
    private static final long IDLE_POLL_INTERVAL_MS = 450L;
    private static final long OFFLINE_POLL_INTERVAL_MS = 1200L;

    private LinearLayout headerBar;
    private LinearLayout controlBar;
    private TextView tvTitle;
    private TextView tvMeta;
    private TextView tvBadge;
    private TextView tvEmpty;
    private ImageView ivFrame;
    private Button btnPip;
    private Button btnTakeover;
    private Button btnDestroy;

    private volatile boolean polling;
    private Thread pollThread;
    private volatile int displayId;
    private volatile int metaWidth;
    private volatile int metaHeight;
    private volatile int lastFrameWidth;
    private volatile int lastFrameHeight;
    private Bitmap currentBitmap;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        resolveTargetDisplay(getIntent());
        updateSafetyUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        resolveTargetDisplay(intent);
        updateSafetyUi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        updateSafetyUi();
        startPolling();
    }

    @Override
    protected void onStop() {
        stopPolling();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        if (ivFrame != null) {
            ivFrame.setImageDrawable(null);
        }
        if (currentBitmap != null && !currentBitmap.isRecycled()) {
            currentBitmap.recycle();
        }
        currentBitmap = null;
        super.onDestroy();
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode,
                                              Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        applyPipChrome(isInPictureInPictureMode);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0D1014"));
        root.setFitsSystemWindows(true);

        // 顶部状态栏
        headerBar = new LinearLayout(this);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        headerBar.setBackgroundColor(Color.parseColor("#181C22"));
        int pad12 = dp(12);
        int pad10 = dp(10);
        headerBar.setPadding(pad12, pad10, pad12, pad10);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        headerBar.addView(titleBox, titleLp);

        tvTitle = new TextView(this);
        tvTitle.setText("虚拟屏实时预览");
        tvTitle.setTextColor(Color.WHITE);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        titleBox.addView(tvTitle);

        tvMeta = new TextView(this);
        tvMeta.setText("连接虚拟屏中…");
        tvMeta.setTextColor(Color.parseColor("#9AA6B2"));
        tvMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        titleBox.addView(tvMeta);

        tvBadge = new TextView(this);
        tvBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvBadge.setTypeface(Typeface.DEFAULT_BOLD);
        tvBadge.setPadding(dp(8), dp(4), dp(8), dp(4));
        headerBar.addView(tvBadge);

        root.addView(headerBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 中央只读画面容器
        FrameLayout frameContainer = new FrameLayout(this);
        frameContainer.setBackgroundColor(Color.parseColor("#07090C"));
        LinearLayout.LayoutParams frameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(frameContainer, frameLp);

        ivFrame = new ImageView(this);
        ivFrame.setScaleType(ImageView.ScaleType.FIT_CENTER);
        frameContainer.addView(ivFrame, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tvEmpty = new TextView(this);
        tvEmpty.setText("正在连接后台虚拟屏画面…\n仅只读预览，不会抢占主屏焦点");
        tvEmpty.setTextColor(Color.parseColor("#9AA6B2"));
        tvEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tvEmpty.setGravity(Gravity.CENTER);
        tvEmpty.setPadding(dp(16), dp(16), dp(16), dp(16));
        FrameLayout.LayoutParams emptyLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        emptyLp.gravity = Gravity.CENTER;
        frameContainer.addView(tvEmpty, emptyLp);

        // 底部控制栏
        controlBar = new LinearLayout(this);
        controlBar.setOrientation(LinearLayout.HORIZONTAL);
        controlBar.setGravity(Gravity.CENTER_VERTICAL);
        controlBar.setBackgroundColor(Color.parseColor("#181C22"));
        controlBar.setPadding(pad10, dp(8), pad10, dp(8));

        btnPip = new Button(this);
        btnPip.setText("画中画");
        btnPip.setAllCaps(false);
        btnPip.setOnClickListener(v -> enterPipMode());
        LinearLayout.LayoutParams pipLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        controlBar.addView(btnPip, pipLp);

        btnTakeover = new Button(this);
        btnTakeover.setText("一键接管");
        btnTakeover.setAllCaps(false);
        btnTakeover.setOnClickListener(v -> onTakeoverClicked());
        LinearLayout.LayoutParams takeLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f);
        takeLp.leftMargin = dp(6);
        controlBar.addView(btnTakeover, takeLp);

        btnDestroy = new Button(this);
        btnDestroy.setText("销毁副屏");
        btnDestroy.setAllCaps(false);
        btnDestroy.setOnClickListener(v -> onDestroyClicked());
        LinearLayout.LayoutParams destroyLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        destroyLp.leftMargin = dp(6);
        controlBar.addView(btnDestroy, destroyLp);

        root.addView(controlBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        applyPipChrome(isInPictureInPictureMode());
    }

    private void applyPipChrome(boolean inPip) {
        int vis = inPip ? View.GONE : View.VISIBLE;
        if (headerBar != null) {
            headerBar.setVisibility(vis);
        }
        if (controlBar != null) {
            controlBar.setVisibility(vis);
        }
        if (tvEmpty != null) {
            tvEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, inPip ? 10f : 13f);
        }
    }

    private void resolveTargetDisplay(Intent intent) {
        int requested = intent != null ? intent.getIntExtra(EXTRA_DISPLAY_ID, 0) : 0;
        JSONObject meta = VscreenManager.meta(getApplicationContext());
        if (meta != null) {
            if (requested <= 0) {
                requested = meta.optInt("display_id", 0);
            }
            metaWidth = meta.optInt("width", 0);
            metaHeight = meta.optInt("height", 0);
        }
        displayId = requested;
        if (tvTitle != null) {
            tvTitle.setText(displayId > 0
                    ? ("虚拟屏实时预览 · display " + displayId)
                    : "虚拟屏实时预览");
        }
    }

    private void updateSafetyUi() {
        boolean killActive = SafetyPolicy.isKillSwitchActive();
        if (tvBadge != null) {
            if (killActive) {
                tvBadge.setText("AI 已急停");
                tvBadge.setTextColor(Color.parseColor("#FF6B6B"));
            } else {
                tvBadge.setText("AI 运行中");
                tvBadge.setTextColor(Color.parseColor("#5CD685"));
            }
        }
        if (btnTakeover != null) {
            btnTakeover.setText(killActive ? "恢复 AI" : "一键接管");
        }
    }

    private void enterPipMode() {
        if (Build.VERSION.SDK_INT < 26
                || !getPackageManager().hasSystemFeature(
                        PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            Toast.makeText(this, "当前系统不支持画中画模式", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            PictureInPictureParams params = new PictureInPictureParams.Builder()
                    .setAspectRatio(computeSafeAspectRatio())
                    .build();
            enterPictureInPictureMode(params);
        } catch (Throwable t) {
            Toast.makeText(this, "进入画中画失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private Rational computeSafeAspectRatio() {
        int w = lastFrameWidth > 0 ? lastFrameWidth : metaWidth;
        int h = lastFrameHeight > 0 ? lastFrameHeight : metaHeight;
        if (w <= 0 || h <= 0) {
            return new Rational(9, 16);
        }
        float ratio = (float) w / (float) h;
        // Android 要求 PiP 宽高比严格位于 [1/2.39, 2.39] 内，超界会抛 IllegalArgumentException。
        if (ratio < 0.45f) {
            return new Rational(45, 100);
        }
        if (ratio > 2.30f) {
            return new Rational(230, 100);
        }
        return new Rational(w, h);
    }

    private void onTakeoverClicked() {
        boolean killActive = SafetyPolicy.isKillSwitchActive();
        if (!killActive) {
            SafetyPolicy.setKillSwitchActive(true);
            SafetyPolicy.revokeControlLease("user_takeover");
            HttpBridgeService.refreshNotification(this);
            updateSafetyUi();
            Toast.makeText(this, "已一键接管：AI 写入已急停、租约已吊销", Toast.LENGTH_SHORT).show();
        } else {
            SafetyPolicy.setKillSwitchActive(false);
            HttpBridgeService.refreshNotification(this);
            updateSafetyUi();
            Toast.makeText(this, "已恢复 AI 控制", Toast.LENGTH_SHORT).show();
        }
    }

    private void onDestroyClicked() {
        btnDestroy.setEnabled(false);
        tvMeta.setText("正在销毁虚拟屏…");
        final Context app = getApplicationContext();
        new Thread(() -> {
            JSONObject outcome = null;
            try {
                outcome = VscreenManager.destroy(app);
            } catch (Throwable ignored) {
            }
            final boolean destroyed = outcome != null && outcome.optBoolean("destroyed", false);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                Toast.makeText(this,
                        destroyed ? "虚拟屏已销毁" : "已发送销毁请求",
                        Toast.LENGTH_SHORT).show();
                finish();
            });
        }, "droidhand-preview-destroy").start();
    }

    private void startPolling() {
        if (polling) {
            return;
        }
        polling = true;
        final Context app = getApplicationContext();
        Thread worker = new Thread(() -> runPollLoop(app), "droidhand-vscreen-preview");
        worker.setDaemon(true);
        pollThread = worker;
        worker.start();
    }

    private void stopPolling() {
        polling = false;
        Thread worker = pollThread;
        pollThread = null;
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void runPollLoop(Context app) {
        long lastSeq = 0L;
        while (polling && !Thread.currentThread().isInterrupted()) {
            int targetDisplay = displayId;
            if (targetDisplay <= 0) {
                JSONObject meta = VscreenManager.meta(app);
                if (meta != null) {
                    targetDisplay = meta.optInt("display_id", 0);
                    metaWidth = meta.optInt("width", 0);
                    metaHeight = meta.optInt("height", 0);
                    displayId = targetDisplay;
                }
            }
            if (targetDisplay <= 0) {
                postStatus("未检测到活跃虚拟屏", "当前没有运行中的虚拟屏", true);
                sleepQuietly(OFFLINE_POLL_INTERVAL_MS);
                continue;
            }

            String path = "/snapshot?format=jpg&quality=55&max=640"
                    + (lastSeq > 0L ? "&since_seq=" + lastSeq : "");
            VscreenManager.CoreResponse resp = VscreenManager.request(
                    app, targetDisplay, "GET", path, null, 2500);
            if (!polling) {
                break;
            }

            if (resp == null) {
                lastSeq = 0L;
                postStatus("虚拟屏核心离线", "虚拟屏已停止或无法连接", false);
                sleepQuietly(OFFLINE_POLL_INTERVAL_MS);
                continue;
            }

            if (resp.code == 304) {
                long seq = parseLong(resp.header("x-frame-seq"), lastSeq);
                if (seq > 0L) {
                    lastSeq = seq;
                }
                final long fSeq = lastSeq;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    updateSafetyUi();
                    if (fSeq > 0L) {
                        tvMeta.setText("帧 " + fSeq + " · 画面静止 · 只读预览");
                    }
                });
                sleepQuietly(IDLE_POLL_INTERVAL_MS);
                continue;
            }

            if (resp.code == 404) {
                lastSeq = 0L;
                displayId = 0;
                postStatus("虚拟屏已关闭", "该虚拟屏已销毁", true);
                sleepQuietly(OFFLINE_POLL_INTERVAL_MS);
                continue;
            }

            if (resp.code == 200
                    && resp.contentType.startsWith("image/")
                    && resp.body.length > 0) {
                Bitmap decoded = null;
                try {
                    decoded = BitmapFactory.decodeByteArray(resp.body, 0, resp.body.length);
                } catch (Throwable ignored) {
                }
                if (decoded != null) {
                    long seq = parseLong(resp.header("x-frame-seq"), lastSeq + 1L);
                    lastSeq = seq;
                    int sw = (int) parseLong(resp.header("x-droidhand-screen-width"), metaWidth);
                    int sh = (int) parseLong(resp.header("x-droidhand-screen-height"), metaHeight);
                    lastFrameWidth = decoded.getWidth();
                    lastFrameHeight = decoded.getHeight();
                    final Bitmap frame = decoded;
                    final int finalDisplay = targetDisplay;
                    final long finalSeq = seq;
                    final int finalSw = sw;
                    final int finalSh = sh;
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) {
                            frame.recycle();
                            return;
                        }
                        Bitmap prev = currentBitmap;
                        currentBitmap = frame;
                        ivFrame.setImageBitmap(frame);
                        tvEmpty.setVisibility(View.GONE);
                        if (prev != null && prev != frame && !prev.isRecycled()) {
                            prev.recycle();
                        }
                        tvTitle.setText("虚拟屏实时预览 · display " + finalDisplay);
                        String dimText = (finalSw > 0 && finalSh > 0)
                                ? (" · " + finalSw + "×" + finalSh)
                                : "";
                        tvMeta.setText("帧 " + finalSeq + dimText + " · 只读预览");
                        updateSafetyUi();
                    });
                }
                sleepQuietly(POLL_INTERVAL_MS);
                continue;
            }

            postStatus("等待虚拟屏渲染首帧…", "虚拟屏已启动，等待首帧渲染…", false);
            sleepQuietly(500L);
        }
    }

    private void postStatus(final String metaText, final String emptyText, final boolean clearImage) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            updateSafetyUi();
            if (tvMeta != null && metaText != null) {
                tvMeta.setText(metaText);
            }
            if (clearImage) {
                if (ivFrame != null) {
                    ivFrame.setImageDrawable(null);
                }
                if (currentBitmap != null && !currentBitmap.isRecycled()) {
                    currentBitmap.recycle();
                }
                currentBitmap = null;
            }
            if (tvEmpty != null && (clearImage || currentBitmap == null)) {
                tvEmpty.setText(emptyText);
                tvEmpty.setVisibility(View.VISIBLE);
            }
        });
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
