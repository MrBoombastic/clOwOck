#ifndef DECODER_CONFIG_H
#define DECODER_CONFIG_H
#ifndef DECODER_CUSTOM
#define DECODER_PCM8
#define DECODER_PCM16
#define DECODER_ADPCM
#define DECODER_ALAW
#define DECODER_ULAW
#define DECODER_G722
#define DECODER_SBC
#define DECODER_MSBC
#define DECODER_TSBC
#endif
/* Keep the previous grouped build options as aliases. */
#ifdef DECODER_PCM
#define DECODER_PCM8
#define DECODER_PCM16
#endif
#ifdef DECODER_G711
#define DECODER_ALAW
#define DECODER_ULAW
#endif
#if !defined(DECODER_PCM8) && !defined(DECODER_PCM16) && !defined(DECODER_ADPCM) \
	&& !defined(DECODER_ALAW) && !defined(DECODER_ULAW) && !defined(DECODER_G722) \
	&& !defined(DECODER_AMR) && !defined(DECODER_SBC) && !defined(DECODER_MSBC) \
	&& !defined(DECODER_TSBC)
#error "Enable at least one audio decoder"
#endif
#define DECODER_MAX_RATE 41000u
#endif
