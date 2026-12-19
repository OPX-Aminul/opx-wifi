package com.opx.oss.engine.dot11;

import java.util.HashMap;
import java.util.Map;

/**
 * EAP (802.1X EAPOL-Type-0) classification (RFC 3748): Code and Type of an EAP body, never
 * the credential payload. WSC rides the expanded type and stays on the EAPOL-Key path.
 */
public final class Eap {

    public static final int REQUEST = 1;
    public static final int RESPONSE = 2;
    public static final int SUCCESS = 3;
    public static final int FAILURE = 4;

    /** Expanded Type: WSC rides it and stays on the EapolPacket path. */
    public static final int TYPE_EXPANDED = 0xFE;

    private static final Map<Integer, String> METHOD_NAMES = new HashMap<>();

    static {
        METHOD_NAMES.put(1, "Identity");
        METHOD_NAMES.put(2, "Notification");
        METHOD_NAMES.put(3, "Nak");
        METHOD_NAMES.put(4, "MD5-Challenge");
        METHOD_NAMES.put(5, "OTP");
        METHOD_NAMES.put(6, "GTC");
        METHOD_NAMES.put(13, "EAP-TLS");
        METHOD_NAMES.put(17, "LEAP");
        METHOD_NAMES.put(18, "EAP-SIM");
        METHOD_NAMES.put(21, "EAP-TTLS");
        METHOD_NAMES.put(23, "EAP-AKA");
        METHOD_NAMES.put(25, "PEAP");
        METHOD_NAMES.put(26, "MSCHAPv2");
        METHOD_NAMES.put(43, "EAP-FAST");
        METHOD_NAMES.put(50, "EAP-AKA'");
        METHOD_NAMES.put(254, "Expanded");
        METHOD_NAMES.put(255, "Experimental");
    }

    /** One classified EAP header: code, declared length and the Type byte (-1 for Success/Failure). */
    public static final class Info {
        public final int code;
        public final int length;
        public final int type;

        private Info(int code, int length, int type) {
            this.code = code;
            this.length = length;
            this.type = type;
        }

        public String methodName() {
            return Eap.methodName(type < 0 ? null : type);
        }
    }

    private Eap() {
    }

    /** Human-readable EAP method for a Type byte, or {@code null} when absent or unassigned. */
    public static String methodName(Integer type) {
        return type == null ? null : METHOD_NAMES.get(type);
    }

    /**
     * Classifies a length-bounded EAP body, or {@code null} when it is not a well-formed EAP
     * header (short, length past the body, or a code outside 1..4).
     */
    public static Info parse(byte[] body) {
        if (body == null || body.length < 4) return null;
        int code = body[0] & 0xFF;
        if (code < REQUEST || code > FAILURE) return null;
        int length = ((body[2] & 0xFF) << 8) | (body[3] & 0xFF);
        if (length < 4 || length > body.length) return null;
        int type = (code == REQUEST || code == RESPONSE) && body.length >= 5
                ? body[4] & 0xFF : -1;
        return new Info(code, length, type);
    }
}
