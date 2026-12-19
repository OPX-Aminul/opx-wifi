package com.opx.oss.engine;

import com.opx.oss.engine.capture.Hc22000;
import com.opx.oss.engine.crypto.Cmac;
import com.opx.oss.engine.crypto.Crc32;
import com.opx.oss.engine.crypto.Md5;
import com.opx.oss.engine.crypto.Hmac;
import com.opx.oss.engine.crypto.Pbkdf2;
import com.opx.oss.engine.crypto.Rc4;
import com.opx.oss.engine.crypto.Sha1;
import com.opx.oss.engine.crypto.Sha256;
import com.opx.oss.engine.crypto.WpaKeys;
import com.opx.oss.engine.attacks.DecloakCampaign;
import com.opx.oss.engine.crack.CpuCracker;
import com.opx.oss.engine.crack.PixieDust;
import com.opx.oss.engine.crack.Prng;
import com.opx.oss.engine.crack.Rules;
import com.opx.oss.engine.crack.WpsPins;
import com.opx.oss.engine.dot11.Eap;
import com.opx.oss.engine.dot11.Frame;
import com.opx.oss.engine.dot11.Ie;
import com.opx.oss.engine.dot11.Pmf;
import com.opx.oss.engine.dot11.Sae;
import com.opx.oss.engine.crypto.Aes;
import com.opx.oss.engine.dot11.wsc.WscCrypto;
import com.opx.oss.engine.dot11.wsc.WscMessage;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Known-answer checks for the primitives, run once when the engine starts. A wrong hash or key
 * derivation would otherwise only surface as "the handshake does not crack", which looks like a
 * bad capture instead of a bug here.
 */
public final class SelfCheck {

    private SelfCheck() {
    }

