package com.opx.oss.engine;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The capture vault: handshakes, PMKIDs, portal submissions and recovered keys written next to
 * the app, under its own files directory, so nothing depends on shared storage or a runtime
 * prefix.
 *
 * <p>Every {@link #save} appends one AES-GCM frame (magic, length, IV, ciphertext) sealed with
 * an AndroidKeyStore key, so the files are useless without this device's keystore even if the
 * app directory is copied. {@link #read} decrypts the frames back; bytes written by older
 * builds (plain text before the first frame) are passed through unchanged.
 */
public final class Vault {

    private static final String DIRECTORY = "vault";
    private static final String KEY_ALIAS = "opx-vault-v1";
    private static final byte[] MAGIC = "OPXV1".getBytes(StandardCharsets.US_ASCII);
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private Vault() {
    }

    public static File dir(Context context) {
        File directory = new File(context.getFilesDir(), DIRECTORY);
        if (!directory.isDirectory()) directory.mkdirs();
        return directory;
    }

    public static File save(Context context, String name, byte[] data) throws IOException {
        File target = new File(dir(context), safe(name));
        byte[] frame = encrypt(data);
        try (FileOutputStream out = new FileOutputStream(target, true)) {
            out.write(frame);
        }
        return target;
    }

    /**
     * Decrypts a vault file back to plain bytes: framed records are unsealed, any leading
     * legacy plain-text (from before encryption) is kept as-is.
     */
    public static byte[] read(Context context, String name) throws IOException {
        File target = new File(dir(context), safe(name));
        byte[] all;
        try (FileInputStream in = new FileInputStream(target)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int got;
            while ((got = in.read(chunk)) >= 0) buffer.write(chunk, 0, got);
            all = buffer.toByteArray();
        }
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        int offset = 0;
        while (offset < all.length) {
            if (startsWith(all, offset, MAGIC) && offset + MAGIC.length + 4 + IV_LENGTH <= all.length) {
                int length = ((all[offset + 5] & 0xFF) << 24)
                        | ((all[offset + 6] & 0xFF) << 16)
                        | ((all[offset + 7] & 0xFF) << 8)
                        | (all[offset + 8] & 0xFF);
                int ivAt = offset + MAGIC.length + 4;
                int dataAt = ivAt + IV_LENGTH;
                if (length < 0 || dataAt + length > all.length) break;
                byte[] iv = new byte[IV_LENGTH];
                System.arraycopy(all, ivAt, iv, 0, IV_LENGTH);
                try {
                    plain.write(decrypt(iv, all, dataAt, length));
                } catch (GeneralSecurityException e) {
                    throw new IOException("vault decrypt failed", e);
                }
                offset = dataAt + length;
            } else {
                int next = offset + 1;
                while (next < all.length && !startsWith(all, next, MAGIC)) next++;
                plain.write(all, offset, next - offset);
                offset = next;
            }
        }
        return plain.toByteArray();
    }

    public static List<File> list(Context context) {
        File[] files = dir(context).listFiles();
        List<File> captures = new ArrayList<>();
        if (files != null) {
            for (File file : files) if (file.isFile()) captures.add(file);
        }
        captures.sort(Comparator.comparingLong(File::lastModified).reversed());
        return captures;
    }

    public static boolean delete(Context context, String name) {
        File target = new File(dir(context), safe(name));
        return target.isFile() && target.delete();
    }

    /** The {@code captures} event's payload: name, size and when each capture was written. */
    public static JSONArray toJson(Context context) {
        JSONArray array = new JSONArray();
        for (File file : list(context)) {
            JSONObject entry = new JSONObject();
            try {
                entry.put("name", file.getName());
                entry.put("path", file.getAbsolutePath());
                entry.put("size", file.length());
                entry.put("modified", file.lastModified());
            } catch (Exception ignored) {
                // Every value above is a plain type.
            }
            array.put(entry);
        }
        return array;
    }

    /** Keeps a capture name inside the vault: no separators, no traversal. */
    private static String safe(String name) {
        String cleaned = name == null ? "" : name.replace('/', '_').replace('\\', '_').trim();
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) cleaned = "capture";
        return cleaned;
    }

    // ------------------------------------------------------------ encryption

    private static byte[] encrypt(byte[] data) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] sealed = cipher.doFinal(data);
            byte[] iv = cipher.getIV();
            ByteArrayOutputStream frame = new ByteArrayOutputStream(
                    MAGIC.length + 4 + iv.length + sealed.length);
            frame.write(MAGIC);
            frame.write((sealed.length >>> 24) & 0xFF);
            frame.write((sealed.length >>> 16) & 0xFF);
            frame.write((sealed.length >>> 8) & 0xFF);
            frame.write(sealed.length & 0xFF);
            frame.write(iv);
            frame.write(sealed);
            return frame.toByteArray();
        } catch (GeneralSecurityException e) {
            // Never fall back to plaintext: a capture that cannot be sealed is not written.
            throw new IOException("vault encrypt failed", e);
        }
    }

    private static byte[] decrypt(byte[] iv, byte[] from, int offset, int length)
            throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS, iv));
        return cipher.doFinal(from, offset, length);
    }

    private static Key key() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        Key existing = store.getKey(KEY_ALIAS, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    private static boolean startsWith(byte[] bytes, int offset, byte[] prefix) {
        if (offset + prefix.length > bytes.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[offset + i] != prefix[i]) return false;
        }
        return true;
    }
}
