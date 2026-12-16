package cn.grandtheory.moss.notifications;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.IOException;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 前台常驻服务：维持认证 SSE 长连接，把完成通知发到系统通知栏并 ACK。 */
public final class NotificationRelayService extends Service {

    private static final int ONGOING_NOTIFICATION_ID = 9301;
    private static final int EVENT_NOTIFICATION_ID = 9302;
    private static final long PERMISSION_CHECK_MS = 30000L;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Random random = new Random();
    private NotificationStorage storage;
    private volatile SseStreamClient currentClient;
    private Thread worker;
    private ExecutorService ackExecutor;
    private ScheduledExecutorService monitor;

    @Override
    public void onCreate() {
        super.onCreate();
        storage = new NotificationStorage(this);
        ackExecutor = Executors.newSingleThreadExecutor();
        NotificationTargets.createChannels(this);
        startForegroundCompat(ongoingNotification());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running.compareAndSet(false, true)) {
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    streamLoop();
                }
            }, "moss-notification-relay");
            worker.start();
            monitor = Executors.newSingleThreadScheduledExecutor();
            monitor.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    checkPermissionPeriodically();
                }
            }, PERMISSION_CHECK_MS, PERMISSION_CHECK_MS, TimeUnit.MILLISECONDS);
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running.set(false);
        synchronized (this) {
            SseStreamClient client = currentClient;
            if (client != null) {
                client.close();
            }
        }
        if (worker != null) {
            worker.interrupt();
        }
        if (monitor != null) {
            monitor.shutdownNow();
        }
        if (ackExecutor != null) {
            ackExecutor.shutdownNow();
        }
        stopForegroundCompat();
        super.onDestroy();
    }

    private void streamLoop() {
        long backoff = 1000L;
        while (running.get()) {
            final String token = storage.getDeviceToken();
            if (token == null) {
                stopSelf();
                return;
            }
            if (!NotificationTargets.notificationsEnabled(this)) {
                reportDisabledAsync(token);
                stopSelf();
                return;
            }
            final long[] delay = {backoff};
            SseStreamClient client = new SseStreamClient();
            synchronized (this) {
                if (!running.get()) {
                    return;
                }
                currentClient = client;
            }
            try {
                int result = client.connect(this, token, new SseStreamClient.Listener() {
                    @Override
                    public void onConnected() {
                        delay[0] = 1000L;
                    }

                    @Override
                    public void onNotification(SseStreamClient.NotificationPayload payload) {
                        handleNotification(token, payload);
                    }
                });
                if (result == SseStreamClient.UNAUTHORIZED) {
                    storage.clearCredentials();
                    stopSelf();
                    return;
                }
                if (result == SseStreamClient.DISABLED) {
                    reportDisabledAsync(token);
                    stopSelf();
                    return;
                }
            } catch (IOException | RuntimeException failure) {
                if (!running.get()) {
                    return;
                }
            } finally {
                synchronized (this) {
                    if (currentClient == client) {
                        currentClient = null;
                    }
                }
            }
            if (!running.get()) {
                return;
            }
            backoff = Math.min(30000L, Math.max(1000L, delay[0] * 2L));
            try {
                Thread.sleep(delay[0] + random.nextInt(500));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void handleNotification(final String token,
                                    SseStreamClient.NotificationPayload payload) {
        if (!NotificationTargets.notificationsEnabled(this)) {
            reportDisabledAsync(token);
            stopSelf();
            return;
        }
        boolean fresh = storage.markSeen(payload.eventId);
        if (fresh) {
            showCompletionNotification(payload);
        }
        scheduleAck(token, payload.eventId);
    }

    private void showCompletionNotification(SseStreamClient.NotificationPayload payload) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        Notification.Builder builder = builder(this, NotificationTargets.CHANNEL_EVENTS);
        builder.setSmallIcon(NotificationTargets.smallIcon(this))
                .setContentTitle(payload.title)
                .setContentText(payload.body)
                .setStyle(new Notification.BigTextStyle().bigText(payload.body))
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_STATUS)
                .setPriority(Notification.PRIORITY_HIGH)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setContentIntent(NotificationTargets.openPendingIntent(
                        this, payload.sessionId, payload.eventId));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setDefaults(Notification.DEFAULT_ALL);
        }
        manager.notify(payload.eventId, EVENT_NOTIFICATION_ID, builder.build());
    }

    private Notification ongoingNotification() {
        Notification.Builder builder =
                builder(this, NotificationTargets.CHANNEL_BACKGROUND);
        builder.setSmallIcon(NotificationTargets.smallIcon(this))
                .setContentTitle("Moss 后台通知运行中")
                .setContentText("主会话或项目会话完成后会提醒你。")
                .setOngoing(true)
                .setAutoCancel(false)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(NotificationTargets.openPendingIntent(
                        this, null, "ongoing"));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setSilent(true);
        }
        return builder.build();
    }

    @SuppressWarnings("deprecation")
    private static Notification.Builder builder(Context context, String channelId) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return new Notification.Builder(context, channelId);
        }
        return new Notification.Builder(context);
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ONGOING_NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(ONGOING_NOTIFICATION_ID, notification);
        }
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    private void scheduleAck(final String token, final String eventId) {
        ackExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationApiClient.postAck(
                            getApplicationContext(), token, eventId);
                } catch (Exception ignored) {
                    // ACK 失败时事件保持未确认，重连后服务端会重发，本地已见集合去重。
                }
            }
        });
    }

    private void reportDisabledAsync(final String token) {
        Thread reporter = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationApiClient.postStatus(
                            getApplicationContext(), token, false);
                } catch (Exception ignored) {
                    // 网络不可达时由下次状态同步兜底。
                }
            }
        }, "moss-notification-status");
        reporter.start();
    }

    private void checkPermissionPeriodically() {
        if (!running.get()) {
            return;
        }
        if (!NotificationTargets.notificationsEnabled(this)) {
            final String token = storage.getDeviceToken();
            if (token != null) {
                reportDisabledAsync(token);
            }
            stopSelf();
        }
    }
}
