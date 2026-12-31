package com.lx04.ai;

import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Device-bound AES key. Ciphertext is committed atomically with its endpoint. */
final class CredentialStore {
    private static final String ALIAS = "daai.config.v1";
    private static final String PROVIDER = "AndroidKeyStore";

    private static SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance(PROVIDER);
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        if (!create) throw new IllegalStateException();
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return gen.generateKey();
    }

    private static byte[] binding(String field, String endpoint) {
        return (field + "\n" + endpoint).getBytes(StandardCharsets.UTF_8);
    }

    static String read(SharedPreferences sp, String field, String endpoint) throws Exception {
        String encoded = sp.getString(field + ".sealed", "");
        if (encoded.isEmpty()) return "";
        byte[] blob = Base64.decode(encoded, Base64.NO_WRAP);
        if (blob.length < 28) throw new IllegalArgumentException();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, blob, 0, 12));
        cipher.updateAAD(binding(field, endpoint));
        return new String(cipher.doFinal(blob, 12, blob.length - 12), StandardCharsets.UTF_8);
    }

    static void write(SharedPreferences.Editor edit, String field, String endpoint, String value) throws Exception {
        edit.remove(field);
        if (value.isEmpty()) {
            edit.remove(field + ".sealed");
            return;
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        cipher.updateAAD(binding(field, endpoint));
        byte[] iv = cipher.getIV();
        if (iv.length != 12) throw new IllegalStateException();
        byte[] bytes = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        byte[] blob = Arrays.copyOf(iv, iv.length + bytes.length);
        System.arraycopy(bytes, 0, blob, iv.length, bytes.length);
        edit.putString(field + ".sealed", Base64.encodeToString(blob, Base64.NO_WRAP));
    }

    // Discard the retired bundled value during migration without embedding it again.
    static boolean retired(String value) throws Exception {
        byte[] retired = {40, 53, -69, -40, 55, 91, 0, 89, -84, -48, 90, 9, -36, 73, -49, -70, -112, 20, -76, 118, -31, 108, 79, 11, 52, -108, -106, -54, -72, 20, 73, -85};
        return MessageDigest.isEqual(retired, MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
