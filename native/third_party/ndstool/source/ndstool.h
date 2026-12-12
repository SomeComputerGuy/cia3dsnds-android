#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/param.h>
#include "little.h"
#include "header.h"

/* cia3ds patch: upstream's ROMTYPE_* defines are dropped too:
 * DetectRomType is not vendored (see encryption.cpp), so nothing
 * here names a ROM type any more. */

/* cia3ds patch: upstream's CLI/banner/overlay declarations here
 * (MAX_FILEMASKS, the BANNER_BINARY/BANNER_IMAGE enum and the
 * header/fNDS globals) are dropped: none of them is used by the
 * vendored encryption/crc code, and DecryptSecureArea keeps its
 * file and header in locals instead (see encryption.cpp). The
 * <sys/stat.h>/<dirent.h>/<fcntl.h>/<vector>/<utility> includes
 * that only served those declarations go with them. */
