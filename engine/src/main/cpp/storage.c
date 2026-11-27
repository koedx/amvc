// Storage helpers for output files; see storage.h.
#define _GNU_SOURCE
#include "storage.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/falloc.h>

int amv_storage_reserve(int fd, int64_t offset, int64_t length) {
    if (fd < 0 || offset < 0 || length <= 0) return EINVAL;
    int ret;
    do {
        // fallocate64 takes 64-bit offsets on 32-bit ABIs too (bionic, API 21+).
        ret = fallocate64(fd, FALLOC_FL_KEEP_SIZE, offset, length);
    } while (ret != 0 && errno == EINTR);
    return ret == 0 ? 0 : errno;
}
