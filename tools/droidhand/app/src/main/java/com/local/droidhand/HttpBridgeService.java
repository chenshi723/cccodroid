package com.local.droidhand;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONObject;

/** 前台服务：让本地 HTTP 桥在 App 退到后台后继续运行，并在通知栏提供「急停 AI / 恢复 AI」熔断开关。 */
public class HttpBridgeService extends Service {

    private static final String TAG = "DroidHand";
    public static final String CHANNEL_ID = "droidhand_bridge";
    public static final int NOTIFICATION_ID = 18765;

    public static final String ACTION_RELOAD_TOKEN = "com.local.droidhand.ACTION_RELOAD_TOKEN";
    public static final String ACTION_KILL_SWITCH = "com.local.droidhand.ACTION_KILL_SWITCH";
    public static final String EXTRA_KILL_ACTIVE = "active";
    public static final String ERROR_TYPE_FGS_RESTRICTED = "fgs_restricted";
    public static final String ERROR_TYPE_BIND_FAILED = "bind_failed";

    private static volatile boolean running = false;
    private static volatile int port = -1;
    private static volatile String lastError = "";
    private static volatile String lastErrorType = "";
    private static volatile HttpBridgeService instance;

    private HttpServer server;

    private final Runnable killSwitchListener = new Runnable() {
        @Override
        public void run() {
            refreshNotification(HttpBridgeService.this);
        }
    };

    public static boolean isRunning() {
        return running;
    }

    public static int getPort() {
        return port;
    }

    public static String getLastError() {
        return lastError;
    }

    public static String lastError() {
        return lastError;
    }

    public static String lastErrorType() {
        return lastErrorType;
    }

    public static void refreshNotification(Context context) {
        HttpBridgeService svc = instance;
        if (svc != null) {
            svc.updateNotification();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
        SafetyPolicy.setKillSwitchListener(killSwitchListener);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 必须在任何可能阻塞或失败前先进入前台状态，满足 Android 12+ FGS 时限，
        // 并在后台启动受限时立即识别并清理，避免触发 ForegroundServiceDidNotStartInTimeException。
        try {
            Notification initial = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, initial,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, initial);
            }
        } catch (Throwable t) {
            boolean fgsRestricted = (Build.VERSION.SDK_INT >= 31
                    && "ForegroundServiceStartNotAllowedException".equals(
                            t.getClass().getSimpleName()))
                    || (t instanceof IllegalStateException);
            lastError = "startForeground failed: " + t.getClass().getSimpleName();
            lastErrorType = fgsRestricted ? ERROR_TYPE_FGS_RESTRICTED : "start_failed";
            running = false;
            port = -1;
            Log.w(TAG, "startForeground failed (" + lastErrorType + ")", t);
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }

        if (intent != null && ACTION_KILL_SWITCH.equals(intent.getAction())) {
            if (intent.hasExtra(EXTRA_KILL_ACTIVE)) {
                SafetyPolicy.setKillSwitchActive(intent.getBooleanExtra(EXTRA_KILL_ACTIVE, true));
            } else {
                SafetyPolicy.toggleKillSwitch();
            }
        }

        SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        int preferredPort = prefs.getInt(MainActivity.KEY_PORT, MainActivity.DEFAULT_PORT);
        String token = BridgeToken.get(prefs);
        boolean forceReload = intent != null && ACTION_RELOAD_TOKEN.equals(intent.getAction());

        boolean needStart = forceReload || server == null || !server.isRunning()
                || !token.equals(server.getToken());
        if (needStart) {
            if (server != null) {
                server.stop();
                server = null;
            }
            server = new HttpServer(this, token);
            boolean started = server.start(preferredPort);
            if (started) {
                port = server.getPort();
                lastError = "";
                lastErrorType = "";
                running = true;
                Log.i(TAG, "http bridge started on 127.0.0.1:" + port);
                updateNotification();
            } else {
                port = -1;
                lastError = server.getLastError();
                lastErrorType = ERROR_TYPE_BIND_FAILED;
                running = false;
                server = null;
                Log.w(TAG, "http bridge failed (" + lastErrorType + "): " + lastError);
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } catch (Throwable ignored) {
                }
                stopSelfResult(startId);
                return START_NOT_STICKY;
            }
        } else {
            updateNotification();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        SafetyPolicy.setKillSwitchListener(null);
        if (instance == this) {
            instance = null;
        }
        if (server != null) {
            server.stop();
            server = null;
        }
        running = false;
        port = -1;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        try {
            NotificationManager manager =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager == null) {
                return;
            }
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "DroidHand 本地桥", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("本地 HTTP 服务的常驻通知");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        } catch (Throwable ignored) {
        }
    }

    private void updateNotification() {
        try {
            NotificationManager manager =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(NOTIFICATION_ID, buildNotification());
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        boolean killActive = SafetyPolicy.isKillSwitchActive();
        Intent killIntent = new Intent(this, HttpBridgeService.class);
        killIntent.setAction(ACTION_KILL_SWITCH);
        killIntent.putExtra(EXTRA_KILL_ACTIVE, !killActive);
        PendingIntent killPending = PendingIntent.getService(
                this, 1, killIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String actionLabel = killActive ? "恢复 AI" : "急停 AI";
        Notification.Action killAction = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_notification),
                actionLabel,
                killPending).build();

        String title = killActive ? "DroidHand 本地桥 · 已急停" : "DroidHand 本地桥";
        JSONObject vscreenMeta = VscreenManager.meta(this);
        int vscreenDisplayId = vscreenMeta != null ? vscreenMeta.optInt("display_id", 0) : 0;
        String text;
        if (killActive) {
            text = "AI 写入操作已熔断 · 点击「恢复 AI」解除";
        } else if (running && port > 0) {
            text = vscreenDisplayId > 0
                    ? ("127.0.0.1:" + port + " · 虚拟屏 display " + vscreenDisplayId + " 运行中")
                    : ("127.0.0.1:" + port + " · 点击打开 DroidHand");
        } else if (!lastError.isEmpty()) {
            text = "启动失败：" + lastError + " · 点击打开 DroidHand";
        } else {
            text = "正在启动本地桥… · 点击打开 DroidHand";
        }
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pending)
                .addAction(killAction)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE);
        if (vscreenDisplayId > 0) {
            Intent previewIntent = new Intent(this, VscreenPreviewActivity.class);
            previewIntent.putExtra(VscreenPreviewActivity.EXTRA_DISPLAY_ID, vscreenDisplayId);
            previewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent previewPending = PendingIntent.getActivity(
                    this, 2, previewIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Action previewAction = new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notification),
                    "预览副屏",
                    previewPending).build();
            builder.addAction(previewAction);
        }
        return builder.build();
    }
}
