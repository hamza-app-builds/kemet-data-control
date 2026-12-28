package com.hamza.kemet.throttle;

import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Encrypts the hotspot proxy credential at rest with a non-exportable Android Keystore AES key. */
final class ProxyTokenVault {
    private static final String KEY_ALIAS = "mahbas.hotspot.proxy.token.aes.v1";
    private static final String ENCRYPTED_PREF = "hotspotProxyTokenEnc";
    private static final String LEGACY_PREF = "hotspotProxyToken";
    private static final int GCM_TAG_BITS = 128;

    private ProxyTokenVault() {}

    static synchronized String loadOrMigrate(SharedPreferences prefs) {
        String encrypted = prefs.getString(ENCRYPTED_PREF, "");
        if (encrypted != null && !encrypted.isEmpty()) {
            try {
                return decrypt(encrypted);
            } catch (Exception e) {
                DiagLog.log(null, "PROXY_TOKEN", "Encrypted credential could not be opened: " + e.getClass().getSimpleName());
                return "";
            }
        }

        String legacy = prefs.getString(LEGACY_PREF, "");
        if (legacy == null || legacy.isEmpty()) return "";
        if (store(prefs, legacy)) return legacy;

        // Never leave the old plaintext value behind when secure migration is unavailable.
        prefs.edit().remove(LEGACY_PREF).commit();
        return "";
    }

    static synchronized boolean store(SharedPreferences prefs, String token) {
        if (prefs == null || token == null || token.isEmpty()) return false;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] ciphertext = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            ByteBuffer packed = ByteBuffer.allocate(1 + iv.length + ciphertext.length);
            packed.put((byte) iv.length).put(iv).put(ciphertext);
            String encoded = Base64.encodeToString(packed.array(), Base64.NO_WRAP);
            return prefs.edit().putString(ENCRYPTED_PREF, encoded).remove(LEGACY_PREF).commit();
        } catch (Exception e) {
            DiagLog.log(null, "PROXY_TOKEN", "Credential encryption failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static String decrypt(String encoded) throws Exception {
        byte[] packed = Base64.decode(encoded, Base64.NO_WRAP);
        if (packed.length < 1 + 12 + 16) throw new IllegalArgumentException("Encrypted credential is truncated");
        ByteBuffer buffer = ByteBuffer.wrap(packed);
        int ivLength = buffer.get() & 0xff;
        if (ivLength < 12 || ivLength > 16 || buffer.remaining() <= ivLength + 15) {
            throw new IllegalArgumentException("Encrypted credential has invalid GCM framing");
        }
        byte[] iv = new byte[ivLength];
        buffer.get(iv);
        byte[] ciphertext = new byte[buffer.remaining()];
        buffer.get(ciphertext);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(GCM_TAG_BITS, iv));
        return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            java.security.Key existing = keyStore.getKey(KEY_ALIAS, null);
            if (existing instanceof SecretKey) return (SecretKey) existing;
            throw new IllegalStateException("Android Keystore proxy key has an unexpected type");
        }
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
