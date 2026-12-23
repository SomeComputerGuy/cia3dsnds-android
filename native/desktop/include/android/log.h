#pragma once

#include <stdio.h>

#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5
#define ANDROID_LOG_ERROR 6

#define __android_log_print(prio, tag, ...) \
    ((void)sizeof(prio), (void)sizeof(tag), (void)sizeof(printf(__VA_ARGS__)))
