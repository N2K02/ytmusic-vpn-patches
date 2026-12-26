package com.n2k02.ytmvpn;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Keeps the settings in a preferences file of their own, so the exports of other patches never
 * include them. The configurations hold private keys and are encrypted with the Android Keystore.
 */
@SuppressLint("ApplySharedPref") // The app is restarted right after a change.
final class VpnStore {
    private static final String FILE = "n2k02_vpn";
    private static final String KEY_ALIAS = "n2k02_vpn";
    private static final String ENABLED = "enabled";
    private static final String CONFIG = "config";
    private static final int IV_LENGTH = 12;

    private final SharedPreferences preferences;

    VpnStore(Context context) {
        preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    boolean isEnabled() {
        return preferences.getBoolean(ENABLED, false);
    }

    void setEnabled(boolean enabled) {
        preferences.edit().putBoolean(ENABLED, enabled).commit();
    }

    void save(VpnList list) throws GeneralSecurityException, IOException {
        if (list.isEmpty()) {
            preferences.edit().remove(CONFIG).remove(ENABLED).commit();
            return;
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] encrypted = cipher.doFinal(list.serialize().getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        byte[] stored = new byte[iv.length + encrypted.length];
        System.arraycopy(iv, 0, stored, 0, iv.length);
        System.arraycopy(encrypted, 0, stored, iv.length, encrypted.length);
        preferences.edit().putString(CONFIG, Base64.encodeToString(stored, Base64.NO_WRAP)).commit();
    }

    VpnList load() throws GeneralSecurityException, IOException {
        byte[] stored = Base64.decode(preferences.getString(CONFIG, ""), Base64.NO_WRAP);
        if (stored.length <= IV_LENGTH) return new VpnList();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, stored, 0, IV_LENGTH));
        return VpnList.parse(new String(
                cipher.doFinal(stored, IV_LENGTH, stored.length - IV_LENGTH), StandardCharsets.UTF_8));
    }

    private static SecretKey key() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        Key existing = store.getKey(KEY_ALIAS, null);
        if (existing != null) return (SecretKey) existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }
}
