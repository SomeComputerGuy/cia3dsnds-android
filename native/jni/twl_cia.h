/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <functional>
#include <string>

#include "log.h"

int twl_cia_extract_srl(const std::string &cia_path,
                        const std::string &work_dir,
                        const std::string &expected_sha256_hex,
                        const Log &sink,
                        const std::function<bool()> &cancelled,
                        std::string &out_srl_path);
