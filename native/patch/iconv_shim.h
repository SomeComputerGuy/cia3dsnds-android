/* Android bionic has no iconv. Only UTF-8<->UTF-8 (case-insensitive
 * "UTF-8"/"UTF8" on both sides) is supported, as an identity byte
 * copy; iconv_open rejects every other pair with (iconv_t)-1/EINVAL,
 * and iconv fails closed (-1/EINVAL for a null output buffer,
 * -1/E2BIG when the output cannot take all the input, including
 * when outbytesleft is null) instead of consuming input without
 * copying it. */
#ifndef CIA3DS_ICONV_SHIM_H
#define CIA3DS_ICONV_SHIM_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void *iconv_t;

iconv_t iconv_open(const char *tocode, const char *fromcode);
int iconv_close(iconv_t cd);
size_t iconv(iconv_t cd, char **inbuf, size_t *inbytesleft,
             char **outbuf, size_t *outbytesleft);

#ifdef __cplusplus
}
#endif

#endif /* CIA3DS_ICONV_SHIM_H */
