package com.local.droidhand;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Locale;

/** 极简原生主界面：服务开关、状态、Token、一键自测。 */
public class MainActivity extends Activity {

    public static final String PREFS = "droidhand_prefs";
    public static final String KEY_PORT = "port";
    public static final String KEY_TOKEN = "token";
    public static final String KEY_SERVER_ON = "server_on";
    public static final int DEFAULT_PORT = 18765;

    private static final int REQUEST_NOTIFICATIONS = 1001;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextView tvA11yStatus;
    private TextView tvServerStatus;
    private TextView tvServerError;
    private TextView tvEndpoint;
    private TextView tvToken;
    private TextView tvOutput;
    private TextView tvVscreenStatus;
    private TextView tvVscreenDetail;
    private TextView tvKillSwitchStatus;
    private TextView tvImeStatus;
    private TextView tvNotifStatus;
    private Button btnVscreenDestroy;
    private Button btnToggleKillSwitch;
    private Button btnToggleToken;
    private Switch swServer;
    private boolean updatingSwitch;
    private boolean tokenVisible;
    private volatile boolean vscreenRefreshing;
    private long lastVscreenPoll;

    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        BridgeToken.get(prefs);
        if (!prefs.contains(KEY_PORT)) {
            prefs.edit().putInt(KEY_PORT, DEFAULT_PORT).apply();
        }
        if (!prefs.contains(KEY_SERVER_ON)) {
            // 这个 App 的核心就是本地桥：首次启动默认开启，用户可随时用开关停止。
            prefs.edit().putBoolean(KEY_SERVER_ON, true).apply();
        }

        tvA11yStatus = findViewById(R.id.tv_a11y_status);
        tvServerStatus = findViewById(R.id.tv_server_status);
        tvServerError = findViewById(R.id.tv_server_error);
        tvEndpoint = findViewById(R.id.tv_endpoint);
        tvToken = findViewById(R.id.tv_token);
        tvOutput = findViewById(R.id.tv_output);
        tvVscreenStatus = findViewById(R.id.tv_vscreen_status);
        tvVscreenDetail = findViewById(R.id.tv_vscreen_detail);
        tvKillSwitchStatus = findViewById(R.id.tv_kill_switch_status);
        tvImeStatus = findViewById(R.id.tv_ime_status);
        tvNotifStatus = findViewById(R.id.tv_notif_status);
        btnVscreenDestroy = findViewById(R.id.btn_vscreen_destroy);
        btnToggleKillSwitch = findViewById(R.id.btn_toggle_kill_switch);
        btnToggleToken = findViewById(R.id.btn_toggle_token);
        swServer = findViewById(R.id.sw_server);

        Button btnOpenA11y = findViewById(R.id.btn_open_a11y);
        Button btnSelfTest = findViewById(R.id.btn_selftest);
        Button btnCopyToken = findViewById(R.id.btn_copy_token);
        Button btnResetToken = findViewById(R.id.btn_reset_token);
        Button btnOpenIme = findViewById(R.id.btn_open_ime);
        Button btnOpenNotifListener = findViewById(R.id.btn_open_notif_listener);

        btnOpenA11y.setOnClickListener(v -> openAccessibilitySettings());
        btnSelfTest.setOnClickListener(v -> runSelfTest());
        btnToggleToken.setOnClickListener(v -> toggleTokenVisibility());
        btnCopyToken.setOnClickListener(v -> copyToken());
        btnResetToken.setOnClickListener(v -> resetToken());
        btnVscreenDestroy.setOnClickListener(v -> destroyVscreen());
        btnToggleKillSwitch.setOnClickListener(v -> toggleKillSwitch());
        btnOpenIme.setOnClickListener(v -> openImeSettings());
        btnOpenNotifListener.setOnClickListener(v -> openNotificationListenerSettings());

