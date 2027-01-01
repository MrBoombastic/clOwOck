package com.mrboombastic.buwudzik.audio;

import java.util.Arrays;

/**
 * Encoders for the other sound formats the CGD1+ firmware can play (src/decoders). Each one follows
 * the public standard and is checked against the firmware's own decoder.
 * G.722: ITU-T G.722, 64 kbit/s. SBC / mSBC: Bluetooth A2DP appendix B, mono, 8 bands.
 */
public final class RingEncoders {
    private RingEncoders() {}

    // ---------------- G.711, one byte a sample ----------------

    public static byte[] uLaw(short[] x) {
        byte[] out = new byte[x.length];
        for (int n = 0; n < x.length; n++) {
            int s = x[n], sign = 0;
            if (s < 0) { s = -s; sign = 0x80; }
            s = Math.min(s, 32635) + 132;
            int e = 7;
            for (int m = 0x4000; (s & m) == 0 && e > 0; m >>= 1) e--;
            out[n] = (byte) ~(sign | (e << 4) | ((s >> (e + 3)) & 15));
        }
        return out;
    }

    public static byte[] aLaw(short[] x) {
        byte[] out = new byte[x.length];
        for (int n = 0; n < x.length; n++) {
            int s = x[n] >> 3, mask = 0xD5;
            if (s < 0) { mask = 0x55; s = -s - 1; }
            int e = 0;
            while (e < 7 && s > (0x20 << e) - 1) e++;
            int v = e == 0 ? s >> 1 : (e << 4) | ((s >> e) & 15);
            out[n] = (byte) (v ^ mask);
        }
        return out;
    }

    // ---------------- G.722, one byte for two samples ----------------

    private static final int[] WL = {-60, -30, 58, 172, 334, 538, 1198, 3042};
    private static final int[] RL42 = {0, 7, 6, 5, 4, 3, 2, 1, 7, 6, 5, 4, 3, 2, 1, 0};
    private static final int[] ILB = {2048, 2093, 2139, 2186, 2233, 2282, 2332, 2383, 2435, 2489, 2543, 2599, 2656, 2714,
        2774, 2834, 2896, 2960, 3025, 3091, 3158, 3228, 3298, 3371, 3444, 3520, 3597, 3676, 3756, 3838, 3922, 4008};
    private static final int[] WH = {0, -214, 798};
    private static final int[] RH2 = {2, 1, 2, 1};
    private static final int[] QM2 = {-7408, -1616, 7408, 1616};
    private static final int[] QM4 = {0, -20456, -12896, -8968, -6288, -4240, -2584, -1200, 20456, 12896, 8968, 6288, 4240, 2584, 1200, 0};
    private static final int[] QM6 = {-136, -136, -136, -136, -24808, -21904, -19008, -16704, -14984, -13512, -12280, -11192,
        -10232, -9360, -8576, -7856, -7192, -6576, -6000, -5456, -4944, -4464, -4008, -3576, -3168, -2776, -2400, -2032,
        -1688, -1360, -1040, -728, 24808, 21904, 19008, 16704, 14984, 13512, 12280, 11192, 10232, 9360, 8576, 7856,
        7192, 6576, 6000, 5456, 4944, 4464, 4008, 3576, 3168, 2776, 2400, 2032, 1688, 1360, 1040, 728, 432, 136, -432, -136};
    private static final int[] QMF = {3, -11, 12, 32, -210, 951, 3876, -805, 362, -156, 53, -11};

    private static int sat(int v) { return v > 32767 ? 32767 : v < -32768 ? -32768 : v; }

    /** One band's predictor, step for step as in the decoder. */
    private static final class Band {
        int s, sz, nb, det;
        final int[] r = new int[3], a = new int[3], p = new int[3], d = new int[7], b = new int[7];

        void update(int dq) {
            int[] ap = new int[3], bp = new int[7];
            d[0] = dq; r[0] = sat(s + dq); p[0] = sat(sz + dq);
            int s0 = p[0] >> 15, s1 = p[1] >> 15, s2 = p[2] >> 15;
            int w1 = sat(a[1] * 4), w2 = Math.min(s0 == s1 ? -w1 : w1, 32767);
            int w3 = (s0 == s2 ? 128 : -128) + (w2 >> 7) + ((a[2] * 32512) >> 15);
            ap[2] = Math.max(-12288, Math.min(12288, w3));
            ap[1] = sat((s0 == s1 ? 192 : -192) + ((a[1] * 32640) >> 15));
            w3 = sat(15360 - ap[2]);
            ap[1] = Math.max(-w3, Math.min(w3, ap[1]));
            w1 = dq == 0 ? 0 : 128;
            for (int i = 1; i < 7; i++) bp[i] = sat(((d[i] >> 15) == (dq >> 15) ? w1 : -w1) + ((b[i] * 32640) >> 15));
            for (int i = 6; i > 0; i--) { d[i] = d[i - 1]; b[i] = bp[i]; }
            for (int i = 2; i > 0; i--) { r[i] = r[i - 1]; p[i] = p[i - 1]; a[i] = ap[i]; }
            int sp = sat(((a[1] * sat(r[1] * 2)) >> 15) + ((a[2] * sat(r[2] * 2)) >> 15));
            sz = 0;
            for (int i = 6; i > 0; i--) sz += (b[i] * sat(d[i] * 2)) >> 15;
            sz = sat(sz);
            s = sat(sp + sz);
        }

