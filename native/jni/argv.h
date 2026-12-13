/* SPDX-License-Identifier: MIT AND GPL-3.0-only */
/* Moved from upstream cia3ds-android's native/jni/cia3ds_jni.cpp (MIT); this fork's changes GPL-3.0. */

#pragma once

#include <initializer_list>
#include <string>
#include <vector>

class Argv {
public:
    Argv(const Argv &) = delete;
    Argv &operator=(const Argv &) = delete;
    Argv(Argv &&) = delete;
    Argv &operator=(Argv &&) = delete;

    explicit Argv(std::initializer_list<std::string> list) : owned_(list) {
        rebuild();
    }

    void push(const std::string &s) {
        owned_.push_back(s);
        rebuild();
    }

    int size() const { return (int)owned_.size(); }
    char **data() { return ptrs_.data(); }

private:
    void rebuild() {
        ptrs_.clear();
        ptrs_.reserve(owned_.size() + 1);
        for (auto &s : owned_) {
            ptrs_.push_back(const_cast<char *>(s.c_str()));
        }
        ptrs_.push_back(nullptr);
    }

    std::vector<std::string> owned_;
    std::vector<char *> ptrs_;
};
