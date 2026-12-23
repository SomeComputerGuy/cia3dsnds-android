/* SPDX-License-Identifier: GPL-3.0-only */

#include <string>
#include <vector>

int umain(const std::vector<std::string> &args,
          const std::vector<std::string> &env);

int ctrtool_main(int argc, char *argv[], char *envp[]) {
    (void)envp;
    return umain(std::vector<std::string>(argv, argv + argc), {});
}
