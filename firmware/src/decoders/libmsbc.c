#include "libmsbc.h"
#include "sbc_internal.h"
#if defined(DECODER_MSBC)
int libmsbc_decode(struct decoder_frame *frame)
{
	return subband_decode(frame, 1);
}
#endif
