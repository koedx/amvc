// JNI entry points of libamvc.so. Kotlin side: app.softfog.amvc.engine.jni.AmvcNative.
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>

#include <dav1d/dav1d.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libswresample/swresample.h>
#include <stdint.h>

#include "amv_encoders.h"
#include "storage.h"
#include "scale.h"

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

// ---- Downscale (scale.h); Kotlin side: app.softfog.amvc.engine.scale.NativeScaler -------

typedef struct {
    AmvScaler *scaler;
    int sample_bytes, chroma;
} JniScaler;

static void throw_iae(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
    if (cls) (*env)->ThrowNew(env, cls, msg);
}

// ints: width, height, bits, sampleBytes, shift, chroma, rotation, dstX, dstY, dstW, dstH,
// outW, outH, fullRange, matrix, transfer; doubles: srcX, srcY, srcW, srcH, peakNits.
AMVC_JNI(jlong, scalerOpen)(JNIEnv *env, jobject thiz, jintArray ints, jdoubleArray doubles, jboolean neon) {
    (void)thiz;
    if ((*env)->GetArrayLength(env, ints) != 16 || (*env)->GetArrayLength(env, doubles) != 5) {
        throw_iae(env, "scaler configuration has the wrong length");
        return 0;
    }
    jint i[16];
    jdouble d[5];
    (*env)->GetIntArrayRegion(env, ints, 0, 16, i);
    (*env)->GetDoubleArrayRegion(env, doubles, 0, 5, d);
    AmvScaleConfig c = {
        .width = i[0], .height = i[1], .bits = i[2], .sample_bytes = i[3], .shift = i[4], .chroma = i[5],
        .src_x = d[0], .src_y = d[1], .src_w = d[2], .src_h = d[3],
        .rotation = i[6], .dst_x = i[7], .dst_y = i[8], .dst_w = i[9], .dst_h = i[10],
        .out_w = i[11], .out_h = i[12], .full_range = i[13], .matrix = i[14], .transfer = i[15],
        .peak_nits = d[4],
    };
    JniScaler *j = calloc(1, sizeof(*j));
    const char *err = "out of memory";
    if (j) j->scaler = amv_scaler_open(&c, neon, &err);
    if (!j || !j->scaler) {
        free(j);
        throw_iae(env, err ? err : "scaler configuration rejected");
        return 0;
    }
    j->sample_bytes = c.sample_bytes;
    j->chroma = c.chroma;
    return (jlong)(intptr_t)j;
}

// Scales one picture. y, u, v: the planes' direct buffers (for NV12/NV21 the interleaved plane
// starts at the lower of u and v); cropLeft and cropTop offset into them (even).
AMVC_JNI(void, scalerScale)(JNIEnv *env, jobject thiz, jlong handle, jobject y, jint y_stride, jobject u, jobject v,
                            jint c_stride, jint crop_left, jint crop_top, jint field,
                            jobject out_y, jobject out_u, jobject out_v, jintArray out_strides) {
    (void)thiz;
    JniScaler *j = (JniScaler *)(intptr_t)handle;
    uint8_t *py = direct_buffer(env, y, 1, "Y plane must be a direct ByteBuffer");
    uint8_t *pu = py ? direct_buffer(env, u, 1, "U plane must be a direct ByteBuffer") : NULL;
    uint8_t *pv = pu ? direct_buffer(env, v, 1, "V plane must be a direct ByteBuffer") : NULL;
    uint8_t *oy = pv ? direct_buffer(env, out_y, 1, "output must be direct ByteBuffers") : NULL;
    uint8_t *ou = oy ? direct_buffer(env, out_u, 1, "output must be direct ByteBuffers") : NULL;
    uint8_t *ov = ou ? direct_buffer(env, out_v, 1, "output must be direct ByteBuffers") : NULL;
    if (!ov) return;
    if ((crop_left | crop_top) & 1 || crop_left < 0 || crop_top < 0) { throw_iae(env, "crop offset must be even"); return; }
    int inter = j->chroma != AMV_CHROMA_PLANAR;
    const uint8_t *pc = inter ? (pu < pv ? pu : pv) : pu;
    AmvSourceFrame f = {
        .y = py + (ptrdiff_t)crop_top * y_stride + (ptrdiff_t)crop_left * j->sample_bytes,
        .y_stride = y_stride,
        .u = pc + (ptrdiff_t)(crop_top / 2) * c_stride + (ptrdiff_t)(crop_left / 2) * j->sample_bytes * (inter ? 2 : 1),
        .v = inter ? NULL : pv + (ptrdiff_t)(crop_top / 2) * c_stride + (ptrdiff_t)(crop_left / 2) * j->sample_bytes,
        .c_stride = c_stride,
    };
    jint st[3];
    (*env)->GetIntArrayRegion(env, out_strides, 0, 3, st);
    uint8_t *out[3] = {oy, ou, ov};
    int stride[3] = {st[0], st[1], st[2]};
    if (amv_scale(j->scaler, &f, field, out, stride)) throw_iae(env, "bad downscale arguments");
}

AMVC_JNI(void, scalerClose)(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    JniScaler *j = (JniScaler *)(intptr_t)handle;
    if (!j) return;
    amv_scaler_close(j->scaler);
    free(j);
}

AMVC_JNI(jboolean, scalerHasNeon)(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jboolean)amv_scale_has_neon();
}

// Address of b minus address of a (direct buffers), to tell planar from interleaved chroma.
AMVC_JNI(jlong, bufferDistance)(JNIEnv *env, jobject thiz, jobject a, jobject b) {
    (void)thiz;
    uint8_t *pa = (*env)->GetDirectBufferAddress(env, a), *pb = (*env)->GetDirectBufferAddress(env, b);
    if (!pa || !pb) { throw_iae(env, "planes must be direct ByteBuffers"); return 0; }
    return (jlong)(pb - pa);
}
