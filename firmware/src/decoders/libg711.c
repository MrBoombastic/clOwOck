/* Copyright (c) 2026, sakumisu. SPDX-License-Identifier: Apache-2.0
 * Minimal mono decoder extracted from CherryAVP, commit
 * 9829ff858aa3a3a1fb6706d598f6ca658f4b4e6a. No framework dependency. */
#include "libg711.h"
#if defined(DECODER_ALAW) || defined(DECODER_ULAW)
#define ULAW_BIAS 0x84



/*
 * A-law is basically as follows:
 *
 *      Linear Input Code        Compressed Code
 *      -----------------        ---------------
 *      0000000wxyza             000wxyz
 *      0000001wxyza             001wxyz
 *      000001wxyzab             010wxyz
 *      00001wxyzabc             011wxyz
 *      0001wxyzabcd             100wxyz
 *      001wxyzabcde             101wxyz
 *      01wxyzabcdef             110wxyz
 *      1wxyzabcdefg             111wxyz
 *
 * For further information see John C. Bellamy's Digital Telephony, 1982,
 * John Wiley & Sons, pps 98-111 and 472-476.
 */

static int16_t g711_alaw_to_linear(uint8_t alaw)
{
	int16_t pcm;
	uint8_t segment;

	alaw ^= 0x55u;
	pcm = (int16_t)((alaw & 0x0fu) << 4);
	segment = (uint8_t)((alaw & 0x70u) >> 4);

	if (segment == 0u) {
		pcm = (int16_t)(pcm + 8);
	} else {
		pcm = (int16_t)(pcm + 0x108);
		if (segment > 1u) {
			pcm = (int16_t)(pcm << (segment - 1u));
		}
	}

	return (alaw & 0x80u) != 0u ? pcm : (int16_t)-pcm;
}

/*
 * Mu-law is basically as follows:
 *
 *      Biased Linear Input Code        Compressed Code
 *      ------------------------        ---------------
 *      00000001wxyza                   000wxyz
 *      0000001wxyzab                   001wxyz
 *      000001wxyzabc                   010wxyz
 *      00001wxyzabcd                   011wxyz
 *      0001wxyzabcde                   100wxyz
 *      001wxyzabcdef                   101wxyz
 *      01wxyzabcdefg                   110wxyz
 *      1wxyzabcdefgh                   111wxyz
 *
 * Each biased linear code has a leading 1 which identifies the segment
 * number. The value of the segment number is equal to 7 minus the number
 * of leading 0's. The quantization interval is directly available as the
 * four bits wxyz.  * The trailing bits (a - h) are ignored.
 *
 * Ordinarily the complement of the resulting code word is used for
 * transmission, and so the code word is complemented before it is returned.
 *
 * For further information see John C. Bellamy's Digital Telephony, 1982,
 * John Wiley & Sons, pps 98-111 and 472-476.
 */

static int16_t g711_mulaw_to_linear(uint8_t mulaw)
{
	int t;

	/* Complement to obtain normal u-law value. */
	mulaw = ~mulaw;
	/*
   * Extract and bias the quantization bits. Then
   * shift up by the segment number and subtract out the bias.
   */
	t = (((mulaw & 0x0F) << 3) + ULAW_BIAS) << (((int)mulaw & 0x70) >> 4);
	return (int16_t)((mulaw & 0x80) ? (ULAW_BIAS - t) : (t - ULAW_BIAS));
}

int DECODER_RAM libg711_decode(struct decoder_frame *f)
{
	if (!f)
		return -1;
	if (f->input_size && !f->input)
		return -1;
	if (!(f->flags & (DECODER_INIT | DECODER_PROBE)) && (!f->input || !f->output))
		return -1;
	if (f->codec != AUDIO_ALAW && f->codec != AUDIO_ULAW)
		return f->flags & DECODER_PROBE ? 0 : -1;
	if (f->channels != 1 || f->rate < 4000 || f->rate > DECODER_MAX_RATE)
		return -1;
	if (f->flags & (DECODER_PROBE | DECODER_INIT))
		return 1;
	f->input_used = f->output_used = 0;
	while (f->input_used < f->input_size && f->output_used < f->output_size) {
		uint8_t code = f->input[f->input_used++];
		f->output[f->output_used++] = f->codec == AUDIO_ALAW ?
			g711_alaw_to_linear(code) : g711_mulaw_to_linear(code);
	}
	return f->output_used ? 0 : -2;
}
#endif
