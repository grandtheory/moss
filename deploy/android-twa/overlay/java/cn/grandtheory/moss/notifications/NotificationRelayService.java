package cn.grandtheory.moss.notifications;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.IOException;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 前台常驻服务：维持认证 SSE 长连接，把完成通知发到系统通知栏并 ACK。 */
public final class NotificationRelayService extends Service {

    private static final String TAG = "MossNotify";
    private static final int ONGOING_NOTIFICATION_ID = 9301;
    private static final int EVENT_NOTIFICATION_ID = 9302;
    private static final long PERMISSION_CHECK_MS = 30000L;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Random random = new Random();
    private final Object reconnectLock = new Object();
    private boolean reconnectRequested;
    private NotificationStorage storage;
    private volatile SseStreamClient currentClient;
    private Thread worker;
    private ExecutorService ackExecutor;
    private ScheduledExecutorService monitor;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    @Override
    public void onCreate() {
        super.onCreate();
        storage = new NotificationStorage(this);
        ackExecutor = Executors.newSingleThreadExecutor();
        NotificationTargets.createChannels(this);
        startForegroundCompat(ongoingNotification());
        acquireKeepAlive();
        registerNetworkCallback();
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
        synchronized (reconnectLock) {
            reconnectLock.notifyAll();
        }
        synchronized (this) {
            SseStreamClient client = currentClient;
            if (client != null) {
                client.close();
            }
        }
        unregisterNetworkCallback();
        releaseKeepAlive();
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
                Log.w(TAG, "relay stream ended: " + failure.getClass().getSimpleName());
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
            if (!waitBeforeReconnect(delay[0] + random.nextInt(500))) {
                return;
            }
        }
    }

    private boolean waitBeforeReconnect(long delayMs) {
        synchronized (reconnectLock) {
            long deadlineNanos = System.nanoTime() + Math.max(0L, delayMs) * 1_000_000L;
            while (!reconnectRequested && running.get()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long waitMs = Math.max(1L, remainingNanos / 1_000_000L);
                try {
                    reconnectLock.wait(waitMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            reconnectRequested = false;
            return running.get();
        }
    }

    private void requestReconnect() {
        SseStreamClient client;
        synchronized (this) {
            client = currentClient;
        }
        if (client != null) {
            client.close();
        }
        synchronized (reconnectLock) {
            reconnectRequested = true;
            reconnectLock.notifyAll();
        }
    }

    private void acquireKeepAlive() {
        try {
            PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (power != null) {
                wakeLock = power.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "moss:notifications-sse");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (RuntimeException failure) {
            Log.w(TAG, "wake lock unavailable: " + failure.getClass().getSimpleName());
        }
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wifi.createWifiLock(mode, "moss:notifications-sse");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (RuntimeException failure) {
            Log.w(TAG, "wifi lock unavailable: " + failure.getClass().getSimpleName());
        }
    }

    private void releaseKeepAlive() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {
                // 系统已释放时忽略。
            }
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            try {
                wifiLock.release();
            } catch (RuntimeException ignored) {
                // 系统已释放时忽略。
            }
        }
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        try {
            connectivityManager = (ConnectivityManager) getSystemService(
                    Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) {
                return;
            }
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    requestReconnect();
                }

                @Override
                public void onLost(Network network) {
                    requestReconnect();
                }
            };
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
        } catch (RuntimeException failure) {
            Log.w(TAG, "network callback unavailable: " + failure.getClass().getSimpleName());
        }
    }

    private void unregisterNetworkCallback() {
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {
                // 已注销时忽略。
            }
        }
        connectivityManager = null;
        networkCallback = null;
    }

    private void handleNotification(final String token,
                                    SseStreamClient.NotificationPayload payload) {
        if (!NotificationTargets.notificationsEnabled(this)) {
            reportDisabledAsync(token);
            stopSelf();
            return;
        }
        if (!storage.hasSeen(payload.eventId)) {
            showCompletionNotification(payload);
            storage.markSeen(payload.eventId);
        }
        scheduleAck(token, payload.eventId);
    }

    private void showCompletionNotification(SseStreamClient.NotificationPayload payload) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            throw new IllegalStateException("notification manager unavailable");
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
