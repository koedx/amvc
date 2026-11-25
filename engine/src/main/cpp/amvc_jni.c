// JNI entry points of libamvc.so. Kotlin side: app.softfog.amvc.engine.jni.AmvcNative.
#include <jni.h>
#include <stdio.h>

#include <dav1d/dav1d.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libswresample/swresample.h>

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