        swServer.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (updatingSwitch) {
                return;
            }
            if (isChecked) {
                startBridge(false);
            } else {
                stopBridge();
            }
        });

        requestNotificationPermission();

        if (prefs.getBoolean(KEY_SERVER_ON, false)) {
            startBridge(false);
        }
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacksAndMessages(null);
        handler.post(statusTick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 1000);
        }
    };

    private void refreshStatus() {
        boolean connected = DroidAccessibilityService.isConnected();
        boolean enabled = connected || accessibilityEnabledInSettings();
        if (connected) {
            setStatus(tvA11yStatus, "已连接", R.color.ok);
        } else if (enabled) {
            setStatus(tvA11yStatus, "已开启 · 未连接", R.color.warn);
        } else {
            setStatus(tvA11yStatus, "未开启", R.color.bad);
        }

        int port = HttpBridgeService.getPort();
        String bridgeErr = HttpBridgeService.getLastError();
        if (HttpBridgeService.isRunning()) {
            setStatus(tvServerStatus, "运行中 · " + port, R.color.ok);
            tvServerError.setVisibility(View.GONE);
        } else if (!bridgeErr.isEmpty()) {
            setStatus(tvServerStatus, "启动失败", R.color.bad);
            String errText = "错误：" + bridgeErr;
            if (!errText.equals(tvServerError.getText().toString())) {
                tvServerError.setText(errText);
            }
            tvServerError.setVisibility(View.VISIBLE);
        } else {
            setStatus(tvServerStatus, "已停止", R.color.muted);
            tvServerError.setVisibility(View.GONE);
        }

        int displayPort = port > 0 ? port : prefs.getInt(KEY_PORT, DEFAULT_PORT);
        String endpointText = "http://127.0.0.1:" + displayPort + "/";
        if (!endpointText.equals(tvEndpoint.getText().toString())) {
            tvEndpoint.setText(endpointText);
        }

        renderToken();

        boolean serverOn = HttpBridgeService.isRunning();
        if (swServer.isChecked() != serverOn) {
            updatingSwitch = true;
            swServer.setChecked(serverOn);
            updatingSwitch = false;
        }
        refreshSafetyAndExtensions();
        refreshVscreenStatus();
    }

    private void refreshSafetyAndExtensions() {
        boolean killActive = SafetyPolicy.isKillSwitchActive();
        if (killActive) {
            setStatus(tvKillSwitchStatus, "已急停 · 写入熔断", R.color.bad);
            if (!"恢复 AI".equals(btnToggleKillSwitch.getText().toString())) {
                btnToggleKillSwitch.setText("恢复 AI");
            }
        } else {
            setStatus(tvKillSwitchStatus, "正常放行", R.color.ok);
            if (!"急停 AI".equals(btnToggleKillSwitch.getText().toString())) {
                btnToggleKillSwitch.setText("急停 AI");
            }
        }

        boolean imeSelected = DroidHandImeService.isSelectedAsDefault(this);
        boolean imeEnabled = imeSelected || DroidHandImeService.isEnabledInSettings(this);
        if (imeSelected) {
            setStatus(tvImeStatus, "当前默认", R.color.ok);
        } else if (imeEnabled) {
            setStatus(tvImeStatus, "已启用 · 待命", R.color.ok);
        } else {
            setStatus(tvImeStatus, "未启用", R.color.muted);
        }

        boolean notifConnected = DroidNotificationListener.isConnected();
        boolean notifEnabled = notifConnected
                || DroidNotificationListener.isEnabledInSettings(this);
        if (notifConnected) {
            setStatus(tvNotifStatus, "已连接", R.color.ok);
        } else if (notifEnabled) {
            setStatus(tvNotifStatus, "已授权 · 未连接", R.color.warn);
        } else {
            setStatus(tvNotifStatus, "未开启", R.color.muted);
        }
    }

    private void toggleKillSwitch() {
        boolean nowActive = SafetyPolicy.toggleKillSwitch();
        HttpBridgeService.refreshNotification(this);
        refreshSafetyAndExtensions();
        Toast.makeText(this,
                nowActive ? "已触发急停：所有 AI 写入已熔断" : "已恢复 AI 控制",
                Toast.LENGTH_SHORT).show();
    }

    private void openImeSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
            Toast.makeText(this, "请在列表中启用 DroidHand 隐形输入法", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Throwable ignored) {
            }
        }
    }

    private void openNotificationListenerSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            Toast.makeText(this, "请在列表中授权 DroidHand 通知监听", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Throwable ignored) {
            }
        }
    }

    private void renderToken() {
        String token = BridgeToken.get(prefs);
        String displayed = tokenVisible ? token : maskToken(token);
        if (!displayed.equals(tvToken.getText().toString())) {
            tvToken.setText(displayed);
        }
        tvToken.setTextIsSelectable(tokenVisible);
        String toggleLabel = tokenVisible ? "隐藏" : "显示";
        if (!toggleLabel.equals(btnToggleToken.getText().toString())) {
            btnToggleToken.setText(toggleLabel);
        }
    }

    static String maskToken(String token) {
        if (token == null || token.isEmpty()) {
            return "—";
        }
        if (token.length() <= 8) {
            return "••••••••";
        }
        return token.substring(0, 4) + "••••" + token.substring(token.length() - 4);
    }

    private void toggleTokenVisibility() {
        tokenVisible = !tokenVisible;
        renderToken();
    }

    // ------------------------------------------------------------------
    // 虚拟屏状态（异步查询核心，主线程只更新界面）
    // ------------------------------------------------------------------

    private void refreshVscreenStatus() {
        long now = SystemClock.elapsedRealtime();
        if (vscreenRefreshing || now - lastVscreenPoll < 2000L) {
            return;
        }
        lastVscreenPoll = now;
        vscreenRefreshing = true;
        final Context app = getApplicationContext();
        new Thread(() -> {
            JSONObject status = null;
            try {
                status = VscreenManager.status(app, 0);
            } catch (Throwable ignored) {
            }
            final JSONObject result = status;
            runOnUiThread(() -> {
                vscreenRefreshing = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                applyVscreenStatus(result);
            });
        }, "droidhand-vscreen-poll").start();
    }

    private void applyVscreenStatus(JSONObject status) {
        if (status == null) {
            setStatus(tvVscreenStatus, "查询失败", R.color.warn);
            tvVscreenDetail.setText("无法读取虚拟屏状态");
            btnVscreenDestroy.setEnabled(false);
            return;
        }
        boolean active = status.optBoolean("active", false);
        boolean registered = status.optBoolean("registered", false);
        if (active) {
            int displayId = status.optInt("display_id", 0);
            int width = status.optInt("width", 0);
            int height = status.optInt("height", 0);
            int density = status.optInt("density", 0);
            setStatus(tvVscreenStatus, "运行中 · display " + displayId, R.color.ok);
            StringBuilder detail = new StringBuilder();
            JSONObject core = status.optJSONObject("core");
            if (core != null && core.has("interactive")
                    && (!core.optBoolean("interactive")
                    || "off".equals(core.optString("display_state")))) {
                detail.append("副屏熄屏/休眠 · ");
            }
            detail.append(width).append('×').append(height).append(" @").append(density);
            String pkg = status.optString("package", "");
            if (!pkg.isEmpty()) {
                detail.append(" · ").append(pkg);
            }
            long frameSeq = status.optLong("frame_seq", -1);
            if (frameSeq >= 0) {
                detail.append(" · 帧 ").append(frameSeq);
            }
            long idleRemaining = core == null ? -1
                    : core.optLong("idle_remaining_s", -1);
            if (idleRemaining >= 0) {
                detail.append(" · 闲置剩 ").append(idleRemaining).append("s");
            }
            tvVscreenDetail.setText(detail.toString());
            btnVscreenDestroy.setEnabled(true);
        } else if (registered) {
            setStatus(tvVscreenStatus, "核心离线", R.color.warn);
            tvVscreenDetail.setText(
                    "注册残留；点“销毁虚拟屏”清除，或运行 ./droidhand.py vscreen create 重建");
            btnVscreenDestroy.setEnabled(true);
        } else {
            setStatus(tvVscreenStatus, "未启动", R.color.muted);
            tvVscreenDetail.setText(
                    "在终端运行 ./droidhand.py vscreen create；副屏不会抢占主屏");
            btnVscreenDestroy.setEnabled(false);
        }
    }

    private void destroyVscreen() {
        btnVscreenDestroy.setEnabled(false);
        setStatus(tvVscreenStatus, "销毁中…", R.color.warn);
        final Context app = getApplicationContext();
        new Thread(() -> {
            JSONObject result;
            try {
                result = VscreenManager.destroy(app);
            } catch (Throwable t) {
                result = new JSONObject();
            }
            final JSONObject outcome = result;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                boolean destroyed = outcome.optBoolean("destroyed", false);
                String message;
                if (destroyed) {
                    message = "虚拟屏已销毁";
                } else if (outcome.optBoolean("kept_registered")) {
                    message = "核心可能仍存活，注册已保留；请用 CLI 清理";
                } else {
                    message = "已清除注册（核心未响应）";
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                lastVscreenPoll = 0;
                refreshVscreenStatus();
            });
        }, "droidhand-vscreen-destroy").start();
    }

    private void setStatus(TextView view, String text, int colorRes) {
        if (!text.equals(view.getText().toString())) {
            view.setText(text);
        }
        view.setTextColor(getColor(colorRes));
    }

    private boolean accessibilityEnabledInSettings() {
        try {
            String value = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (value == null || value.isEmpty()) {
                return false;
            }
            ComponentName component = new ComponentName(this, DroidAccessibilityService.class);
            String list = value.toLowerCase(Locale.ROOT);
            String full = component.flattenToString().toLowerCase(Locale.ROOT);
            String shortName = component.flattenToShortString().toLowerCase(Locale.ROOT);
            return list.contains(full) || list.contains(shortName);
        } catch (Throwable t) {
            return false;
        }
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            Toast.makeText(this, "请在列表中找到 DroidHand 设备控制并开启", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Throwable ignored) {
            }
        }
    }

    private void startBridge(boolean reloadToken) {
        try {
            Intent intent = new Intent(this, HttpBridgeService.class);
            if (reloadToken) {
                intent.setAction(HttpBridgeService.ACTION_RELOAD_TOKEN);
            }
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
            prefs.edit().putBoolean(KEY_SERVER_ON, true).apply();
            handler.postDelayed(this::refreshStatus, 400);
        } catch (Throwable t) {
            Toast.makeText(this, "启动失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
            updatingSwitch = true;
            swServer.setChecked(false);
            updatingSwitch = false;
        }
    }

    private void stopBridge() {
        try {
            stopService(new Intent(this, HttpBridgeService.class));
        } catch (Throwable ignored) {
        }
        prefs.edit().putBoolean(KEY_SERVER_ON, false).apply();
        handler.postDelayed(this::refreshStatus, 300);
    }

    private void copyToken() {
        try {
            String token = BridgeToken.get(prefs);
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null) {
                ClipData clip = ClipData.newPlainText("DroidHand token", token);
                if (Build.VERSION.SDK_INT >= 33) {
                    PersistableBundle extras = new PersistableBundle();
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                    clip.getDescription().setExtras(extras);
                }
                clipboard.setPrimaryClip(clip);
                Toast.makeText(this, "Token 已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void resetToken() {
        try {
            BridgeToken.reset(prefs);
            renderToken();
            boolean bridgeActive = HttpBridgeService.isRunning()
                    || prefs.getBoolean(KEY_SERVER_ON, false);
            if (bridgeActive) {
                startBridge(true);
                Toast.makeText(this, "Token 已重置，本地桥已重载", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Token 已重置", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "重置失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        try {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},
                        REQUEST_NOTIFICATIONS);
            }
        } catch (Throwable ignored) {
        }
    }

    private void runSelfTest() {
        final DroidAccessibilityService service = DroidAccessibilityService.getInstance();
        if (service == null) {
            tvOutput.setText("无障碍服务未连接。\n请点“打开无障碍设置”，在列表中找到“DroidHand 设备控制”并开启。");
            openAccessibilitySettings();
            return;
        }
        tvOutput.setText("正在读屏…");
        new Thread(() -> {
            String output;
            try {
                long started = System.currentTimeMillis();
                JSONObject tree = service.dumpTree(200, 60);
                long elapsed = System.currentTimeMillis() - started;
                if (!tree.optBoolean("ok")) {
                    output = "读屏失败：" + tree.optString("error")
                            + "\n提示：" + tree.optString("hint");
                } else {
                    String text = tree.optString("text", "");
                    if (text.length() > 3000) {
                        text = text.substring(0, 3000) + "\n…（已截断）";
                    }
                    output = "读屏成功\n"
                            + "前台包名: " + tree.optString("package") + "\n"
                            + "窗口数量: " + tree.optInt("windowCount") + "\n"
                            + "节点数量: " + tree.optInt("count") + "\n"
                            + "耗时: " + elapsed + " ms\n\n"
                            + text;
                }
            } catch (Throwable t) {
                output = "读屏异常：" + t.getClass().getSimpleName() + " " + t.getMessage();
            }
            final String result = output;
            runOnUiThread(() -> tvOutput.setText(result));
        }, "droidhand-selftest").start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_NOTIFICATIONS) {
            refreshStatus();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            refreshStatus();
        }
    }
}
