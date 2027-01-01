/* Copyright (c) 2026, sakumisu. SPDX-License-Identifier: Apache-2.0
 * Minimal mono decoder extracted from CherryAVP, commit
 * 9829ff858aa3a3a1fb6706d598f6ca658f4b4e6a. No framework dependency. */
#include "libg722.h"
#if defined(DECODER_G722)
/* Rewritten for the clock (24 MHz): the same results bit for bit, about a third of the work.
 * Past differences are kept doubled, the filter memory is read through a moving window instead of
 * being shifted, and limits that can't be reached are left out. */
typedef struct {
	int32_t s, sz, nb, det;
	int32_t r1, r2; /* past values, doubled */
	int32_t a1, a2;
	int32_t p1, p2;
	int32_t d[7]; /* [1..6] past differences, doubled */
	int32_t b[7];
} g722_band_state_t;

typedef struct g722_state {
	g722_band_state_t band[2];
	uint32_t at;
	int32_t x[48]; /* the last 24, written twice so 24 in a row can always be read */
} g722_decoder_state_t;

typedef char decoder_state_fits[(sizeof(g722_decoder_state_t) <= 768) ? 1 : -1];
static const int16_t g722_wl[8] = {
	-60, -30, 58, 172, 334, 538, 1198, 3042
};

static const uint8_t g722_rl42[16] = {
	0, 7, 6, 5, 4, 3, 2, 1,
	7, 6, 5, 4, 3, 2, 1, 0
};

static const int16_t g722_ilb[32] = {
	2048, 2093, 2139, 2186, 2233, 2282, 2332,
	2383, 2435, 2489, 2543, 2599, 2656, 2714,
	2774, 2834, 2896, 2960, 3025, 3091, 3158,
	3228, 3298, 3371, 3444, 3520, 3597, 3676,
	3756, 3838, 3922, 4008
};

static const int16_t g722_wh[3] = {
	0, -214, 798
};

static const uint8_t g722_rh2[4] = {
	2, 1, 2, 1
};

static const int16_t g722_qm2[4] = {
	-7408, -1616, 7408, 1616
};

static const int16_t g722_qm4[16] = {
	0, -20456, -12896, -8968,
	-6288, -4240, -2584, -1200,
	20456, 12896, 8968, 6288,
	4240, 2584, 1200, 0
};


static const int16_t g722_qm6[64] = {
	-136, -136, -136, -136,
	-24808, -21904, -19008, -16704,
	-14984, -13512, -12280, -11192,
	-10232, -9360, -8576, -7856,
	-7192, -6576, -6000, -5456,
	-4944, -4464, -4008, -3576,
	-3168, -2776, -2400, -2032,
	-1688, -1360, -1040, -728,
	24808, 21904, 19008, 16704,
	14984, 13512, 12280, 11192,
	10232, 9360, 8576, 7856,
	7192, 6576, 6000, 5456,
	4944, 4464, 4008, 3576,
	3168, 2776, 2400, 2032,
	1688, 1360, 1040, 728,
	432, 136, -432, -136
};


static inline __attribute__((always_inline)) int32_t g722_sat(int32_t v)
{
	if (v != (int16_t)v)
		v = v < 0 ? -32768 : 32767;
	return v;
}

/* Quantizer scale: nb = its logarithm, det = the step for the next value. */
static void DECODER_RAM g722_step(g722_band_state_t *b, int32_t add, int32_t max, int32_t base)
{
	int32_t nb = b->nb, v, sh;
	nb = (((nb << 7) - nb) >> 7) + add;
	if (nb < 0)
		nb = 0;
	else if (nb > max)
		nb = max;
	b->nb = nb;
	v = g722_ilb[(nb >> 6) & 31];
	sh = base - (nb >> 11);
	b->det = (sh < 0 ? v << -sh : v >> sh) << 2;
}

