# FFmpeg components enabled in libamvc.so, sourced by build.sh. FFmpeg is configured
# with --disable-everything and then only these are switched on. The input range they
# cover is listed in spec/04-engine.md (FFmpeg build) and spec/12-test-media.md.
# Bitstream filters that a decoder needs (e.g. vp9_superframe_split) are pulled in by
# configure on its own.

# AMV output (spec/02-amv-format.md).
ENCODERS=(
  amv adpcm_ima_amv
)

DECODERS=(
  # Video. AV1 goes through dav1d: FFmpeg's own AV1 decoder only fronts hardware.
  h264 hevc vp8 vp9 libdav1d
  mpeg1video mpeg2video mpeg4 msmpeg4v1 msmpeg4v2 msmpeg4v3
  h263 h263p h263i flv
  wmv1 wmv2 wmv3 vc1
  mjpeg
  # Audio.
  aac aac_latm ac3 eac3 dca truehd mlp
  mp1float mp2float mp3float
  vorbis opus flac alac
  wmav1 wmav2 wmapro
  # PCM as found in WAV, MOV, Matroska, MPEG-TS (Blu-ray) and VOB (DVD).
  pcm_u8 pcm_s8 pcm_s16le pcm_s16be pcm_s24le pcm_s24be pcm_s32le pcm_s32be
  pcm_f32le pcm_f32be pcm_f64le pcm_f64be pcm_alaw pcm_mulaw pcm_bluray pcm_dvd
)

DEMUXERS=(
  matroska mov avi asf mpegts mpegps ogg flv
  # Raw elementary streams and raw audio files (audio-only files are only probed, then skipped).
  h264 hevc m4v mpegvideo h263 vc1 mjpeg ivf obu
  aac loas ac3 eac3 dts truehd mp3 flac wav w64
)

PARSERS=(
  h264 hevc vp8 vp9 av1 mpegvideo mpeg4video h263 vc1 mjpeg
  aac aac_latm ac3 dca mlp mpegaudio vorbis opus flac
)

# MP4/Matroska H.264 and HEVC packets carry length-prefixed NAL units; MediaCodec wants
# Annex B start codes (hardware decoding fed from FFmpeg's demuxer, spec/04-engine.md).
BSFS=(
  h264_mp4toannexb hevc_mp4toannexb
)

# file: paths (all files access); fd: file descriptors from content URIs; pipe: tests.
PROTOCOLS=(
  file fd pipe
)

# Test-only ffmpeg command-line program, built beside the libraries from the same source
# and the same encoders: the reference engine/ffmpeg/check-encoders.sh compares amvc's
# encoders against, and the maker of the AMV reference files the Kotlin muxer's tests
# compare against (amv muxer). Never shipped.
CLI_DECODERS=(rawvideo pcm_s16le)
CLI_DEMUXERS=(rawvideo pcm_s16le)
CLI_MUXERS=(framemd5 amv)
CLI_FILTERS=(buffer buffersink abuffer abuffersink format aformat null anull scale aresample)