    /** {@code null} when every vector matches, else one line per failure. */
    public static String run() {
        List<String> failures = new ArrayList<>();
        expect(failures, "sha1", "a9993e364706816aba3e25717850c26c9cd0d89d",
                hex(Sha1.digest(bytes("abc"))));
        expect(failures, "sha256", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                hex(Sha256.digest(bytes("abc"))));
        expect(failures, "hmac-sha1", "de7c9b85b8b78aa6bc8a7a36f70a90701c9db4d9",
                hex(Hmac.hmacSha1(bytes("key"), bytes("The quick brown fox jumps over the lazy dog"))));
        expect(failures, "md5", "900150983cd24fb0d6963f7d28e17f72",
                hex(Md5.digest(bytes("abc"))));
        expect(failures, "hmac-md5", "750c783e6ab0b503eaa86e310a5db738",
                hex(Hmac.hmac(Hmac.MD5, bytes("Jefe"), bytes("what do ya want for nothing?"))));
        expect(failures, "aes-cmac-empty", "bb1d6929e95937287fa37d129b756746",
                hex(Cmac.cmac(hexBytes("2b7e151628aed2a6abf7158809cf4f3c"), new byte[0])));
        expect(failures, "aes-cmac-block", "070a16b46b4d4144f79bdd9dd04a287c",
                hex(Cmac.cmac(hexBytes("2b7e151628aed2a6abf7158809cf4f3c"),
                        hexBytes("6bc1bee22e409f96e93d7e117393172a"))));
        expect(failures, "pbkdf2", "0c60c80f961f0e71f3a9b524af6012062fe037a6",
                hex(Pbkdf2.hmacSha1(bytes("password"), bytes("salt"), 1, 20)));
        expect(failures, "crc32", "cbf43926",
                String.format("%08x", Crc32.of(bytes("123456789"), 0, 9)));
        expect(failures, "rc4", "bbf316e8d940af0ad3",
                hex(new Rc4(bytes("Key")).process(bytes("Plaintext"))));
        // IEEE 802.11i passphrase vector: "password" over SSID "IEEE".
        expect(failures, "pmk", "f42c6fc52df0ebef9ebb4b90b38a5f902e83fe1b135a70e23aed762e9710a12e",
                hex(WpaKeys.pmk("password", bytes("IEEE"))));
        expect(failures, "hc22000-pmkid",
                "WPA*01*000102030405060708090a0b0c0d0e0f*001122334455*66778899aabb*49454545***",
                Hc22000.pmkid("IEEE", new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15},
                        new byte[]{0x00, 0x11, 0x22, 0x33, 0x44, 0x55},
                        new byte[]{0x66, 0x77, (byte) 0x88, (byte) 0x99, (byte) 0xAA, (byte) 0xBB},
                        false));
        // PMKID over the same passphrase: HMAC-SHA1-128(PMK, "PMK Name" || AP || STA).
        expect(failures, "pmkid", "88787e90d6da43df43aff21fca3a3df6",
                hex(WpaKeys.pmkid(WpaKeys.pmk("opx-selfcheck", bytes("OPX-SelfCheck")),
                        new byte[]{2, 0, 0, 0, 0, 1}, new byte[]{2, 0, 0, 0, 0, 2})));
        // FIPS-197 appendix C.1, and the WSC key derivation over an all-zero key.
        expect(failures, "aes-128", "69c4e0d86a7b0430d8cdb78070b4c55a",
                hex(new Aes(hexBytes("000102030405060708090a0b0c0d0e0f"))
                        .encryptBlock(hexBytes("00112233445566778899aabbccddeeff"))));
        expect(failures, "wsc-kdf", "20663a1741066b78ab3c8f2c48e8f3c007dd01f2da46e908490389b2f648cb02",
                hex(WscCrypto.copy(WscCrypto.kdf(new byte[32], 80), 0, 32)));
        expect(failures, "wsc-dh", "3803188372c4464b68b267a41431e7583ba86108b53901bb77b1f5992f2f99c3",
                hex(WscCrypto.copy(WscCrypto.toFixed(
                        WscCrypto.DH_PRIME.valueOf(2).pow(12345).mod(WscCrypto.DH_PRIME), 192), 0, 32)));
        // 1234567 -> 12345670 is the classic default PIN, so this prefix's checksum is 0.
        expect(failures, "wps-pin-checksum", "0",
                Integer.toString(WscCrypto.pinChecksum(1234567)));
        expect(failures, "wps-pin-spec", "12345670", WpsPins.finalize(1234567));
        WscMessage m1 = WscMessage.m1(new byte[6], new byte[192], new byte[16], 0x0008);
        expect(failures, "wsc-roundtrip", m1.ids().toString(),
                WscMessage.parse(m1.body()).ids().toString());
        m1.authenticate(new byte[32], new byte[]{1});
        expect(failures, "wsc-authenticator", "true",
                Boolean.toString(m1.authentic(new byte[32], new byte[]{1})));
        expect(failures, "rule-append", "Pass1", Rules.apply("Pass", "$1"));
        expect(failures, "rule-lower", "pass", Rules.apply("Pass", "l"));
        expect(failures, "rule-capitalise", "Pass", Rules.apply("PASS", "c"));
        expect(failures, "csa-element", "2503010603", hex(Ie.csa(6, 3)));
        expect(failures, "mask-count", "260",
                Long.toString(CpuCracker.count("?d?l")));
        expect(failures, "mask-first", "0a", CpuCracker.expand("?d?l").next());
        // FT-PSK derivation over the IEEE vector PMK (reference wpa.py values).
        byte[] ftPmk = WpaKeys.pmk("password", bytes("IEEE"));
        byte[][] ftR0 = WpaKeys.ftPmkR0(ftPmk, bytes("IEEE"), hexBytes("0001"),
                hexBytes("001122334455"), hexBytes("020000000002"));
        expect(failures, "ft-pmk-r0", "b2ba0b082ebba7cd3edcdd543ca0622646139be246ad475118402880c203754b",
                hex(ftR0[0]));
        expect(failures, "ft-pmkr0name", "f66e357307bfb269d340cec01329e6ff", hex(ftR0[1]));
        byte[] ftR1 = WpaKeys.ftPmkR1(ftR0[0], hexBytes("66778899aabb"), hexBytes("020000000002"));
        expect(failures, "ft-pmk-r1", "8f5eb68531866de3eda782b7e46b2e3062a8104f360037401f5a1df3f1056136",
                hex(ftR1));
        expect(failures, "ft-pmkr1name", "2259485b7ad904b7d7cfa7e22a0b061b",
                hex(WpaKeys.ftPmkR1Name(ftR0[1], hexBytes("66778899aabb"),
                        hexBytes("020000000002"))));
        byte[] snonceRange = new byte[32];
        byte[] anonceRange = new byte[32];
        for (int i = 0; i < 32; i++) {
            snonceRange[i] = (byte) i;
            anonceRange[i] = (byte) (32 + i);
        }
        expect(failures, "ft-kck", "9a23b216fffa677022c5f499c12ac2d6",
                hex(WpaKeys.ftPtk(ftR1, snonceRange, anonceRange,
                        hexBytes("020000000001"), hexBytes("020000000002"), 16)));
        // glibc TYPE_3 nonce and Ralink LFSR recovery (reference prng.py values).
        expect(failures, "glibc-nonce", "10b7f5272556150a03e5978e30f77714",
                hex(Prng.glibcNonce(1700000000L)));
        byte[] ralinkNonce = Prng.ralinkForwardStream(0x12345678, 16);
        expect(failures, "ralink-stream", "12d0569430fd13d35752ab38c5454bce", hex(ralinkNonce));
        byte[][][] ralinkPairs = Prng.ralinkRecoverPairs(ralinkNonce);
        expect(failures, "ralink-recover", "42d45ffa090dbc265fae119c7361586f",
                ralinkPairs == null ? "null" : hex(ralinkPairs[0][0]));
        // PixieDust null-secret recovery of PIN 12345670 (reference bundle hashes).
        byte[] pixieAuthKey = new byte[32];
        byte[] pixiePke = new byte[192];
        byte[] pixiePkr = new byte[192];
        byte[] pixieNonce = new byte[16];
        for (int i = 0; i < 32; i++) pixieAuthKey[i] = (byte) i;
        for (int i = 0; i < 192; i++) {
            pixiePke[i] = (byte) (i % 251);
            pixiePkr[i] = (byte) (255 - (i % 251));
        }
        for (int i = 0; i < 16; i++) pixieNonce[i] = (byte) (16 + i);
        PixieDust.Result pixie = PixieDust.recover(pixiePke, pixiePkr,
                hexBytes("d5ec8b3aef50e5453799849808de46e2ca25ea512abeff7fcf6d351d275a16b3"),
                hexBytes("d5be0131c42433c2821886837abe725c37e75b59057b78b8e3416b3eeaba48f6"),
                pixieNonce, pixieAuthKey, 0, 0);
        expect(failures, "pixie-null", "12345670", pixie.pin == null ? "null" : pixie.pin);
        // BTM request frame bytes (reference builder vector for channel 6).
        expect(failures, "btm-frame",
                "d000000002000000000202000000000102000000000100000a0701070000ff3410aabbccddeeff030000005106070301ff",
                hex(Frame.btmRequest(hexBytes("020000000002"), hexBytes("020000000001"),
                        hexBytes("aabbccddeeff"), 6, 1,
                        Frame.BTM_PREFERRED_CANDIDATE_LIST | Frame.BTM_ABRIDGED
                                | Frame.BTM_DISASSOC_IMMINENT)));
        expect(failures, "pmf-invalid", "invalid",
                Pmf.fromCapabilities(false, true).label);
        Eap.Info eapInfo = Eap.parse(new byte[]{2, 0, 0, 5, 1});
        expect(failures, "eap-identity", "Identity",
                eapInfo == null ? "null" : eapInfo.methodName());
        expect(failures, "eap-malformed", "null",
                Boolean.toString(Eap.parse(new byte[]{9, 0, 0, 4}) == null));
        // SAE Commit build/parse round-trip.
        byte[] saeScalar = new byte[32];
        byte[] saeX = new byte[32];
        byte[] saeY = new byte[32];
        for (int i = 0; i < 32; i++) {
            saeScalar[i] = (byte) (i + 1);
            saeX[i] = (byte) (i + 2);
            saeY[i] = (byte) (i + 3);
        }
        Sae.Commit commit = Sae.parseCommit(Sae.buildCommit(hexBytes("020000000002"),
                hexBytes("020000000001"), Sae.HUNT_AND_PECK, saeScalar, saeX, saeY, null));
        expect(failures, "sae-roundtrip", hex(saeX),
                commit == null ? "null" : hex(commit.elementX));
        expect(failures, "decloak-strip", "MyAP", DecloakCampaign.stripSuffix("MyAP-5G"));
        expect(failures, "decloak-candidates", "true", Boolean.toString(
                DecloakCampaign.candidatesFromSibling("MyAP-5G").contains("MyAP-Guest")));
        return failures.isEmpty() ? null : String.join("; ", failures);
    }

    private static void expect(List<String> failures, String name, String wanted, String actual) {
        if (!wanted.equals(actual)) failures.add(name + " wanted " + wanted + " got " + actual);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] hexBytes(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String hex(byte[] data) {
        StringBuilder text = new StringBuilder(data.length * 2);
        for (byte value : data) text.append(String.format("%02x", value & 0xFF));
        return text.toString();
    }
}
