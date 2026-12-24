package cn.grandtheory.moss.notifications;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

/** 应用入口：创建通知渠道，并在任意 Activity 回到前台时确保通知服务运行。 */
public final class MossNotificationApplication extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationTargets.createChannels(this);
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
            }

            @Override
            public void onActivityResumed(Activity activity) {
                ensureRelayRunning();
            }

            @Override
            public void onActivityPaused(Activity activity) {
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
            }
        });
    }

    private void ensureRelayRunning() {
        final NotificationStorage storage = new NotificationStorage(this);
        if (!storage.hasCredentials()) {
            return;
        }
        if (!NotificationTargets.notificationsEnabled(this)) {
            final String token = storage.getDeviceToken();
            if (token != null) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            NotificationApiClient.postStatus(
                                    getApplicationContext(), token, false);
                        } catch (Exception ignored) {
                            // 网络不可达时由下次回到前台重试。
                        }
                    }
                }, "moss-notification-status").start();
            }
            return;
        }
        try {
            Intent service = new Intent(this, NotificationRelayService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(service);
            } else {
                startService(service);
            }
        } catch (RuntimeException ignored) {
            // 系统限制后台启动时跳过；用户回到 App 或前台服务页面可再次触发。
        }
    }
}
