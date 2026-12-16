package cn.grandtheory.moss.notifications;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** 本地设备凭证、待重试配对码与已见事件集合；敏感值用 Android Keystore AES/GCM 加密。 */
public final class NotificationStorage {

    private static final String PREFS = "moss_notifications";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS = "moss_notify_key";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_TOKEN = "device_token_enc";
    private static final String KEY_PENDING_CODE = "pending_code_enc";
    private static final String KEY_SEEN = "seen_event_ids";
    private static final int GCM_IV_BYTES = 12;
    private static final int SEEN_LIMIT = 200;

    private final SharedPreferences preferences;

    public NotificationStorage(Context context) {
        this.preferences = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized boolean saveCredentials(String deviceId, String token) {
        if (deviceId == null || deviceId.isEmpty() || token == null || token.isEmpty()) {
            return false;
        }
        String encrypted = encrypt(token);
        if (encrypted == null) {
            return false;
        }
        return preferences.edit()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_TOKEN, encrypted)
                .commit();
    }

    public synchronized String getDeviceId() {
        return preferences.getString(KEY_DEVICE_ID, null);
    }

    public synchronized String getDeviceToken() {
        if (preferences.getString(KEY_DEVICE_ID, null) == null) {
            return null;
        }
        String token = decrypt(preferences.getString(KEY_TOKEN, null));
        if (token == null) {
            clearCredentials();
        }
        return token;
    }

    public synchronized boolean hasCredentials() {
        return preferences.getString(KEY_DEVICE_ID, null) != null
                && preferences.getString(KEY_TOKEN, null) != null;
    }

    public synchronized void clearCredentials() {
        preferences.edit()
                .remove(KEY_DEVICE_ID)
                .remove(KEY_TOKEN)
                .apply();
    }

    public synchronized boolean savePendingCode(String code) {
        if (code == null || code.isEmpty()) {
            return false;
        }
        String encrypted = encrypt(code);
        if (encrypted == null) {
            return false;
        }
        return preferences.edit().putString(KEY_PENDING_CODE, encrypted).commit();
    }

    public synchronized String getPendingCode() {
        return decrypt(preferences.getString(KEY_PENDING_CODE, null));
    }

    public synchronized void clearPendingCode() {
        preferences.edit().remove(KEY_PENDING_CODE).apply();
    }

    /** 已展示过的事件返回 true；避免重连补发时重复弹通知。 */
    public synchronized boolean hasSeen(String eventId) {
        if (eventId == null || eventId.isEmpty()) {
            return false;
        }
        String safe = eventId.replace("\n", "").replace("\r", "");
        return readSeen().contains(safe);
    }

    /** 事件第一次出现返回 true；已见集合按 FIFO 保留最近 200 条。 */
    public synchronized boolean markSeen(String eventId) {
        if (eventId == null || eventId.isEmpty()) {
            return false;
        }
        String safe = eventId.replace("\n", "").replace("\r", "");
        List<String> seen = readSeen();
        if (seen.contains(safe)) {
            return false;
        }
        seen.add(safe);
        while (seen.size() > SEEN_LIMIT) {
            seen.remove(0);
        }
        preferences.edit().putString(KEY_SEEN, join(seen)).apply();
        return true;
    }

    private List<String> readSeen() {
        List<String> result = new ArrayList<>();
        String raw = preferences.getString(KEY_SEEN, "");
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String line : raw.split("\n")) {
            if (!line.isEmpty()) {
                result.add(line);
            }
        }
        return result;
    }

    private static String join(List<String> values) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                builder.append('\n');
            }
            builder.append(values.get(i));
        }
        return builder.toString();
    }

    private SecretKey key() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        if (keyStore.containsAlias(ALIAS)) {
            java.security.Key existing = keyStore.getKey(ALIAS, null);
            if (existing instanceof SecretKey) {
                return (SecretKey) existing;
            }
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }

    private String encrypt(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] ciphertext = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
            return Base64.encodeToString(combined, Base64.NO_WRAP);
        } catch (Exception failure) {
            return null;
        }
    }

    private String decrypt(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return null;
        }
        try {
            byte[] combined = Base64.decode(encoded, Base64.NO_WRAP);
            if (combined.length <= GCM_IV_BYTES) {
                return null;
            }
            byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_BYTES);
            byte[] ciphertext = Arrays.copyOfRange(
                    combined, GCM_IV_BYTES, combined.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            return null;
        }
    }
}
