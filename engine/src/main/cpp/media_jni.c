// JNI entry points for the decode front ends (decode.h). Kotlin side:
// app.softfog.amvc.engine.jni.AmvcNative (vr*, ar*, probe) and app.softfog.amvc.engine.media.
#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>

#include <libavutil/error.h>
#include <libavutil/log.h>

#include "decode.h"
#include "scale.h"

#define JNI(ret, name) JNIEXPORT ret JNICALL Java_app_softfog_amvc_engine_jni_AmvcNative_##name

// FFmpeg's messages (warnings and errors) go to logcat under the tag "amvc-ffmpeg".
static void log_callback(void *avcl, int level, const char *fmt, va_list vl) {
    if (level > av_log_get_level()) return;
    char line[1024];
    int prefix = 1;
    av_log_format_line2(avcl, level, fmt, vl, line, sizeof line, &prefix);
    int prio = level <= AV_LOG_ERROR ? ANDROID_LOG_ERROR : level <= AV_LOG_WARNING ? ANDROID_LOG_WARN : ANDROID_LOG_INFO;
    __android_log_write(prio, "amvc-ffmpeg", line);
}

static pthread_once_t log_once = PTHREAD_ONCE_INIT;
static void log_init(void) {
    av_log_set_level(AV_LOG_WARNING);
    av_log_set_callback(log_callback);
}

static void throw_named(JNIEnv *env, const char *cls_name, const char *msg) {
    jclass cls = (*env)->FindClass(env, cls_name);
    if (cls) (*env)->ThrowNew(env, cls, msg);
}

// IllegalStateException "what: FFmpeg's error text".
static void throw_av(JNIEnv *env, const char *what, int err) {
    char detail[128], msg[256];
    av_strerror(err, detail, sizeof detail);
    snprintf(msg, sizeof msg, "%s: %s", what, detail);
    throw_named(env, "java/lang/IllegalStateException", msg);
}

static void *buffer_at_least(JNIEnv *env, jobject buf, jlong need) {
    void *p = buf ? (*env)->GetDirectBufferAddress(env, buf) : NULL;
    if (!p || (*env)->GetDirectBufferCapacity(env, buf) < need) {
        throw_named(env, "java/lang/IllegalArgumentException", "expected a large enough direct ByteBuffer");
        return NULL;
    }
    return p;
}

// ---- Probe ----------------------------------------------------------------------------------

JNI(jstring, probe)(JNIEnv *env, jobject thiz, jint fd) {
    (void)thiz;
    pthread_once(&log_once, log_init);
    int err = 0;
    char *s = amv_probe(fd, NULL, &err);
    if (!s) { throw_av(env, "cannot read the file", err); return NULL; }
    jstring out = (*env)->NewStringUTF(env, s);
    amv_free(s);
    return out;
}

// ---- Video reader ---------------------------------------------------------------------------

JNI(jlong, vrOpen)(JNIEnv *env, jobject thiz, jint fd, jint stream, jint mode, jint threads) {
    (void)thiz;
    pthread_once(&log_once, log_init);
    AmvVideoReader *r;
    int ret = amv_vr_open(&r, fd, NULL, stream, mode, threads);
    if (ret < 0) { throw_av(env, mode == AMV_VR_PACKETS ? "cannot read the video" : "cannot open the software decoder", ret); return 0; }
    return (jlong)(intptr_t)r;
}

JNI(jbyteArray, vrExtradata)(JNIEnv *env, jobject thiz, jlong h) {
    (void)thiz;
    int size = 0;
    const uint8_t *p = amv_vr_extradata((AmvVideoReader *)(intptr_t)h, &size);
    jbyteArray a = (*env)->NewByteArray(env, size > 0 ? size : 0);
    if (a && size > 0) (*env)->SetByteArrayRegion(env, a, 0, size, (const jbyte *)p);
    return a;
}

// Returns 0 (packet in dst from its position 0; out = size, pts, flags), 1 at the end, or 2 when
// dst is too small (out[0] = size needed; the packet is kept).
JNI(jint, vrNextPacket)(JNIEnv *env, jobject thiz, jlong h, jobject dst, jlongArray out) {
    (void)thiz;
    uint8_t *p = (*env)->GetDirectBufferAddress(env, dst);
    if (!p) { throw_named(env, "java/lang/IllegalArgumentException", "packet buffer must be direct"); return 0; }
    int cap = (int)(*env)->GetDirectBufferCapacity(env, dst);
    int size = 0, flags = 0;
    int64_t pts = 0;
    int ret = amv_vr_next_packet((AmvVideoReader *)(intptr_t)h, p, cap, &size, &pts, &flags);
    jlong o[3] = {size, pts, flags};
    (*env)->SetLongArrayRegion(env, out, 0, 3, o);
    if (ret == 0) return 0;
    if (ret == AVERROR_EOF) return 1;
    if (ret == AVERROR(ENOSPC)) return 2;
    throw_av(env, "video packet", ret);
    return 0;
}

// Fills info (16 values, see VideoFrameInfo in Kotlin); false at the end.
JNI(jboolean, vrNextFrame)(JNIEnv *env, jobject thiz, jlong h, jlongArray info) {
    (void)thiz;
    AmvFrameInfo f;
    int ret = amv_vr_next_frame((AmvVideoReader *)(intptr_t)h, &f);
    if (ret == AVERROR_EOF) return JNI_FALSE;
    if (ret < 0) { throw_av(env, "video decoding", ret); return JNI_FALSE; }
    jlong v[16] = {f.pts_us, f.duration_us, f.width, f.height, f.sar_num, f.sar_den, f.bits, f.sample_bytes, f.shift,
                   f.chroma, f.subsampling, f.full_range, f.matrix, f.transfer, f.flags, f.peak_nits};
    (*env)->SetLongArrayRegion(env, info, 0, 16, v);
    return JNI_TRUE;
}

