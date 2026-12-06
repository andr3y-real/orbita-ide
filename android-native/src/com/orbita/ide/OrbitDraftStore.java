package com.orbita.ide;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class OrbitDraftStore {
    private static final String KEY_ALIAS = "orbita_message_drafts";
    private static final int IV_BYTES = 12;
    private final SharedPreferences drafts;
    private SecretKey cachedKey;

    OrbitDraftStore(Context context) {
        drafts = context.getSharedPreferences("orbita_message_drafts", Context.MODE_PRIVATE);
    }

    String read(String conversation) {
        String saved = drafts.getString(conversation, "");
        if (saved.isEmpty()) return "";
        try {
            byte[] blob = Base64.decode(saved, Base64.NO_WRAP);
            if (blob.length < IV_BYTES + 16) return "";
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, blob, 0, IV_BYTES));
            cipher.updateAAD(conversation.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(blob, IV_BYTES, blob.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException failure) {
            return "";
        }
    }

    void save(String conversation, String text) {
        if (text.isEmpty()) {
            if (drafts.contains(conversation)) drafts.edit().remove(conversation).apply();
            return;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            cipher.updateAAD(conversation.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            if (iv.length != IV_BYTES) return;
            byte[] blob = Arrays.copyOf(iv, IV_BYTES + encrypted.length);
            System.arraycopy(encrypted, 0, blob, IV_BYTES, encrypted.length);
            drafts.edit().putString(conversation, Base64.encodeToString(blob, Base64.NO_WRAP)).apply();
        } catch (IOException | GeneralSecurityException failure) {
            android.util.Log.w("OrbitDraftStore", "Draft storage unavailable", failure);
        }
    }

    private SecretKey key() throws IOException, GeneralSecurityException {
        if (cachedKey != null) return cachedKey;
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (existing != null) return cachedKey = existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return cachedKey = generator.generateKey();
    }
}
