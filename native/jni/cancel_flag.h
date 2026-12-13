/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#include <atomic>
#include <chrono>
#include <functional>
#include <mutex>
#include <thread>

extern std::atomic<bool> g_cancel;

extern std::mutex g_process_mutex;

inline bool lock_process_mutex_polling(const std::function<bool()> &cancelled,
                                       std::unique_lock<std::mutex> &lock) {
    lock = std::unique_lock<std::mutex>(g_process_mutex, std::defer_lock);
    while (!lock.try_lock()) {
        if (cancelled && cancelled()) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    if (cancelled && cancelled()) {
        lock.unlock();
        return false;
    }
    return true;
}
