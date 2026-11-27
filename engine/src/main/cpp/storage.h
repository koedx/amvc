// Storage helpers for output files (no JNI; JNI entry points are in amvc_jni.c).
#ifndef AMVC_STORAGE_H
#define AMVC_STORAGE_H

#include <stdint.h>

// Reserves [offset, offset + length) of the open file fd with fallocate in keep-size mode:
// disk blocks are allocated but the file's size does not change. Returns 0, or the errno
// (ENOSPC: not enough space; EOPNOTSUPP or ENOSYS: the filesystem cannot do it).
int amv_storage_reserve(int fd, int64_t offset, int64_t length);

#endif
