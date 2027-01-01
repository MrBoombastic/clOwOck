#include "libsbc.h"
#include "sbc_internal.h"
#if defined(DECODER_SBC) || defined(DECODER_TSBC)
int libsbc_decode(struct decoder_frame *frame)
{
	return subband_decode(frame, 0);
}
#endif
