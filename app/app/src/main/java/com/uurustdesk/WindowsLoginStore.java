package com.uurustdesk;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.UnrecoverableKeyException;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;

/** 按服务器和设备保存 Windows 登录密码，密钥仅保留在 Android Keystore。 */
final class WindowsLoginStore {
    private static final String KEY_ALIAS = "com.uurustdesk.windows-login.v1";
    private final SharedPreferences preferences;

    WindowsLoginStore(Context context) {
        preferences = context.getSharedPreferences("windows_login", Context.MODE_PRIVATE);
    }

    static String scope(String address, String serverKey, String peer) {
        String id = peer.endsWith("/r") ? peer.substring(0, peer.length() - 2) : peer;
        // 同一设备在不同自建服务或不同服务公钥下不能共用系统密码。
        String identity = new JSONArray().put(address.toLowerCase(Locale.ROOT))
                .put(serverKey).put(id).toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(digest, Base64.NO_WRAP | Base64.URL_SAFE);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("无法生成设备凭据标识", error);
        }
    }

    boolean contains(String scope) {
        return preferences.contains(scope);
    }

    void save(String scope, String password) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
        byte[] plain = password.getBytes(StandardCharsets.UTF_8);
        try {
            String value = "1:" + Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":"
                    + Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP);
            if (!preferences.edit().putString(scope, value).commit()) {
                throw new IOException("无法保存 Windows 登录密码");
            }
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    String read(String scope) throws GeneralSecurityException, IOException {
        String value = preferences.getString(scope, null);
        if (value == null) throw new GeneralSecurityException("未保存 Windows 登录密码");
        try {
            String[] parts = value.split(":", -1);
            if (parts.length != 3 || !"1".equals(parts[0])) {
                throw new GeneralSecurityException("Windows 登录凭据格式无效");
            }
            byte[] iv = Base64.decode(parts[1], Base64.NO_WRAP);
            if (iv.length != 12) throw new GeneralSecurityException("Windows 登录凭据格式无效");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, iv));
            cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(Base64.decode(parts[2], Base64.NO_WRAP));
            try {
                return new String(plain, StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } catch (IllegalArgumentException error) {
            throw new GeneralSecurityException("Windows 登录凭据格式无效", error);
        }
    }

    void remove(String scope) throws IOException {
        if (!preferences.edit().remove(scope).commit()) {
            throw new IOException("无法删除 Windows 登录密码");
        }
    }

    private SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        java.security.Key existing = store.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey secretKey) return secretKey;
        if (!create) throw new UnrecoverableKeyException("Windows 登录密码的加密密钥已失效");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }
}
