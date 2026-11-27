// JNI entry points of libamvc.so. Kotlin side: app.softfog.amvc.engine.jni.AmvcNative.
#include <jni.h>
#include <stdio.h>

#include <dav1d/dav1d.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libswresample/swresample.h>
#include <stdint.h>

#include "amv_encoders.h"
#include "storage.h"

// Build information, one item per line:
//   1  FFmpeg version     2  dav1d version     3  FFmpeg license
//   4  decoders  5  encoders  6  demuxers (counts)
//   7  swresample version (packed integer)     8  FFmpeg configure line
// Iterating the codec and format lists also proves they were linked in.
JNIEXPORT jstring JNICALL
Java_app_softfog_amvc_engine_jni_AmvcNative_buildInfo(JNIEnv *env, jobject thiz) {
    (void)thiz;
    int decoders = 0, encoders = 0, demuxers = 0;
    void *it = NULL;
    const AVCodec *codec;
    while ((codec = av_codec_iterate(&it))) {
        if (av_codec_is_decoder(codec)) decoders++;
        if (av_codec_is_encoder(codec)) encoders++;
    }
    it = NULL;
    while (av_demuxer_iterate(&it)) demuxers++;

    char buf[4096];
    snprintf(buf, sizeof buf, "%s\n%s\n%s\n%d\n%d\n%d\n%u\n%s",
             av_version_info(), dav1d_version(), avcodec_license(),
             decoders, encoders, demuxers, swresample_version(), avcodec_configuration());
    return (*env)->NewStringUTF(env, buf);
}

// ---- AMV encoders (amv_encoders.h); Kotlin side: app.softfog.amvc.engine.amv ---------

static void throw_error(JNIEnv *env, const char *what, int err) {
    char msg[160], detail[128];
    amv_error_string(err, detail, sizeof detail);
    snprintf(msg, sizeof msg, "%s: %s", what, detail);
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls) (*env)->ThrowNew(env, cls, msg);
}

// Returns the address of a direct buffer with at least `need` bytes, or throws.
static void *direct_buffer(JNIEnv *env, jobject buf, jlong need, const char *what) {
    void *p = buf ? (*env)->GetDirectBufferAddress(env, buf) : NULL;
    if (!p || (*env)->GetDirectBufferCapacity(env, buf) < need) {
        jclass cls = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
        if (cls) (*env)->ThrowNew(env, cls, what);
        return NULL;
    }
    return p;
}

#define AMVC_JNI(ret, name) JNIEXPORT ret JNICALL Java_app_softfog_amvc_engine_jni_AmvcNative_##name

AMVC_JNI(jlong, videoOpen)(JNIEnv *env, jobject thiz, jint width, jint height, jint fps) {
    (void)thiz;
    AmvVideoEncoder *enc;
    int ret = amv_video_open(&enc, width, height, fps);
    if (ret < 0) { throw_error(env, "AMV video encoder open", ret); return 0; }
    return (jlong)(intptr_t)enc;
}

AMVC_JNI(jobject, videoPlane)(JNIEnv *env, jobject thiz, jlong handle, jint plane, jint rows) {
    (void)thiz;
    int stride;
    uint8_t *p = amv_video_plane((AmvVideoEncoder *)(intptr_t)handle, plane, &stride);
    return p ? (*env)->NewDirectByteBuffer(env, p, (jlong)stride * rows) : NULL;
}

AMVC_JNI(jint, videoStride)(JNIEnv *env, jobject thiz, jlong handle, jint plane) {
    (void)env; (void)thiz;
    int stride = 0;
    amv_video_plane((AmvVideoEncoder *)(intptr_t)handle, plane, &stride);
    return stride;
}

AMVC_JNI(jint, videoMaxPacket)(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    return amv_video_max_packet((AmvVideoEncoder *)(intptr_t)handle);
}

AMVC_JNI(jint, videoEncode)(JNIEnv *env, jobject thiz, jlong handle, jobject out) {
    (void)thiz;
    AmvVideoEncoder *enc = (AmvVideoEncoder *)(intptr_t)handle;
    uint8_t *dst = direct_buffer(env, out, 1, "output must be a direct ByteBuffer");
    if (!dst) return 0;
    int ret = amv_video_encode(enc, dst, (int)(*env)->GetDirectBufferCapacity(env, out));
    if (ret < 0) { throw_error(env, "AMV video encode", ret); return 0; }
    return ret;
}

AMVC_JNI(void, videoClose)(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    AmvVideoEncoder *enc = (AmvVideoEncoder *)(intptr_t)handle;
    amv_video_close(&enc);
}

AMVC_JNI(jlong, audioOpen)(JNIEnv *env, jobject thiz, jint samples_per_block) {
    (void)thiz;
    AmvAudioEncoder *enc;
    int ret = amv_audio_open(&enc, samples_per_block);
    if (ret < 0) { throw_error(env, "AMV audio encoder open", ret); return 0; }
    return (jlong)(intptr_t)enc;
}

AMVC_JNI(jint, audioBlockBytes)(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    return amv_audio_block_bytes((AmvAudioEncoder *)(intptr_t)handle);
}

AMVC_JNI(jint, audioEncode)(JNIEnv *env, jobject thiz, jlong handle, jobject pcm, jint count, jobject out) {
    (void)thiz;
    AmvAudioEncoder *enc = (AmvAudioEncoder *)(intptr_t)handle;
    const int16_t *src = direct_buffer(env, pcm, (jlong)count * 2, "pcm must be a direct buffer holding count samples");
    if (!src) return 0;
    uint8_t *dst = direct_buffer(env, out, amv_audio_block_bytes(enc), "output must be a direct ByteBuffer of one block");
    if (!dst) return 0;
    int ret = amv_audio_encode(enc, src, count, dst, (int)(*env)->GetDirectBufferCapacity(env, out));
    if (ret < 0) { throw_error(env, "AMV audio encode", ret); return 0; }
    return ret;
}

AMVC_JNI(void, audioClose)(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    AmvAudioEncoder *enc = (AmvAudioEncoder *)(intptr_t)handle;
    amv_audio_close(&enc);
}

// ---- Storage (storage.h); Kotlin side: app.softfog.amvc.engine.storage ----------------

AMVC_JNI(jint, storageReserve)(JNIEnv *env, jobject thiz, jint fd, jlong offset, jlong length) {
    (void)env; (void)thiz;
    return amv_storage_reserve(fd, offset, length);
}