static void DECODER_RAM g722_block4(g722_band_state_t *b, int32_t d)
{
	int32_t sz, v, w, a1, a2;
	int32_t r = g722_sat(b->s + d), p = g722_sat(b->sz + d);

	/* two poles */
	{
		int32_t m1 = (p ^ b->p1) >> 31, m2 = (p ^ b->p2) >> 31;
		a1 = b->a1;
		w = g722_sat(a1 * 4);
		w = ((w ^ ~m1) - ~m1) >> 7; /* minus for the same sign */
		if (w > 255)
			w = 255;
		v = b->a2;
		a2 = ((128 ^ m2) - m2) + w + (((v << 7) - v) >> 7);
		if (a2 > 12288)
			a2 = 12288;
		else if (a2 < -12288)
			a2 = -12288;
		a1 = ((192 ^ m1) - m1) + (((a1 << 8) - a1) >> 8);
		w = 15360 - a2;
		if (a1 > w)
			a1 = w;
		else if (a1 < -w)
			a1 = -w;
	}
	b->a1 = a1;
	b->a2 = a2;
	b->p2 = b->p1;
	b->p1 = p;

	/* six zeros */
	sz = 0;
	{
		int32_t now, before, m;
		w = d ? 128 : 0;
		b->d[0] = g722_sat(d * 2);
		now = b->d[6]; /* the one that leaves */
#define ZERO(n) \
		v = b->b[n]; \
		m = (now ^ d) >> 31; \
		v = ((v << 8) - v) >> 8; \
		v += (w ^ m) - m; /* + w for the same sign, - w for the other */ \
		b->b[n] = v; \
		before = b->d[n - 1]; \
		b->d[n] = before; \
		sz += (v * before) >> 15; \
		now = before;
		ZERO(6) ZERO(5) ZERO(4) ZERO(3) ZERO(2) ZERO(1)
#undef ZERO
	}
	b->sz = sz = g722_sat(sz);

	r = g722_sat(r * 2);
	v = ((a1 * r) >> 15) + ((a2 * b->r1) >> 15);
	b->r2 = b->r1;
	b->r1 = r;
	b->s = g722_sat(g722_sat(v) + sz);
}

static void g722_decode_init(g722_decoder_state_t *state)
{
	memset(state, 0, sizeof(*state));
	state->band[0].det = 32;
	state->band[1].det = 8;
}

static uint32_t DECODER_RAM g722_decode_samples(g722_decoder_state_t *state, int16_t *pcm,
									const uint8_t *input, uint32_t input_size)
{
	int16_t *out = pcm;
	g722_band_state_t *lo = &state->band[0], *hi = &state->band[1];
	while (input_size--) {
		int32_t code = *input++, low = code & 0x3f, high, v, d;
		v = lo->s + ((lo->det * g722_qm6[low]) >> 15);
		if (v > 16383)
			v = 16383;
		else if (v < -16384)
			v = -16384;
		d = (lo->det * g722_qm4[low >> 2]) >> 15;
		g722_step(lo, g722_wl[g722_rl42[low >> 2]], 18432, 8);
		g722_block4(lo, d);
		low = v;
		code >>= 6;
		d = (hi->det * g722_qm2[code]) >> 15;
		high = d + hi->s;
		if (high > 16383)
			high = 16383;
		else if (high < -16384)
			high = -16384;
		g722_step(hi, g722_wh[g722_rh2[code]], 22528, 10);
		g722_block4(hi, d);
		{
			unsigned at = state->at;
			int32_t *x = state->x + at;
			x[0] = x[24] = low + high;
			x[1] = x[25] = low - high;
			at += 2;
			if (at == 24)
				at = 0;
			state->at = at;
			x = state->x + at; /* oldest first */
#define T(n, c) x[n] * (c)
			v = T(0, 3) + T(2, -11) + T(4, 12) + T(6, 32) + T(8, -210) + T(10, 951)
				+ T(12, 3876) + T(14, -805) + T(16, 362) + T(18, -156) + T(20, 53) + T(22, -11);
			d = T(1, -11) + T(3, 53) + T(5, -156) + T(7, 362) + T(9, -805) + T(11, 3876)
				+ T(13, 951) + T(15, -210) + T(17, 32) + T(19, 12) + T(21, -11) + T(23, 3);
#undef T
			*out++ = g722_sat(d >> 11);
			*out++ = g722_sat(v >> 11);
		}
	}
	return out - pcm;
}

int DECODER_RAM libg722_decode(struct decoder_frame *f)
{
	if (!f)
		return -1;
	if (f->input_size && !f->input)
		return -1;
	if (!(f->flags & (DECODER_INIT | DECODER_PROBE)) && (!f->input || !f->output))
		return -1;
	g722_decoder_state_t *state = f->state;
	if (f->codec != AUDIO_G722)
		return f->flags & DECODER_PROBE ? 0 : -1;
	if (f->channels != 1 || f->rate != 16000)
		return -1;
	if (f->flags & DECODER_PROBE)
		return 1;
	if (!state)
		return -1;
	if (f->flags & DECODER_INIT) {
		g722_decode_init(state);
		return 1;
	}
	unsigned bytes = f->output_size / 2;
	if (bytes > f->input_size)
		bytes = f->input_size;
	f->input_used = bytes;
	f->output_used = g722_decode_samples(state, f->output, f->input, bytes);
	return f->output_used ? 0 : -2;
}
#endif
