#ifndef LIBSBC_H
#define LIBSBC_H
#include "decoder.h"
#define LIBSBC_STATE_WORDS 192u
/* State survives frames; zeroed by DECODER_INIT. Output: signed mono PCM16.
 * Standard SBC: 8 subbands, 16/32 kHz. Codec 14: Telink 20-byte payload,
 * 10 blocks, bitpool 12, 16 kHz; the 3-byte header is supplied internally.
 * Stereo, 4 subbands, 44.1/48 kHz are rejected rather than reinterpreted. */
int libsbc_decode(struct decoder_frame *frame);
#endif
