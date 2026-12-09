package com.local.droidhand;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/** 前台服务：让本地 HTTP 桥在 App 退到后台后继续运行。 */
public class HttpBridgeService extends Service {

    private static final String TAG = "DroidHand";
    public static final String CHANNEL_ID = "droidhand_bridge";
    public static final int NOTIFICATION_ID = 18765;

    private static volatile boolean running = false;
    private static volatile int port = -1;
    private static volatile String lastError = "";

    private HttpServer server;

    public static boolean isRunning() {
        return running;
    }

    public static int getPort() {
        return port;
    }

    public static String getLastError() {
        return lastError;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        int preferredPort = prefs.getInt(MainActivity.KEY_PORT, MainActivity.DEFAULT_PORT);
        String token = BridgeToken.get(prefs);

        boolean needStart = server == null || !server.isRunning()
                || !token.equals(server.getToken());
        if (needStart) {
            if (server != null) {
                server.stop();
            }
            server = new HttpServer(this, token);
            boolean started = server.start(preferredPort);
            if (started) {
                port = server.getPort();
                lastError = "";
                running = true;
                Log.i(TAG, "http bridge started on 127.0.0.1:" + port);
            } else {
                port = -1;
                lastError = server.getLastError();
                running = false;
                Log.w(TAG, "http bridge failed: " + lastError);
            }
        }

        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable t) {
            lastError = "startForeground failed: " + t.getClass().getSimpleName();
            running = false;
            Log.w(TAG, "startForeground failed", t);
            stopSelf();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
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

    private Notification buildNotification() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String text;
        if (running) {
            text = "127.0.0.1:" + port + " · 点击打开 DroidHand";
        } else {
            text = "启动失败：" + lastError + " · 点击打开 DroidHand";
        }
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("DroidHand 本地桥")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pending)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }
}
