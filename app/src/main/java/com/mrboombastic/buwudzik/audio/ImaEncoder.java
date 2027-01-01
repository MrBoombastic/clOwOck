package com.mrboombastic.buwudzik.audio;

/**
 * IMA ADPCM encoder for the CGD1+ firmware decoder (decoders/libadpcm.c, CherryAVP method).
 * Mirrors that decoder exactly, including its "legacy" step formula
 * diff = ((2 * (code & 7) + 1) * step) >> 3, start state predictor 0 / index 0, low nibble first.
 * For each sample all 8 magnitudes are tried and the one whose decoded value is nearest wins,
 * so the encoder tracks the clock's decoder bit for bit.
 */
public final class ImaEncoder {
    private static final int[] INDEX = {-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8};
    private static final int[] STEP = {
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
        724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};

    private ImaEncoder() {}

    /** Decoder step, exactly as the clock does it. Returns the new predictor; index via out[0]. */
    static int decode(int predictor, int index, int code, int[] newIndex) {
        int step = STEP[index];
        int diff = ((2 * (code & 7) + 1) * step) >> 3;
        int p = (code & 8) != 0 ? predictor - diff : predictor + diff;
        if (p > 32767) p = 32767; else if (p < -32768) p = -32768;
        int i = index + INDEX[code & 15];
        if (i < 0) i = 0; else if (i > 88) i = 88;
        newIndex[0] = i;
        return p;
    }

    public static byte[] encode(short[] samples) {
        byte[] out = new byte[(samples.length + 1) / 2];
        int predictor = 0, index = 0;
        int[] ni = new int[1];
        for (int n = 0; n < samples.length; n++) {
            int target = samples[n];
            int best = 0; long bestErr = Long.MAX_VALUE; int bestP = 0, bestI = 0;
            int sign = target < predictor ? 8 : 0;
            for (int m = 0; m < 8; m++) {
                int code = sign | m;
                int p = decode(predictor, index, code, ni);
                long e = Math.abs((long) target - p);
                if (e < bestErr) { bestErr = e; best = code; bestP = p; bestI = ni[0]; }
            }
            predictor = bestP; index = bestI;
            if ((n & 1) == 0) out[n >> 1] = (byte) best;
            else out[n >> 1] = (byte) ((out[n >> 1] & 0x0f) | (best << 4));
        }
        return out;
    }
}
