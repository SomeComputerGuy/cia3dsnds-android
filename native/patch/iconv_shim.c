/* Android bionic has no iconv. Only UTF-8<->UTF-8 is supported (a
 * byte-copy passthrough, since the host encoding is already UTF-8);
 * every other pair is rejected, so a caller can never mistake a
 * silent byte copy for a real conversion. */
#include "iconv_shim.h"

#include <errno.h>
#include <string.h>

static int kIconvSentinel = 0;

static int is_utf8_name(const char *s) {
    if (!s) return 0;
    /* Case-insensitive "UTF-8" or "UTF8", nothing else. */
    const char *want = "utf8";
    size_t w = 0;
    for (size_t i = 0; s[i] != '\0'; ++i) {
        char c = s[i];
        if (c == '-' && w == 3) continue;
        if (c >= 'A' && c <= 'Z') c = (char)(c - 'A' + 'a');
        if (want[w] == '\0' || c != want[w]) return 0;
        ++w;
    }
    return w == 4;
}

iconv_t iconv_open(const char *tocode, const char *fromcode) {
    if (!is_utf8_name(tocode) || !is_utf8_name(fromcode)) {
        errno = EINVAL;
        return (iconv_t)-1;
    }
    return (iconv_t)&kIconvSentinel;
}

int iconv_close(iconv_t cd) {
    (void)cd;
    return 0;
}

size_t iconv(iconv_t cd, char **inbuf, size_t *inbytesleft,
             char **outbuf, size_t *outbytesleft) {
    if (cd != (iconv_t)&kIconvSentinel) {
        errno = EINVAL;
        return (size_t)-1;
    }
    if (!inbuf || !*inbuf || !inbytesleft) {
        return 0;
    }
    if (!outbuf || !*outbuf) {
        errno = EINVAL;
        return (size_t)-1;
    }
    size_t to_copy = *inbytesleft;
    /* With no outbytesleft the output capacity is unknown, so all
     * input is demand with nowhere to go: E2BIG, without consuming
     * anything. */
    if (!outbytesleft || to_copy > *outbytesleft) {
        if (to_copy > 0) {
            errno = E2BIG;
            return (size_t)-1;
        }
    }
    memcpy(*outbuf, *inbuf, to_copy);
    *outbuf += to_copy;
    *inbuf += to_copy;
    *inbytesleft = 0;
    if (outbytesleft) {
        *outbytesleft -= to_copy;
    }
    return 0;
}