        void step(int add, int max, int base) {
            nb = Math.max(0, Math.min(max, ((nb * 127) >> 7) + add));
            int sh = base - (nb >> 11), v = ILB[(nb >> 6) & 31];
            det = (sh < 0 ? v << -sh : v >> sh) << 2;
        }
    }

    public static byte[] g722(short[] x) {
        byte[] out = new byte[x.length / 2];
        int[] h = new int[24];
        Band lo = new Band(), hi = new Band();
        lo.det = 32; hi.det = 8;
        for (int n = 0; n < out.length; n++) {
            System.arraycopy(h, 2, h, 0, 22);
            h[22] = x[2 * n]; h[23] = x[2 * n + 1];
            int odd = 0, even = 0;
            for (int i = 0; i < 12; i++) { odd += h[2 * i] * QMF[i]; even += h[2 * i + 1] * QMF[11 - i]; }
            int low = (even + odd) >> 14, high = (even - odd) >> 14;
            // the step whose decoded value comes nearest
            int code = 4, best = Integer.MAX_VALUE;
            for (int i = 4; i < 64; i++) {
                int e = Math.abs(low - Math.max(-16384, Math.min(16383, lo.s + ((lo.det * QM6[i]) >> 15))));
                if (e < best) { best = e; code = i; }
            }
            int c4 = code >> 2, dl = (lo.det * QM4[c4]) >> 15;
            lo.step(WL[RL42[c4]], 18432, 8);
            lo.update(dl);
            int ch = 0; best = Integer.MAX_VALUE;
            for (int i = 0; i < 4; i++) {
                int e = Math.abs(high - (hi.s + ((hi.det * QM2[i]) >> 15)));
                if (e < best) { best = e; ch = i; }
            }
            int dh = (hi.det * QM2[ch]) >> 15;
            hi.step(WH[RH2[ch]], 22528, 10);
            hi.update(dh);
            out[n] = (byte) (ch << 6 | code);
        }
        return out;
    }

    /** The sound back from {@link #g722}, for listening on the phone; the same steps as the clock's decoder. */
    public static short[] fromG722(byte[] d) {
        short[] out = new short[d.length * 2];
        int[] h = new int[24];
        Band lo = new Band(), hi = new Band();
        lo.det = 32; hi.det = 8;
        for (int n = 0; n < d.length; n++) {
            int code = d[n] & 63, ch = (d[n] & 0xff) >> 6, c4 = code >> 2;
            int low = Math.max(-16384, Math.min(16383, lo.s + ((lo.det * QM6[code]) >> 15)));
            int dl = (lo.det * QM4[c4]) >> 15;
            lo.step(WL[RL42[c4]], 18432, 8);
            lo.update(dl);
            int dh = (hi.det * QM2[ch]) >> 15;
            int high = Math.max(-16384, Math.min(16383, hi.s + dh));
            hi.step(WH[RH2[ch]], 22528, 10);
            hi.update(dh);
            System.arraycopy(h, 2, h, 0, 22);
            h[22] = low + high; h[23] = low - high;
            int a = 0, b = 0;
            for (int i = 0; i < 12; i++) { b += h[2 * i] * QMF[i]; a += h[2 * i + 1] * QMF[11 - i]; }
            out[2 * n] = (short) sat(a >> 11); out[2 * n + 1] = (short) sat(b >> 11);
        }
        return out;
    }

    // ---------------- SBC family, 16 kHz ----------------

    /** First half of the standard's 80 filter values; the rest mirrors it. */
    private static final double[] HALF = {0, 1.56575398E-04, 3.43256425E-04, 5.54620202E-04, 8.23919506E-04, 1.13992507E-03,
        1.47640169E-03, 1.78371725E-03, 2.01182542E-03, 2.10371989E-03, 1.99454554E-03, 1.61656283E-03, 9.02154502E-04,
        -1.78805361E-04, -1.64973098E-03, -3.49717454E-03, 5.65949473E-03, 8.02941163E-03, 1.04584443E-02, 1.27472335E-02,
        1.46525263E-02, 1.59045603E-02, 1.62208471E-02, 1.53184106E-02, 1.29371806E-02, 8.85757540E-03, 2.92408442E-03,
        -4.91578024E-03, -1.46404076E-02, -2.61098752E-02, -3.90751381E-02, -5.31873032E-02, 6.79989431E-02, 8.29847578E-02,
        9.75753918E-02, 1.11196689E-01, 1.23264548E-01, 1.33264415E-01, 1.40753505E-01, 1.45389847E-01, 1.46955068E-01};
    private static final int[] LOUD = {-2, 0, 0, 0, 0, 0, 0, 1};

