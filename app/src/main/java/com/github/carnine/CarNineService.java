package com.github.carnine;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

/** 承载投屏的前台服务：熄屏/切后台也能继续推流。 */
public final class CarNineService extends Service {

    public static final String ACTION_START = "com.github.carnine.action.START";
    public static final String ACTION_STOP = "com.github.carnine.action.STOP";

    public static final String EXTRA_IP = "ip";
    public static final String EXTRA_FPS = "fps";

    private static final String CHANNEL_ID = "carnine";
    private static final int NOTIFICATION_ID = 7;

    private CarNineEngine engine;
    private final IBinder binder = new LocalBinder();

    public final class LocalBinder extends Binder {
        public CarNineService service() {
            return CarNineService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopEngine();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startInForeground();
        if (ACTION_START.equals(action) && intent != null) {
            String ip = intent.getStringExtra(EXTRA_IP);
            int fps = intent.getIntExtra(EXTRA_FPS, 20);
            startEngine(ip == null || ip.isEmpty() ? "192.168.1.1" : ip, fps);
        }
        return START_STICKY;
    }

    private void startInForeground() {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(R.string.notif_text))
                .setOngoing(true);
        Intent open = new Intent(this, MainActivity.class);
        builder.setContentIntent(PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    public void startEngine(String ip, int fps) {
        startInForeground();
        stopEngine();
        engine = new CarNineEngine(this, new CarNineEngine.Config(ip, fps));
        if (pendingListener != null) {
            engine.setListener(pendingListener);
        }
        engine.start();
    }

    /** 停止投屏并撤掉通知（服务仍处于绑定状态，可再次启动）。 */
    public void stopAll() {
        stopEngine();
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    public void stopEngine() {
        if (engine != null) {
            engine.stop();
            engine = null;
        }
    }

    public CarNineEngine engine() {
        return engine;
    }

    private CarNineEngine.Listener pendingListener;

    public void setEngineListener(CarNineEngine.Listener listener) {
        pendingListener = listener;
        if (engine != null) {
            engine.setListener(listener);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        stopEngine();
        super.onDestroy();
    }

    /** 运行时通知权限（Android 13+）。 */
    public static String[] notificationPermission() {
        return new String[]{Manifest.permission.POST_NOTIFICATIONS};
    }
}
