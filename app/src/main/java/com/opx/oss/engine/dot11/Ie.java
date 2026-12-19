package com.opx.oss.engine.dot11;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 802.11 information elements: walking them and building the client's own set. */
public final class Ie {

    public static final int SSID = 0;
    public static final int RATES = 1;
    public static final int DS_PARAM = 3;
    public static final int RSN = 48;
    public static final int HT_CAP = 45;
    public static final int HT_INFO = 61;
    /** Channel switch announcement. */
    public static final int CSA = 37;
    public static final int EXT_RATES = 50;
    public static final int VENDOR = 221;

    private static final byte[] WPA_OUI = {0x00, 0x50, (byte) 0xF2, 0x01};
    private static final byte[] WPS_OUI = {0x00, 0x50, (byte) 0xF2, 0x04};

    /** One information element: its tag, its body and the raw bytes including tag and length. */
    public static final class Element {
        public final int tag;
        public final byte[] body;
        public final byte[] raw;

        Element(int tag, byte[] body, byte[] raw) {
            this.tag = tag;
            this.body = body;
            this.raw = raw;
        }
    }

    private Ie() {
    }

    public static List<Element> parse(byte[] data, int start) {
        List<Element> elements = new ArrayList<>();
        int i = Math.max(0, start);
        while (i + 2 <= data.length) {
            int tag = data[i] & 0xFF;
            int length = data[i + 1] & 0xFF;
            int end = i + 2 + length;
            if (end > data.length) break;
            byte[] body = new byte[length];
            System.arraycopy(data, i + 2, body, 0, length);
            byte[] raw = new byte[length + 2];
            System.arraycopy(data, i, raw, 0, length + 2);
            elements.add(new Element(tag, body, raw));
            i = end;
        }
        return elements;
    }

    public static Element first(List<Element> elements, int tag) {
        for (Element element : elements) if (element.tag == tag) return element;
        return null;
    }

    public static boolean isWpa(List<Element> elements) {
        for (Element element : elements) {
            if (element.tag == VENDOR && startsWith(element.body, WPA_OUI)) return true;
        }
        return false;
    }

    public static boolean isWps(List<Element> elements) {
        for (Element element : elements) {
            if (element.tag == VENDOR && startsWith(element.body, WPS_OUI)) return true;
        }
        return false;
    }

    public static byte[] ssid(String ssid) {
        byte[] raw = ssid.getBytes(StandardCharsets.UTF_8);
        int length = Math.min(raw.length, 32);
        byte[] out = new byte[length + 2];
        out[0] = 0x00;
        out[1] = (byte) length;
        System.arraycopy(raw, 0, out, 2, length);
        return out;
    }

    private static final byte[] RATES_24 = {
            (byte) 0x82, (byte) 0x84, (byte) 0x8B, (byte) 0x96, 0x0C, 0x12, 0x18, 0x24
    };
    private static final byte[] RATES_5 = {
            (byte) 0x8C, 0x12, (byte) 0x98, 0x24, (byte) 0xB0, 0x48, 0x60, 0x6C
    };
    private static final byte[] EXT_RATES_24 = {0x30, 0x48, 0x60, 0x6C};

    public static byte[] rates(int channel) {
        byte[] rates = channel > 14 ? RATES_5 : RATES_24;
        byte[] out = new byte[rates.length + 2];
        out[0] = (byte) RATES;
        out[1] = (byte) rates.length;
        System.arraycopy(rates, 0, out, 2, rates.length);
        return out;
    }

    public static byte[] extRates(int channel) {
        if (channel > 14) return new byte[0];
        byte[] out = new byte[EXT_RATES_24.length + 2];
        out[0] = (byte) EXT_RATES;
        out[1] = (byte) EXT_RATES_24.length;
        System.arraycopy(EXT_RATES_24, 0, out, 2, EXT_RATES_24.length);
        return out;
    }

    /** HT Capabilities (tag 45): 20 MHz only, one spatial stream MCS 0-7, static SMPS. */
    public static byte[] htCapabilities() {
        byte[] out = new byte[28];
        out[0] = (byte) HT_CAP;
        out[1] = 0x1A;              // 26-byte body
        out[2] = 0x2D;              // HT capabilities: LDPC, 20 MHz, SISO
        out[3] = 0x01;              // AMPDU parameters
        out[4] = 0x1B;              // supported MCS set
        out[5] = (byte) 0xFF;
        return out;                 // the rest of the MCS/extension fields stay zero
    }

