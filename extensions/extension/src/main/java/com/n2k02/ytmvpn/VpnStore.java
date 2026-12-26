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
import java.util.function.Consumer;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Keeps the settings in a preferences file of their own, so the exports of other patches never
 * include them. The configurations hold private keys, and the account a session. Both are encrypted with the
 * Android Keystore.
 */
@SuppressLint("ApplySharedPref") // The app is restarted right after a change.
final class VpnStore {
    private static final String FILE = "n2k02_vpn";
    private static final String KEY_ALIAS = "n2k02_vpn";
    private static final String ENABLED = "enabled";
    private static final String CONFIG = "config";
    private static final String ACCOUNT = "proton";
    private static final String UPDATED = "proton_updated";
    private static final String TRIED = "proton_tried";
    private static final int IV_LENGTH = 12;
    private static final Object LOCK = new Object();
    private static volatile int revision;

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

    /** Changes the saved list. The page and the background work can do so at the same time. */
    VpnList edit(Consumer<VpnList> change) throws GeneralSecurityException, IOException {
        synchronized (LOCK) {
            VpnList list = load();
            change.accept(list);
            if (list.isEmpty()) preferences.edit().remove(CONFIG).remove(ENABLED).commit();
            else preferences.edit().putString(CONFIG, encrypt(list.serialize())).commit();
            revision++;
            return list;
        }
    }

    VpnList load() throws GeneralSecurityException, IOException {
        synchronized (LOCK) {
            return VpnList.parse(decrypt(CONFIG));
        }
    }

    /** Changes with every edit, to notice changes without reading the list. */
    static int revision() {
        return revision;
    }

    /** @param account Null to forget it. */
    void saveAccount(ProtonAccount account) throws GeneralSecurityException, IOException {
        synchronized (LOCK) {
            if (account == null) preferences.edit().remove(ACCOUNT).commit();
            else preferences.edit().putString(ACCOUNT, encrypt(account.serialize())).commit();
        }
    }

    /** @return The Proton account that is signed in, or null. */
    ProtonAccount loadAccount() throws GeneralSecurityException, IOException {
        synchronized (LOCK) {
            return ProtonAccount.parse(decrypt(ACCOUNT), ProtonAccount.HTTP);
        }
    }

    boolean isSignedIn() {
        return preferences.contains(ACCOUNT);
    }

    long updated() {
        return preferences.getLong(UPDATED, 0);
    }

    long tried() {
        return preferences.getLong(TRIED, 0);
    }

    void setUpdated(long time) {
        preferences.edit().putLong(UPDATED, time).putLong(TRIED, time).commit();
    }

    void setTried(long time) {
        preferences.edit().putLong(TRIED, time).commit();
    }

    private static String encrypt(String text) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] encrypted = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        byte[] stored = new byte[iv.length + encrypted.length];
        System.arraycopy(iv, 0, stored, 0, iv.length);
        System.arraycopy(encrypted, 0, stored, iv.length, encrypted.length);
        return Base64.encodeToString(stored, Base64.NO_WRAP);
    }

    /** @return An empty string if there is nothing stored. */
    private String decrypt(String name) throws GeneralSecurityException, IOException {
        byte[] stored = Base64.decode(preferences.getString(name, ""), Base64.NO_WRAP);
        if (stored.length <= IV_LENGTH) return "";
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, stored, 0, IV_LENGTH));
        return new String(
                cipher.doFinal(stored, IV_LENGTH, stored.length - IV_LENGTH), StandardCharsets.UTF_8);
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
