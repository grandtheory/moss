package cn.grandtheory.moss.notifications;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

/** 通知渠道、图标、baseUrl 与点击目标；不依赖生成包的 R 类以兼容预发/生产包名。 */
public final class NotificationTargets {

    public static final String CHANNEL_EVENTS = "moss_events";
    public static final String CHANNEL_BACKGROUND = "moss_background";

    private NotificationTargets() {
    }

    public static String baseUrl(Context context) {
        int id = context.getResources().getIdentifier(
                "moss_notify_base_url", "string", context.getPackageName());
        if (id == 0) {
            return null;
        }
        String value = context.getString(id);
        if (value == null || !value.startsWith("https://")) {
            return null;
        }
        return value.endsWith("/") ? value : value + "/";
    }

    public static int smallIcon(Context context) {
        int id = context.getResources().getIdentifier(
                "ic_moss_notification", "drawable", context.getPackageName());
        return id != 0 ? id : android.R.drawable.stat_notify_chat;
    }

    public static String openUrl(Context context, String sessionId) {
        String base = baseUrl(context);
        if (base == null) {
            return null;
        }
        if (sessionId == null || sessionId.isEmpty()) {
            return base;
        }
        return base + "portal/open?session=" + Uri.encode(sessionId);
    }

    public static PendingIntent openPendingIntent(
            Context context, String sessionId, String requestKey) {
        String url = openUrl(context, sessionId);
        Intent intent;
        if (url != null) {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setPackage(context.getPackageName());
            if (intent.resolveActivity(context.getPackageManager()) == null) {
                intent = context.getPackageManager()
                        .getLaunchIntentForPackage(context.getPackageName());
            }
        } else {
            intent = context.getPackageManager()
                    .getLaunchIntentForPackage(context.getPackageName());
        }
        if (intent == null) {
            intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.setPackage(context.getPackageName());
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        int requestCode = requestKey == null ? 0 : requestKey.hashCode();
        return PendingIntent.getActivity(context, requestCode, intent, flags);
    }

    public static void createChannels(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel events = new NotificationChannel(
                CHANNEL_EVENTS, "会话完成", NotificationManager.IMPORTANCE_HIGH);
        events.enableVibration(true);
        events.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
        events.setShowBadge(true);
        manager.createNotificationChannel(events);

        NotificationChannel background = new NotificationChannel(
                CHANNEL_BACKGROUND, "后台通知", NotificationManager.IMPORTANCE_LOW);
        background.setSound(null, null);
        background.enableVibration(false);
        background.setShowBadge(false);
        background.setLockscreenVisibility(android.app.Notification.VISIBILITY_SECRET);
        manager.createNotificationChannel(background);
    }

    public static boolean hasRuntimePermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true;
        }
        return context.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean notificationsEnabled(Context context) {
        if (!hasRuntimePermission(context)) {
            return false;
        }
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        return manager != null && manager.areNotificationsEnabled();
    }
}
