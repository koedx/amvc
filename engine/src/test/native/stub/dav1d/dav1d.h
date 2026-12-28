// Host builds of libamvc.so (build-host-lib.sh) leave dav1d out; only its version is asked for.
#pragma once
static inline const char *dav1d_version(void) { return "none"; }
