#ifndef LIBMSBC_H
#define LIBMSBC_H
#include "decoder.h"
#define LIBMSBC_STATE_WORDS 192u
/* A complete 57-byte mSBC frame, without Bluetooth H2 transport bytes.
 * 120 signed mono PCM16 samples at 16 kHz. */
int libmsbc_decode(struct decoder_frame *frame);
#endif
