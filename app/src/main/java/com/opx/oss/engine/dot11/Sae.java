package com.opx.oss.engine.dot11;

/**
 * SAE Authentication frames (802.11-2020 9.4.1.x / 12.4.7.4): the group-19 Commit.
 * Frame parse/build only; the P-256 password-element derivation stays with the Python
 * backend (it is the long, low-margin part of SAE and needs on-air exchange to matter).
 */
public final class Sae {

    public static final int AUTH_SAE = 3;
    public static final int AUTH_TR_SEQ_SAE_COMMIT = 1;
    public static final int STATUS_ANTI_CLOGGING_TOKEN_REQUIRED = 76;
    public static final int STATUS_FINITE_CYCLIC_GROUP_UNSUPPORTED = 77;
    public static final int GROUP_P256 = 19;

    /** Hunting-and-pecking PWE derivation status. */
    public static final int HUNT_AND_PECK = 0;
    /** Hash-to-element PWE derivation status. */
    public static final int HASH_TO_ELEMENT = 126;

    private static final int FIELDS_OFFSET = 30;
    private static final int ELEMENT_ID_EXTENSION = 255;
    private static final int EXTENSION_ID_ANTI_CLOGGING_TOKEN = 93;

    /** One parsed group-19 Commit: addresses, PWE method and the scalar/element triple. */
    public static final class Commit {
        public final byte[] sender;
        public final byte[] receiver;
        public final int method;
        public final int group;
        public final byte[] scalar;
        public final byte[] elementX;
        public final byte[] elementY;

        private Commit(byte[] sender, byte[] receiver, int method, int group,
                       byte[] scalar, byte[] elementX, byte[] elementY) {
            this.sender = sender;
            this.receiver = receiver;
            this.method = method;
            this.group = group;
            this.scalar = scalar;
            this.elementX = elementX;
            this.elementY = elementY;
        }
    }

    private Sae() {
    }

    /**
     * The group-19 Commit in an Authentication frame, or {@code null} when the frame is not
     * one (other algorithm/sequence, a status that is neither PWE method, or another group).
     */
    public static Commit parseCommit(byte[] raw) {
        if (raw == null || raw.length < FIELDS_OFFSET + 2 + 3 * 32) return null;
        if (le16(raw, 24) != AUTH_SAE || le16(raw, 26) != AUTH_TR_SEQ_SAE_COMMIT) return null;
        int status = le16(raw, 28);
        if (status != HUNT_AND_PECK && status != HASH_TO_ELEMENT) return null;
        int group = le16(raw, FIELDS_OFFSET);
        if (group != GROUP_P256) return null;
        int start = FIELDS_OFFSET + 2;
        byte[] sender = slice(raw, 10, 6);
        byte[] receiver = slice(raw, 4, 6);
        return new Commit(sender, receiver, status, group,
                slice(raw, start, 32), slice(raw, start + 32, 32), slice(raw, start + 64, 32));
    }

    /**
     * Builds a Commit addressed to the AP, so addr3 is the receiver. An H2E token trails in
     * an extension container; a hunting-and-pecking token sits before the scalar.
     */
    public static byte[] buildCommit(byte[] sender, byte[] receiver, int method,
                                     byte[] scalar, byte[] elementX, byte[] elementY,
                                     byte[] token) {
        byte[] header = Mac.header(Frame.fc0(Frame.TYPE_MGMT, Frame.SUBTYPE_AUTH), 0,
                receiver, sender, receiver);
        byte[] fields = new byte[8];
        putLe16(fields, 0, AUTH_SAE);
        putLe16(fields, 2, AUTH_TR_SEQ_SAE_COMMIT);
        putLe16(fields, 4, method);
        putLe16(fields, 6, GROUP_P256);
        byte[] triple = Mac.concat(scalar, elementX, elementY);
        if (token == null || token.length == 0) {
            return Mac.concat(header, fields, triple);
        }
        if (method == HASH_TO_ELEMENT) {
            byte[] container = new byte[token.length + 3];
            container[0] = (byte) ELEMENT_ID_EXTENSION;
            container[1] = (byte) (token.length + 1);
            container[2] = (byte) EXTENSION_ID_ANTI_CLOGGING_TOKEN;
            System.arraycopy(token, 0, container, 3, token.length);
            return Mac.concat(header, fields, triple, container);
        }
        return Mac.concat(header, fields, token, triple);
    }

    /** The token an AP asks for with status 76, bare or in its container element. */
    public static byte[] antiCloggingToken(byte[] raw) {
        if (raw == null || raw.length < FIELDS_OFFSET + 2) return new byte[0];
        if (le16(raw, 28) != STATUS_ANTI_CLOGGING_TOKEN_REQUIRED) return new byte[0];
        int from = FIELDS_OFFSET + 2;
        int length = raw.length - from;
        if (length > 3 && (raw[from] & 0xFF) == ELEMENT_ID_EXTENSION) {
            if ((raw[from + 2] & 0xFF) != EXTENSION_ID_ANTI_CLOGGING_TOKEN) return new byte[0];
            int tokenLength = (raw[from + 1] & 0xFF) - 1;
            if (tokenLength < 0 || 3 + tokenLength > length) return new byte[0];
            return slice(raw, from + 3, tokenLength);
        }
        return slice(raw, from, length);
    }

    private static int le16(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static void putLe16(byte[] data, int offset, int value) {
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
    }

    private static byte[] slice(byte[] data, int offset, int length) {
        byte[] out = new byte[length];
        System.arraycopy(data, offset, out, 0, length);
        return out;
    }
}
