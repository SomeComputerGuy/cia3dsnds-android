/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include "wiiu_ops.h"

constexpr char kWiiuNfsKeyPath[] = "code/htk.bin";
constexpr char kWiiuNfsFirstPath[] = "content/hif_000000.nfs";

int wiiuWriteCiso(int outFd, const WiiuPreparedTitle &title,
                  const WiiuEnv &env);
