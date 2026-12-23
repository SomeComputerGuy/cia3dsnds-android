/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <stdbool.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

bool cia3ds_fd_path(int fd, char *out, size_t size);

#ifdef __cplusplus
}
#endif
