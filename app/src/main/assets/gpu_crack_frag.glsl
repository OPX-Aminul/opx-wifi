#version 300 es
// OPX WiFi GPU cracker: PBKDF2-HMAC-SHA1 (4096 rounds, 32-byte output) in one fragment.
//
// One fragment (pixel) per candidate passphrase. uPass holds the candidates, one row per
// candidate: 16 texels of RGBA8 = the 64-byte zero-padded HMAC key block (passphrase bytes).
// The PMK is written as 8 big-endian 32-bit words split into 16-bit halves across four
// RGBA32F draw buffers: out0 = (lo p0, hi p0, lo p1, hi p1), out1 = p2..p3, out2 = p4..p5,
// out3 = p6..p7. uBlk1/uBlk2 are the two padded SHA-1 blocks holding (SSID || INT(i)) with the
// 64-byte HMAC key block already accounted for in their length field.
// One SHA-1 compression: state (h, h4) over the 64-byte message block m0..m3.
// PBKDF2's T_i XORed over 4096 HMAC-SHA1 rounds. ip/op are the states after the ipad/opad
// key blocks; b0..b3 is the padded SHA-1 block of (SSID || INT(i)). A 20-byte U followed by
// padding fills words 0..4, 0x80000000 at word 5 and the bit length (64+20)*8 = 672 at word 15.
precision highp float;
precision highp int;

uniform highp usampler2D uPass;
uniform uvec4 uBlk1[4];
uniform uvec4 uBlk2[4];

layout(location = 0) out vec4 out0;
layout(location = 1) out vec4 out1;
layout(location = 2) out vec4 out2;
layout(location = 3) out vec4 out3;

uint rol(uint x, uint n) {
    return (x << n) | (x >> (32u - n));
}

void sha1(inout uvec4 h, inout uint h4, uvec4 m0, uvec4 m1, uvec4 m2, uvec4 m3) {
    uint w[16];
    w[0] = m0.x; w[1] = m0.y; w[2] = m0.z; w[3] = m0.w;
    w[4] = m1.x; w[5] = m1.y; w[6] = m1.z; w[7] = m1.w;
    w[8] = m2.x; w[9] = m2.y; w[10] = m2.z; w[11] = m2.w;
    w[12] = m3.x; w[13] = m3.y; w[14] = m3.z; w[15] = m3.w;

    uint a = h.x, b = h.y, c = h.z, d = h.w, e = h4;
    for (int i = 0; i < 80; i++) {
        uint wi;
        if (i < 16) {
            wi = w[i];
        } else {
            wi = rol(w[(i + 13) & 15] ^ w[(i + 8) & 15] ^ w[(i + 2) & 15] ^ w[i & 15], 1u);
            w[i & 15] = wi;
        }
        uint f, k;
        if (i < 20) {
            f = (b & c) | ((~b) & d);
            k = 0x5A827999u;
        } else if (i < 40) {
            f = b ^ c ^ d;
            k = 0x6ED9EBA1u;
        } else if (i < 60) {
            f = (b & c) | (b & d) | (c & d);
            k = 0x8F1BBCDCu;
        } else {
            f = b ^ c ^ d;
            k = 0xCA62C1D6u;
        }
        uint t = rol(a, 5u) + f + e + k + wi;
        e = d; d = c; c = rol(b, 30u); b = a; a = t;
    }
    h += uvec4(a, b, c, d);
    h4 += e;
}

