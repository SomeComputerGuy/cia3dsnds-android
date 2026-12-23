/* SPDX-License-Identifier: GPL-3.0-only */

#pragma once

#define POLLIN 0x001
#define POLLOUT 0x004
#define POLLERR 0x008
#define POLLHUP 0x010
#define POLLNVAL 0x020

struct pollfd {
    int fd;
    short events;
    short revents;
};

static inline int poll(struct pollfd *fds, unsigned long n, int timeout) {
    (void)timeout;
    for (unsigned long i = 0; i < n; ++i) fds[i].revents = fds[i].events;
    return (int)n;
}
