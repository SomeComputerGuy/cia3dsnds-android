/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include "win_compat.h"

#include <dirent.h>

#define mkdir(path, mode) _mkdir(path)
#define lstat stat
