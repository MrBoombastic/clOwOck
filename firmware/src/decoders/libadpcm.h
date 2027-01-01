#ifndef LIBADPCM_H
#define LIBADPCM_H
#include "decoder.h"
#define LIBADPCM_STATE_WORDS 4u
struct adpcm_state {
	int predictor, index;
	uint8_t packed, high;
} __attribute__((aligned(4)));
int libadpcm_decode(struct decoder_frame *frame);
#endif
