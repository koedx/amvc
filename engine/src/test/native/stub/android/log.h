// Android's log for host builds of libamvc.so (build-host-lib.sh): lines go to stderr.
#pragma once
#include <stdio.h>
#define ANDROID_LOG_VERBOSE 2
#define ANDROID_LOG_DEBUG 3
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5
#define ANDROID_LOG_ERROR 6
#define __android_log_print(prio, tag, ...) ((void)(prio), fprintf(stderr, "[%s] ", tag), fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#define __android_log_write(prio, tag, text) ((void)(prio), fprintf(stderr, "[%s] %s\n", tag, text))
