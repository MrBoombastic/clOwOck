#ifndef LIBG722_H
#define LIBG722_H
#include "decoder.h"
#define LIBG722_STATE_WORDS 192u
/* G.722 64 kbit/s, unpacked bytes, mono 8/16 kHz. */
int libg722_decode(struct decoder_frame *frame);
#endif
