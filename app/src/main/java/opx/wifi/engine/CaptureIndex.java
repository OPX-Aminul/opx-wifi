package opx.wifi.engine;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The capture index, built in the app's own files: the {@code captures} event's rows and
 * recovered credentials, read straight from the two directories the engine writes to.
 * <p>
 * Handshake files are {@code .22000} hash lines, WEP keys are {@code wep_<bssid>.key}, WPA keys
 * recovered later are {@code wpa_<bssid>.key}, and the rooted WPS sweep writes
 * {@code *_wps_pin.txt}. Vault files are unsealed through {@link Vault#read}; the captures
 * directory holds plain files.
 */
public final class CaptureIndex {

    private CaptureIndex() {
    }

    /** The directory the rooted WPS sweep and imports write to. */
    public static File capturesDir(Context context) {
        File dir = new File(context.getFilesDir(), "captures");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    /** True when this file lives in the encrypted vault rather than the captures directory. */
    private static boolean inVault(File file) {
        File parent = file.getParentFile();
        return parent != null && "vault".equals(parent.getName());
    }

    private static String readText(Context context, File file) {
        try {
            byte[] data = inVault(file)
                    ? Vault.read(context, file.getName())
                    : Files.readAllBytes(file.toPath());
            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException failed) {
            return "";
        }
    }

    /** Every WPA hash line in one file, trimmed, without blank lines. */
    public static List<String> hashLines(String text) {
        List<String> lines = new ArrayList<>();
        if (text == null) return lines;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("WPA*") && line.length() > 20) lines.add(line);
        }
        return lines;
    }

    /** All saved captures and credentials as the app's {@code captures} reply. */
    public static JSONObject payload(Context context, Map<String, String> ssids) {
        File capturesDir = capturesDir(context);
        File vaultDir = Vault.dir(context);
        List<File> files = new ArrayList<>();
        File[] plain = capturesDir.listFiles();
        if (plain != null) for (File file : plain) if (file.isFile()) files.add(file);
        File[] sealed = vaultDir.listFiles();
        if (sealed != null) for (File file : sealed) if (file.isFile()) files.add(file);
        files.sort(Comparator.comparingLong(File::lastModified).reversed());

        // Keys first, so a capture row can carry the key recovered for its BSSID.
        Map<String, String> wpaKeys = new HashMap<>();
        for (File file : files) {
            String name = file.getName();
            if (name.startsWith("wpa_") && name.endsWith(".key")) {
                String bssid = bssidFromDashed(name.substring(4, name.length() - 4));
                String value = readText(context, file).trim();
                if (!bssid.isEmpty() && !value.isEmpty()) wpaKeys.put(bssid, value);
            }
        }

        JSONArray captures = new JSONArray();
        JSONArray credentials = new JSONArray();
        Set<String> seenCredentials = new HashSet<>();
        Map<String, String> newestCapture = new LinkedHashMap<>();
        long totalBytes = 0;
        int cracked = 0;
        for (File file : files) {
            String name = file.getName();
            long when = file.lastModified() / 1000L;
            if (name.endsWith(".22000")) {
                List<String> lines = hashLines(readText(context, file));
                if (lines.isEmpty()) continue;
                String first = lines.get(0);
                String bssid = hashField(first, 3);
                if (bssid.isEmpty() && name.startsWith("capture_")) {
                    bssid = bssidFromDashed(name.substring(8, name.length() - 6));
                }
                String ssid = decodeSsid(hashField(first, 5));
                if (ssid.isEmpty() && ssids != null) {
                    String known = ssids.get(bssid);
                    if (known != null) ssid = known;
                }
                boolean pmkid = first.startsWith("WPA*01") || first.startsWith("WPA*03");
                JSONObject row = new JSONObject();
                JSONArray keys = new JSONArray();
                String key = wpaKeys.get(bssid);
                if (key != null && !key.isEmpty()) {
                    keys.put(key);
                    cracked++;
                }
                try {
                    row.put("id", name).put("path", file.getAbsolutePath())
                            .put("ssid", ssid).put("bssid", bssid)
                            .put("kind", pmkid ? "pmkid" : "handshake")
                            .put("when", when).put("size", file.length())
                            .put("keys", keys);
                } catch (Exception ignored) {
                    // Plain values only.
                }
                captures.put(row);
                totalBytes += file.length();
                newestCapture.putIfAbsent(bssid, name);
                continue;
            }
            if (name.startsWith("wep_") && name.endsWith(".key")) {
                String value = readText(context, file).trim();
                if (value.isEmpty()) continue;
                String bssid = bssidFromDashed(name.substring(4, name.length() - 4));
                addCredential(credentials, seenCredentials, file, when,
                        "wep", bssid, ssidOf(ssids, bssid), value, "", newestCapture);
            } else if (name.endsWith("_wps_pin.txt")) {
                Map<String, String> fields = keyValues(readText(context, file));
                String ssid = fields.getOrDefault("SSID", "");
                String bssid = fields.getOrDefault("BSSID", "").toLowerCase(Locale.US);
                String psk = fields.getOrDefault("PSK", "").trim();
                String pin = fields.getOrDefault("PIN", "").trim();
                if (psk.isEmpty() && pin.isEmpty()) continue;
                addCredential(credentials, seenCredentials, file, when,
                        "wps_pin", bssid, ssid, psk, pin, newestCapture);
            }
        }

        JSONObject payload = new JSONObject();
        try {
            payload.put("captures", captures).put("credentials", credentials)
                    .put("count", captures.length()).put("cracked", cracked)
                    .put("bytes", totalBytes)
                    .put("directory", capturesDir.getAbsolutePath());
        } catch (Exception ignored) {
            // Plain values only.
        }
        return payload;
    }

    private static void addCredential(JSONArray credentials, Set<String> seen, File file,
                                      long when, String kind, String bssid, String ssid,
                                      String value, String pin, Map<String, String> newest) {
        String identity = kind + "|" + bssid + "|" + value + "|" + pin;
        if (!seen.add(identity)) return;
        JSONObject row = new JSONObject();
        try {
            row.put("id", file.getName()).put("path", file.getAbsolutePath())
                    .put("ssid", ssid == null ? "" : ssid).put("bssid", bssid)
                    .put("kind", kind).put("value", value == null ? "" : value)
                    .put("pin", pin == null ? "" : pin).put("when", when)
                    .put("capture", newest.getOrDefault(bssid, ""));
        } catch (Exception ignored) {
            // Plain values only.
        }
        credentials.put(row);
    }

    private static String ssidOf(Map<String, String> ssids, String bssid) {
        if (ssids == null || bssid == null) return "";
        String known = ssids.get(bssid);
        return known == null ? "" : known;
    }

    /** The hash lines of one saved capture, by file name or absolute path; empty when unknown. */
    public static List<String> lines(Context context, String capture) {
        if (capture == null || capture.isEmpty()) return new ArrayList<>();
        File capturesDir = capturesDir(context);
        File vaultDir = Vault.dir(context);
        for (File dir : new File[]{capturesDir, vaultDir}) {
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File file : children) {
                if (!file.isFile()) continue;
                if (file.getName().equals(capture) || file.getAbsolutePath().equals(capture)) {
                    return hashLines(readText(context, file));
                }
            }
        }
        return new ArrayList<>();
    }

    /** Every hash line already in the vault or captures directory, for import dedupe. */
    public static Set<String> allLines(Context context) {
        Set<String> lines = new HashSet<>();
        for (File dir : new File[]{capturesDir(context), Vault.dir(context)}) {
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File file : children) {
                if (file.isFile() && file.getName().endsWith(".22000")) {
                    lines.addAll(hashLines(readText(context, file)));
                }
            }
        }
        return lines;
    }

    // ---------------------------------------------------------------- helpers

    /** One star-separated field of a hash line. */
    public static String hashField(String line, int index) {
        if (line == null) return "";
        String[] parts = line.trim().split("\\*", -1);
        return index >= 0 && index < parts.length ? parts[index] : "";
    }

    /** A lower-case colon MAC from the 12-hex field of a hash line, or "". */
    public static String hashBssid(String line) {
        String field = hashField(line, 3).toLowerCase(Locale.US);
        return compactMac(field);
    }

    public static String compactMac(String hex) {
        if (hex == null || hex.length() < 12) return "";
        return hex.substring(0, 2) + ":" + hex.substring(2, 4) + ":" + hex.substring(4, 6)
                + ":" + hex.substring(6, 8) + ":" + hex.substring(8, 10) + ":"
                + hex.substring(10, 12);
    }

    public static String bssidFromDashed(String dashed) {
        String text = dashed == null ? "" : dashed.toLowerCase(Locale.US);
        return text.replace('-', ':');
    }

    private static String decodeSsid(String hex) {
        byte[] raw = hexBytes(hex);
        return raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
    }

    /** Hex text as bytes, or {@code null} when it is not valid even-length hex. */
    public static byte[] hexBytes(String hex) {
        if (hex == null) return null;
        String text = hex.trim();
        if (text.isEmpty() || (text.length() & 1) != 0) return null;
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int high = Character.digit(text.charAt(i * 2), 16);
            int low = Character.digit(text.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) return null;
            out[i] = (byte) ((high << 4) | low);
        }
        return out;
    }

    private static Map<String, String> keyValues(String text) {
        Map<String, String> fields = new HashMap<>();
        for (String raw : text.split("\\r?\\n")) {
            int at = raw.indexOf(':');
            if (at <= 0) continue;
            fields.put(raw.substring(0, at).trim().toUpperCase(Locale.US),
                    raw.substring(at + 1).trim());
        }
        return fields;
    }

    /** The SSDIs by BSSID from the live scan book, for capture rows that have no SSID yet. */
    public static Map<String, String> ssids(ScanBook book) {
        Map<String, String> out = new HashMap<>();
        if (book == null) return out;
        for (AccessPoint ap : book.list()) {
            if (ap.bssid != null && ap.ssid != null && !ap.ssid.isEmpty()) {
                out.put(ap.bssid.toLowerCase(Locale.US), ap.ssid);
            }
        }
        return out;
    }

    /** True when the entry is one of the three hash-line kinds, for tests and callers. */
    public static boolean isHashKind(String kind) {
        return Arrays.asList("handshake", "pmkid", "sae").contains(kind);
    }
}
