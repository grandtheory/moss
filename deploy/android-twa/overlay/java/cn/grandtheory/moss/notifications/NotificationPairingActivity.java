package cn.grandtheory.moss.notifications;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;

import java.io.IOException;

/** 处理 mossnotify://notifications/...：权限请求、配对、打开系统设置、恢复服务。 */
public final class NotificationPairingActivity extends Activity {

    private static final int REQUEST_NOTIFICATIONS = 7101;

    private NotificationStorage storage;
    private boolean awaitingSettings;
    private boolean pausedForSettings;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        storage = new NotificationStorage(this);
        Uri data = getIntent() == null ? null : getIntent().getData();
        if (data == null) {
            finish();
            return;
        }
        String path = data.getPath() == null ? "" : data.getPath();
        if ("/pair".equals(path)) {
            handlePair(data.getQueryParameter("code"));
        } else if ("/permission".equals(path)) {
            handlePermissionEntry();
        } else if ("/settings".equals(path)) {
            openSystemSettings();
        } else if ("/resume".equals(path)) {
            handleResume();
        } else {
            finish();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (awaitingSettings && pausedForSettings) {
            awaitingSettings = false;
            pausedForSettings = false;
            if (NotificationTargets.hasRuntimePermission(this)) {
                handlePermissionGranted();
            } else {
                handlePermissionDenied();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (awaitingSettings) {
            pausedForSettings = true;
        }
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_NOTIFICATIONS) {
            return;
        }
        boolean granted = grantResults.length > 0
                && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        if (granted) {
            handlePermissionGranted();
        } else {
            handlePermissionDenied();
        }
    }

    private void handlePair(String code) {
        if (code == null || code.isEmpty()) {
            finish();
            return;
        }
        storage.savePendingCode(code);
        if (!NotificationTargets.hasRuntimePermission(this)) {
            requestPermission();
        } else {
            attemptPair(code);
        }
    }

    private void handlePermissionEntry() {
        if (!NotificationTargets.hasRuntimePermission(this)) {
            requestPermission();
        } else {
            handlePermissionGranted();
        }
    }

    private void requestPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        } else {
            handlePermissionGranted();
        }
    }

    private void handlePermissionGranted() {
        String pending = storage.getPendingCode();
        if (pending != null && !pending.isEmpty()) {
            attemptPair(pending);
            return;
        }
        if (storage.hasCredentials()) {
            startRelayService();
        }
        finish();
    }

    private void handlePermissionDenied() {
        String pending = storage.getPendingCode();
        if (pending != null && !pending.isEmpty()) {
            denyInBackground(pending);
            return;
        }
        if (storage.hasCredentials()) {
            final String token = storage.getDeviceToken();
            if (token != null) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            NotificationApiClient.postStatus(
                                    getApplicationContext(), token, false);
                        } catch (Exception ignored) {
                            // 状态上报失败不阻塞界面返回。
                        }
                    }
                }).start();
            }
            stopService(new Intent(this, NotificationRelayService.class));
        }
        finish();
    }

    private void denyInBackground(final String code) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationApiClient.pairDenied(
                            getApplicationContext(), code, "permission-denied");
                } catch (Exception ignored) {
                    // 配对码可能已过期；Web 轮询会显示超时。
                } finally {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            finish();
                        }
                    });
                }
            }
        }, "moss-notification-pair-denied").start();
    }

    private void attemptPair(final String code) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    NotificationApiClient.PairResult result =
                            NotificationApiClient.pair(
                                    getApplicationContext(), code, deviceName());
                    if (storage.saveCredentials(result.deviceId, result.deviceToken)) {
                        storage.clearPendingCode();
                        startRelayService();
                    }
                } catch (NotificationApiClient.ApiException failure) {
                    if (failure.status == 404 || failure.status == 409
                            || failure.status == 410) {
                        storage.clearPendingCode();
                    }
                } catch (IOException ignored) {
                    // 网络失败保留待重试配对码；Web 轮询超时后用户可重试。
                } finally {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            finish();
                        }
                    });
                }
            }
        }, "moss-notification-pair").start();
    }

    private void openSystemSettings() {
        Intent intent;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        } else {
            intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
        }
        try {
            awaitingSettings = true;
            startActivity(intent);
        } catch (ActivityNotFoundException failure) {
            awaitingSettings = false;
            finish();
        }
    }

    private void handleResume() {
        if (storage.hasCredentials()) {
            if (NotificationTargets.notificationsEnabled(this)) {
                startRelayService();
            } else {
                final String token = storage.getDeviceToken();
                if (token != null) {
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                NotificationApiClient.postStatus(
                                        getApplicationContext(), token, false);
                            } catch (Exception ignored) {
                                // 状态上报失败时下次同步重试。
                            }
                        }
                    }).start();
                }
            }
        }
        finish();
    }

    private void startRelayService() {
        try {
            Intent service = new Intent(this, NotificationRelayService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(service);
            } else {
                startService(service);
            }
        } catch (RuntimeException ignored) {
            // Android 12+ 后台限制可能拒绝启动；回到前台时由 Application 重试。
        }
    }

    private String deviceName() {
        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String name = (manufacturer + " " + model).trim();
        if (name.isEmpty()) {
            return "Android 手机";
        }
        return name;
    }
}