void pbkdf2_block(uvec4 ip, uint ip4, uvec4 op, uint op4,
                  uvec4 b0, uvec4 b1, uvec4 b2, uvec4 b3,
                  out uint t0, out uint t1, out uint t2, out uint t3, out uint t4) {
    uvec4 a = ip;
    uint a4 = ip4;
    sha1(a, a4, b0, b1, b2, b3);
    uvec4 u = op;
    uint u4 = op4;
    sha1(u, u4, a, uvec4(a4, 0x80000000u, 0u, 0u), uvec4(0u), uvec4(0u, 0u, 0u, 672u));
    t0 = u.x; t1 = u.y; t2 = u.z; t3 = u.w; t4 = u4;
    for (int it = 1; it < 4096; it++) {
        a = ip;
        a4 = ip4;
        sha1(a, a4, u, uvec4(u4, 0x80000000u, 0u, 0u), uvec4(0u), uvec4(0u, 0u, 0u, 672u));
        u = op;
        u4 = op4;
        sha1(u, u4, a, uvec4(a4, 0x80000000u, 0u, 0u), uvec4(0u), uvec4(0u, 0u, 0u, 672u));
        t0 ^= u.x; t1 ^= u.y; t2 ^= u.z; t3 ^= u.w; t4 ^= u4;
    }
}

void main() {
    int idx = int(gl_FragCoord.x);
    uint kw[16];
    for (int i = 0; i < 16; i++) {
        uvec4 b = texelFetch(uPass, ivec2(i, idx), 0);
        kw[i] = (b.x << 24) | (b.y << 16) | (b.z << 8) | b.w;
    }
    uvec4 ip0 = uvec4(kw[0], kw[1], kw[2], kw[3]) ^ uvec4(0x36363636u);
    uvec4 ip1 = uvec4(kw[4], kw[5], kw[6], kw[7]) ^ uvec4(0x36363636u);
    uvec4 ip2 = uvec4(kw[8], kw[9], kw[10], kw[11]) ^ uvec4(0x36363636u);
    uvec4 ip3 = uvec4(kw[12], kw[13], kw[14], kw[15]) ^ uvec4(0x36363636u);
    uvec4 op0 = uvec4(kw[0], kw[1], kw[2], kw[3]) ^ uvec4(0x5C5C5C5Cu);
    uvec4 op1 = uvec4(kw[4], kw[5], kw[6], kw[7]) ^ uvec4(0x5C5C5C5Cu);
    uvec4 op2 = uvec4(kw[8], kw[9], kw[10], kw[11]) ^ uvec4(0x5C5C5C5Cu);
    uvec4 op3 = uvec4(kw[12], kw[13], kw[14], kw[15]) ^ uvec4(0x5C5C5C5Cu);

    uvec4 ih = uvec4(0x67452301u, 0xEFCDAB89u, 0x98BADCFEu, 0x10325476u);
    uint ih4 = 0xC3D2E1F0u;
    sha1(ih, ih4, ip0, ip1, ip2, ip3);
    uvec4 oh = uvec4(0x67452301u, 0xEFCDAB89u, 0x98BADCFEu, 0x10325476u);
    uint oh4 = 0xC3D2E1F0u;
    sha1(oh, oh4, op0, op1, op2, op3);

    uint t0, t1, t2, t3, t4;
    pbkdf2_block(ih, ih4, oh, oh4, uBlk1[0], uBlk1[1], uBlk1[2], uBlk1[3], t0, t1, t2, t3, t4);
    uint p0 = t0, p1 = t1, p2 = t2, p3 = t3, p4 = t4;
    pbkdf2_block(ih, ih4, oh, oh4, uBlk2[0], uBlk2[1], uBlk2[2], uBlk2[3], t0, t1, t2, t3, t4);
    uint p5 = t0, p6 = t1, p7 = t2;

    out0 = vec4(float(p0 & 0xFFFFu), float(p0 >> 16), float(p1 & 0xFFFFu), float(p1 >> 16));
    out1 = vec4(float(p2 & 0xFFFFu), float(p2 >> 16), float(p3 & 0xFFFFu), float(p3 >> 16));
    out2 = vec4(float(p4 & 0xFFFFu), float(p4 >> 16), float(p5 & 0xFFFFu), float(p5 >> 16));
    out3 = vec4(float(p6 & 0xFFFFu), float(p6 >> 16), float(p7 & 0xFFFFu), float(p7 >> 16));
}
