#pragma once
#include <android/log.h>

// FDK references the platform-only log/log.h. Route its diagnostics to the NDK logger.
static inline int android_errorWriteLog(int tag, const char *message) {
    (void)tag;
    return __android_log_write(ANDROID_LOG_WARN, "FaceNative-FDK", message);
}