    /**
     * A channel switch announcement: tells every client on the BSSID to move to {@code channel}
     * after {@code count} beacons. Used by the twin to pull clients off the real AP.
     */
    public static byte[] csa(int channel, int count) {
        return new byte[]{(byte) CSA, 0x03, 0x01, (byte) (channel & 0xFF), (byte) Math.max(0, count)};
    }

    /** Extended channel switch announcement: mode, operating class, channel, count. */
    public static byte[] ecsa(int channel, int operatingClass, int count) {
        return new byte[]{0x3C, 0x04, 0x01, (byte) (operatingClass & 0xFF),
                (byte) (channel & 0xFF), (byte) Math.max(0, count)};
    }

    /** Neighbor Report element (802.11k, ID 52) naming one candidate BSS for a BTM request. */
    public static byte[] neighborReport(byte[] bssid, int operatingClass, int channel,
                                        int preference) {
        byte[] body = new byte[16];
        System.arraycopy(bssid, 0, body, 0, 6);
        // BSSID Information: AP reachability = Reachable (bits 0-1 = 3), little-endian.
        body[6] = 0x03;
        body[10] = (byte) operatingClass;
        body[11] = (byte) channel;
        body[12] = 0x07; // PHY type HT
        body[13] = 0x03; // Candidate Preference subelement
        body[14] = 0x01;
        body[15] = (byte) preference;
        byte[] out = new byte[body.length + 2];
        out[0] = 0x34;
        out[1] = (byte) body.length;
        System.arraycopy(body, 0, out, 2, body.length);
        return out;
    }

    /** Secondary channel offset: 0 = 20 MHz (no secondary), 1 = above, 3 = below. */
    public static byte[] secondaryChannelOffset(int offset) {
        return new byte[]{0x3E, 0x01, (byte) (offset & 0xFF)};
    }

    public static byte[] dsParam(int channel) {
        return new byte[]{(byte) DS_PARAM, 0x01, (byte) (channel & 0xFF)};
    }

    /** The generic WPA2-PSK/CCMP RSN element, used when an AP's own RSN is unusable. */
    public static final byte[] GENERIC_RSN = {
            0x30, 0x14, 0x01, 0x00,
            0x00, 0x0F, (byte) 0xAC, 0x04, 0x01, 0x00, 0x00,
            0x00, 0x0F, (byte) 0xAC, 0x04, 0x01, 0x00, 0x00,
            0x00, 0x0F, (byte) 0xAC, 0x02, 0x00, 0x00
    };

    private static final int AKM_PSK = 2;

    /**
     * Rewrite the AP's RSN element to a single PSK AKM over the AP's ciphers, dropping its
     * PMKID list: a client that echoes the AP's full AKM list is ignored, and one PSK AKM
     * keeps the four-way handshake on the PSK path. {@code null} when the element is malformed
     * and the caller should fall back to {@link #GENERIC_RSN}.
     */
    public static byte[] forcePskAkm(byte[] rsnRaw, boolean pmfCapable) {
        if (rsnRaw == null || rsnRaw.length < 10 || (rsnRaw[0] & 0xFF) != RSN) return null;
        int length = rsnRaw[1] & 0xFF;
        if (length < 8) return null;
        byte[] body = new byte[length];
        System.arraycopy(rsnRaw, 2, body, 0, length);

        int pairwiseCount = (body[6] & 0xFF) | ((body[7] & 0xFF) << 8);
        int akmOffset = 8 + 4 * pairwiseCount;
        if (akmOffset + 2 > body.length) return null;
        int akmCount = (body[akmOffset] & 0xFF) | ((body[akmOffset + 1] & 0xFF) << 8);
        if (akmOffset + 2 + 4 * akmCount > body.length) return null;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(body, 0, akmOffset);
        out.write(0x01);
        out.write(0x00);
        out.write(0x00);
        out.write(0x0F);
        out.write(0xAC);
        out.write(AKM_PSK);
        if (pmfCapable) {
            out.write(0x80);   // RSN caps, MFPC=1, MFPR=0
            out.write(0x00);
            out.write(0x00);   // PMKID count = 0
            out.write(0x00);
            out.write(0x00);   // group-mgmt: BIP-CMAC-128
            out.write(0x0F);
            out.write(0xAC);
            out.write(0x06);
        } else {
            out.write(0x00);
            out.write(0x00);
        }

        byte[] rebuilt = out.toByteArray();
        byte[] element = new byte[rebuilt.length + 2];
        element[0] = (byte) RSN;
        element[1] = (byte) rebuilt.length;
        System.arraycopy(rebuilt, 0, element, 2, rebuilt.length);
        return element;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (data[i] != prefix[i]) return false;
        return true;
    }
}