// Plan arrays as for scalerOpen (amvc_jni.c): the layout entries are replaced by the picture's.
JNI(void, vrScale)(JNIEnv *env, jobject thiz, jlong h, jintArray ints, jdoubleArray doubles, jboolean neon, jint field,
                   jobject out_y, jobject out_u, jobject out_v, jintArray out_strides) {
    (void)thiz;
    if ((*env)->GetArrayLength(env, ints) != 16 || (*env)->GetArrayLength(env, doubles) != 5) {
        throw_named(env, "java/lang/IllegalArgumentException", "scale plan has the wrong length");
        return;
    }
    jint i[16];
    jdouble d[5];
    jint st[3];
    (*env)->GetIntArrayRegion(env, ints, 0, 16, i);
    (*env)->GetDoubleArrayRegion(env, doubles, 0, 5, d);
    (*env)->GetIntArrayRegion(env, out_strides, 0, 3, st);
    uint8_t *oy = buffer_at_least(env, out_y, 1), *ou = oy ? buffer_at_least(env, out_u, 1) : NULL;
    uint8_t *ov = ou ? buffer_at_least(env, out_v, 1) : NULL;
    if (!ov) return;
    AmvScaleConfig c;
    memset(&c, 0, sizeof(c));
    c.width = i[0]; c.height = i[1];
    c.src_x = d[0]; c.src_y = d[1]; c.src_w = d[2]; c.src_h = d[3];
    c.rotation = i[6]; c.dst_x = i[7]; c.dst_y = i[8]; c.dst_w = i[9]; c.dst_h = i[10];
    c.out_w = i[11]; c.out_h = i[12]; c.full_range = i[13]; c.matrix = i[14]; c.transfer = i[15];
    c.peak_nits = d[4];
    uint8_t *out[3] = {oy, ou, ov};
    int stride[3] = {st[0], st[1], st[2]};
    const char *err = NULL;
    if (amv_vr_scale((AmvVideoReader *)(intptr_t)h, &c, neon, field, out, stride, &err))
        throw_named(env, "java/lang/IllegalArgumentException", err ? err : "downscale failed");
}

JNI(void, vrSeek)(JNIEnv *env, jobject thiz, jlong h, jlong us) {
    (void)thiz;
    int ret = amv_vr_seek((AmvVideoReader *)(intptr_t)h, us);
    if (ret < 0) throw_av(env, "video seek", ret);
}

JNI(jlong, vrErrors)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    return amv_vr_errors((AmvVideoReader *)(intptr_t)h);
}

JNI(jint, vrThreads)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    return amv_vr_threads((AmvVideoReader *)(intptr_t)h);
}

JNI(void, vrClose)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    AmvVideoReader *r = (AmvVideoReader *)(intptr_t)h;
    amv_vr_close(&r);
}

// ---- Audio reader ---------------------------------------------------------------------------

JNI(jlong, arOpen)(JNIEnv *env, jobject thiz, jint fd, jint stream, jlong origin_us) {
    (void)thiz;
    pthread_once(&log_once, log_init);
    AmvAudioReader *r;
    int ret = amv_ar_open(&r, fd, NULL, stream, origin_us);
    if (ret < 0) { throw_av(env, "cannot open the audio", ret); return 0; }
    return (jlong)(intptr_t)r;
}

// Up to max 16-bit samples into dst (direct, native byte order); 0 at the end.
JNI(jint, arRead)(JNIEnv *env, jobject thiz, jlong h, jobject dst, jint max) {
    (void)thiz;
    int16_t *p = buffer_at_least(env, dst, (jlong)max * 2);
    if (!p) return 0;
    int ret = amv_ar_read((AmvAudioReader *)(intptr_t)h, p, max);
    if (ret < 0) { throw_av(env, "audio decoding", ret); return 0; }
    return ret;
}

JNI(void, arSeek)(JNIEnv *env, jobject thiz, jlong h, jlong us) {
    (void)thiz;
    int ret = amv_ar_seek((AmvAudioReader *)(intptr_t)h, us);
    if (ret < 0) throw_av(env, "audio seek", ret);
}

JNI(void, arSeekSample)(JNIEnv *env, jobject thiz, jlong h, jlong sample, jlong preroll) {
    (void)thiz;
    int ret = amv_ar_seek_sample((AmvAudioReader *)(intptr_t)h, sample, preroll);
    if (ret < 0) throw_av(env, "audio seek", ret);
}

// stats: decode errors, gaps, gap samples, overlaps, overlap samples, discontinuities,
// limited samples, output samples, peak (input, per million of full scale).
JNI(void, arStats)(JNIEnv *env, jobject thiz, jlong h, jlongArray stats) {
    (void)thiz;
    AmvAudioStats s;
    amv_ar_stats((AmvAudioReader *)(intptr_t)h, &s);
    jlong v[9] = {s.decode_errors, s.gaps, s.gap_samples, s.overlaps, s.overlap_samples, s.discontinuities,
                  s.limited_samples, s.output_samples, (jlong)(s.peak_in * 1e6)};
    (*env)->SetLongArrayRegion(env, stats, 0, 9, v);
}

JNI(jstring, arDownmix)(JNIEnv *env, jobject thiz, jlong h) {
    (void)thiz;
    return (*env)->NewStringUTF(env, amv_ar_downmix((AmvAudioReader *)(intptr_t)h));
}

JNI(void, arClose)(JNIEnv *env, jobject thiz, jlong h) {
    (void)env; (void)thiz;
    AmvAudioReader *r = (AmvAudioReader *)(intptr_t)h;
    amv_ar_close(&r);
}