    private static int[] allocate(int[] scale, int pool, boolean snr) {
        int[] need = new int[8], bits = new int[8];
        int max = 0, count = 0, next = 0;
        for (int b = 0; b < 8; b++) {
            int v = scale[b] - LOUD[b];
            need[b] = snr ? scale[b] : scale[b] == 0 ? -5 : v > 0 ? v / 2 : v;
            max = Math.max(max, need[b]);
        }
        int slice = max + 1;
        do {
            slice--; count += next; next = 0;
            for (int b = 0; b < 8; b++) {
                if (need[b] > slice + 1 && need[b] < slice + 16) next++;
                else if (need[b] == slice + 1) next += 2;
            }
        } while (count + next < pool);
        if (count + next == pool) { count += next; slice--; }
        for (int b = 0; b < 8; b++) bits[b] = need[b] < slice + 2 ? 0 : Math.min(16, need[b] - slice);
        for (int b = 0; count < pool && b < 8; b++) {
            if (bits[b] >= 2 && bits[b] < 16) { bits[b]++; count++; }
            else if (need[b] == slice + 1 && pool > count + 1) { bits[b] = 2; count += 2; }
        }
        for (int b = 0; count < pool && b < 8; b++) if (bits[b] < 16) { bits[b]++; count++; }
        return bits;
    }

    /**
     * kind 0 = SBC (16 blocks, any pool), 1 = mSBC, 2 = Telink's 20-byte frames without the header.
     * bands = how many of the 8 bands (1 kHz each) are sent: with few bits the high ones only switched on
     * and off (watery sound, clock recording 2026-12-29) and took the bits from the low ones.
     * snr = bits go by loudness alone, steadier at low rates.
     */
    private static byte[] subband(short[] x, int kind, int pool, int bands, boolean snr) {
        int blocks = kind == 0 ? 16 : kind == 1 ? 15 : 10;
        if (kind == 1) pool = 26; else if (kind == 2) pool = 12;
        int len = 8 + (blocks * pool + 7) / 8, skip = kind == 2 ? 3 : 0;
        int frames = x.length / (blocks * 8);
        byte[] out = new byte[frames * (len - skip)];
        double[][] cos = new double[8][16];
        for (int b = 0; b < 8; b++) for (int i = 0; i < 16; i++) cos[b][i] = Math.cos((b + 0.5) * (i - 4) * Math.PI / 8);
        double[] c = new double[80];
        for (int i = 0; i < 80; i++) c[i] = i <= 40 ? HALF[i] : (i % 16 == 0 ? -HALF[80 - i] : HALF[80 - i]);
        double[] h = new double[80], y = new double[16];
        double[][] s = new double[blocks][8];
        byte[] f = new byte[len];
        int at = 0, o = 0;
        for (int n = 0; n < frames; n++) {
            int[] scale = new int[8];
            for (int k = 0; k < blocks; k++) {
                System.arraycopy(h, 0, h, 8, 72);
                for (int i = 7; i >= 0; i--) h[i] = x[at++];
                for (int i = 0; i < 16; i++) { double v = 0; for (int t = i; t < 80; t += 16) v += c[t] * h[t]; y[i] = v; }
                for (int b = 0; b < 8; b++) {
                    double v = 0;
                    if (b < bands) for (int i = 0; i < 16; i++) v += cos[b][i] * y[i];
                    s[k][b] = v;
                    while (scale[b] < 15 && Math.abs(v) >= (2 << scale[b])) scale[b]++;
                }
            }
            int[] bits = allocate(scale, pool, snr);
            Arrays.fill(f, (byte) 0);
            if (kind == 1) f[0] = (byte) 0xad;
            else { f[0] = (byte) 0x9c; f[1] = (byte) (kind == 0 ? (snr ? 0x33 : 0x31) : 0x11); f[2] = (byte) pool; }
            for (int b = 0; b < 8; b++) f[4 + b / 2] |= (byte) (scale[b] << ((b & 1) == 0 ? 4 : 0));
            int bit = 64;
            for (int k = 0; k < blocks; k++) for (int b = 0; b < 8; b++) {
                if (bits[b] == 0) continue;
                int levels = (1 << bits[b]) - 1;
                int v = (int) Math.floor((s[k][b] / (2 << scale[b]) + 1) * levels / 2);
                v = Math.max(0, Math.min(levels - 1, v));
                for (int i = bits[b] - 1; i >= 0; i--, bit++) if ((v >> i & 1) != 0) f[bit >> 3] |= (byte) (128 >> (bit & 7));
            }
            int crc = 15;
            for (int i = 0; i < 6; i++) {
                int v = f[i < 2 ? i + 1 : i + 2] & 255;
                for (int k = 0; k < 8; k++, v <<= 1) crc = ((crc ^ v) & 128) != 0 ? (crc << 1 ^ 0x1d) & 255 : crc << 1 & 255;
            }
            f[3] = (byte) crc;
            System.arraycopy(f, skip, out, o, len - skip);
            o += len - skip;
        }
        return out;
    }

    public static byte[] sbc(short[] x, int pool, int bands) { return subband(x, 0, pool, bands, bands < 8); }
    public static byte[] mSbc(short[] x) { return subband(x, 1, 0, 8, false); }
    public static byte[] telinkSbc(short[] x) { return subband(x, 2, 0, 4, false); }
}
