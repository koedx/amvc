#!/usr/bin/env python3
"""Generate amvc's input test clips: one clip per codec/format family, plus edge cases.

Every clip is cut from one public-domain source (NASA's ISS 4K RED camera footage, 2015) and
re-encoded, so only the format changes between clips. Each picture carries its clip id in large
type at the top centre and a white square at the bottom centre that flashes for 0.1 s once a
second. The audio is synthetic: a 1 kHz beep at each flash. In layouts with a centre channel the
beep is on the centre channel only, and the other channels carry quiet low tones, so a downmix
that drops the centre loses the beep.

Two tiers:
  D  decoder clips, published as separate files: what the decoders and the speed of each format
     family look like on a device (30 s each, 15 s at 2160p).
  E  edge cases, packed into one tar: rotation, aspect ratios, frame rates, colour range, track
     layouts, audio codecs, damaged files, file names (10 s each).

Outputs in --out: the D clips, amvc-testclips-edge.tar, testclips.md (what each clip checks),
testclips.json, files.txt (asset names, one per line) and SHA256SUMS.

Requires an ffmpeg built with libx264, libx265, libsvtav1, libvpx, libxvid, libmp3lame, libopus,
libvorbis and libzimg (Ubuntu 24.04's ffmpeg has them), and the DejaVu fonts.
Usage: make_testclips.py [--out DIR] [--source FILE] [--only ID[,ID...]] [--quick]
"""

import argparse
import hashlib
import json
import random
import shutil
import subprocess
import sys
import tarfile
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

SOURCE_URL = "https://svs.gsfc.nasa.gov/vis/a030000/a030600/a030623/iss_red_camera_2015_3840x1920.mp4"
SOURCE_SHA256 = "88953190e1cb3c08fff761648b5016deb00354bd977fd8f3b7ba2f451ff5adfa"
SOURCE_CREDIT = ("NASA Scientific Visualization Studio, 'Ultra-High-Definition Video from the "
                 "International Space Station' (svs.gsfc.nasa.gov/30623), public domain")

D_START, D_SECONDS, D_SECONDS_4K = 23.0, 30, 15   # 23-53 s holds four scene cuts
E_START, E_SECONDS = 48.0, 10                     # the Dragon capsule shot
EDGE_TAR = "amvc-testclips-edge.tar"

FONT_CANDIDATES = [
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    "/usr/share/fonts/dejavu/DejaVuSans-Bold.ttf",
]

# Channel names of ffmpeg's layouts, in order.
LAYOUTS = {
    "mono": ["FC"],
    "stereo": ["FL", "FR"],
    "5.1": ["FL", "FR", "FC", "LFE", "BL", "BR"],
    "7.1": ["FL", "FR", "FC", "LFE", "BL", "BR", "SL", "SR"],
}
BED_HZ = {"FL": 220, "FR": 247, "LFE": 55, "BL": 165, "BR": 175, "SL": 196, "SR": 208}

# Picture crops taken from the 3840x1920 (2:1) source.
CROPS = {
    "16:9": "crop=w=trunc(ih*16/9/2)*2:h=ih",
    "4:3": "crop=w=trunc(ih*4/3/2)*2:h=ih",
    "9:16": "crop=w=trunc(ih*9/16/2)*2:h=ih",
    "2.40": "crop=w=iw:h=trunc(iw/2.4/2)*2",
}

X264_1080 = ["-c:v", "libx264", "-preset", "slow", "-profile:v", "high", "-level:v", "4.1"]
EDGE_H264 = ["-c:v", "libx264", "-preset", "medium", "-b:v", "1M", "-maxrate", "2M", "-bufsize", "2M"]
AAC2 = {"layout": "stereo", "rate": 48000, "args": ["-c:a", "aac", "-b:a", "128k"]}
TINY = (320, 180)


@dataclass
class Clip:
    id: str
    name: str                    # file name without the id prefix
    tests: str                   # what the clip exercises
    check: str                   # what to look for when converting it
    size: tuple | None = (1920, 1080)
    crop: str = "16:9"
    sar: str = "1"
    fps: str | None = "24000/1001"
    pix: str = "yuv420p"
    vargs: list = field(default_factory=list)   # video encoder arguments; empty = no video
    audio: list = field(default_factory=list)   # dicts: layout, rate, args, [kind, title, lang, default]
    mux: list = field(default_factory=list)     # extra output arguments
    pre: str = ""                # colour conversion, applied after the overlay
    post: str = ""               # filters after the overlay (interlacing, padding, transposing)
    seconds: float = D_SECONDS
    start: float = D_START
    rotate: int | None = None    # display rotation tag (counter-clockwise degrees)
    damage: str = ""             # truncate60, moovcut, corrupt
    expect: dict = field(default_factory=dict)  # ffprobe fields the result must have
    cover_art: bool = False
    subs: bool = False
    audio_offset: float = 0.0
    filename: str = ""           # set when the name is not "<id>_<name>"

    @property
    def tier(self) -> str:
        return self.id[0]

    @property
    def file(self) -> str:
        return self.filename or f"{self.id}_{self.name}"


def clips() -> list[Clip]:
    hdr10 = ("hdr10=1:repeat-headers=1:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:"
             "master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1):"
             "max-cll=1000,400")
    # SDR BT.709 to linear light, then to BT.2020 with PQ (SDR white at 203 nits) or HLG.
    to_linear = ("setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv,"
                 "zscale=t=linear:npl=100,format=gbrpf32le,")
    to_pq = to_linear + "zscale=p=bt2020:t=smpte2084:m=bt2020nc:r=tv:npl=203"
    to_hlg = to_linear + "zscale=p=bt2020:t=arib-std-b67:m=bt2020nc:r=tv"
    pq_tags = ["-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc"]
    hlg_tags = ["-color_primaries", "bt2020", "-color_trc", "arib-std-b67", "-colorspace", "bt2020nc"]
    interlace = "fps=60000/1001,tinterlace=mode=interleave_top,setfield=tff"
    il_args = ["-flags", "+ildct+ilme", "-field_order", "tt"]

    D = [
        Clip("D01", "h264_360p.mp4", "H.264 8-bit 640x360, small web download",
             "cheapest common source", size=(640, 360),
             vargs=["-c:v", "libx264", "-preset", "medium", "-b:v", "700k"],
             audio=[{"layout": "stereo", "rate": 44100, "args": ["-c:a", "aac", "-b:a", "96k"]}],
             mux=["-movflags", "+faststart"], expect={"codec_name": "h264", "width": 640}),
        Clip("D02", "h264_720p.mkv", "H.264 8-bit 1280x720 at about 1 Mbps, like a small TV rip",
             "baseline: should match the tablet's earlier 720p measurements", size=(1280, 720),
             vargs=["-c:v", "libx264", "-preset", "medium", "-refs", "2", "-b:v", "1M",
                    "-maxrate", "2M", "-bufsize", "4M"],
             audio=[AAC2], expect={"codec_name": "h264", "width": 1280}),
        Clip("D03", "h264_1080p_eac3.mkv", "H.264 8-bit 1080p at 5 Mbps with E-AC-3 5.1, like a WEB-DL",
             "hardware H.264 at 1080p; 5.1 downmix keeps the centre channel (beep audible)",
             vargs=X264_1080 + ["-b:v", "5M", "-maxrate", "8M", "-bufsize", "10M"],
             audio=[{"layout": "5.1", "rate": 48000, "args": ["-c:a", "eac3", "-b:a", "640k"]}],
             expect={"codec_name": "h264", "width": 1920}),
        Clip("D04", "h264_hi10p_1080p.mkv", "H.264 High 10 (10-bit), common in anime rips, with FLAC",
             "no hardware decoder anywhere: software path", pix="yuv420p10le",
             vargs=["-c:v", "libx264", "-preset", "slow", "-profile:v", "high10", "-b:v", "4M",
                    "-maxrate", "6M", "-bufsize", "8M"],
             audio=[{"layout": "stereo", "rate": 48000, "args": ["-c:a", "flac"]}],
             expect={"codec_name": "h264", "profile": "High 10", "pix_fmt": "yuv420p10le"}),
        Clip("D05", "hevc_1080p.mkv", "HEVC Main (8-bit) 1080p",
             "hardware HEVC", vargs=["-c:v", "libx265", "-preset", "medium", "-b:v", "2500k"],
             audio=[AAC2], expect={"codec_name": "hevc", "profile": "Main", "pix_fmt": "yuv420p"}),
        Clip("D06", "hevc_main10_1080p.mkv", "HEVC Main 10 1080p with AAC 5.1, like common x265 rips",
             "the tablet's hardware HEVC fails on 10-bit: software path; downmix keeps the centre",
             pix="yuv420p10le", vargs=["-c:v", "libx265", "-preset", "medium", "-b:v", "2500k"],
             audio=[{"layout": "5.1", "rate": 48000, "args": ["-c:a", "aac", "-b:a", "384k"]}],
             expect={"codec_name": "hevc", "profile": "Main 10", "pix_fmt": "yuv420p10le"}),
        Clip("D07", "hevc_main10_hdr10_2160p.mkv",
             "HEVC Main 10 HDR10 (PQ, BT.2020) 3840x2160 with E-AC-3 5.1, like a 4K remux",
             "4K software decode speed; HDR shown with sensible brightness and colour, not washed out",
             size=(3840, 2160), seconds=D_SECONDS_4K, pre=to_pq, pix="yuv420p10le",
             vargs=["-c:v", "libx265", "-preset", "fast", "-b:v", "15M", "-x265-params", hdr10] + pq_tags,
             audio=[{"layout": "5.1", "rate": 48000, "args": ["-c:a", "eac3", "-b:a", "640k"]}],
             expect={"codec_name": "hevc", "width": 3840, "color_transfer": "smpte2084"}),
        Clip("D08", "vp9_1080p.webm", "VP9 profile 0 1080p with Opus, like YouTube",
             "hardware VP9", vargs=["-c:v", "libvpx-vp9", "-b:v", "2500k", "-deadline", "good",
                                    "-cpu-used", "4", "-row-mt", "1", "-tile-columns", "2"],
             audio=[{"layout": "stereo", "rate": 48000, "args": ["-c:a", "libopus", "-b:a", "128k"]}],
             expect={"codec_name": "vp9", "pix_fmt": "yuv420p"}),
        Clip("D09", "vp9_10bit_1080p.webm", "VP9 profile 2 (10-bit) 1080p with Opus",
             "10-bit VP9: hardware support unknown", pix="yuv420p10le",
             vargs=["-c:v", "libvpx-vp9", "-profile:v", "2", "-b:v", "2500k", "-deadline", "good",
                    "-cpu-used", "4", "-row-mt", "1", "-tile-columns", "2"],
             audio=[{"layout": "stereo", "rate": 48000, "args": ["-c:a", "libopus", "-b:a", "128k"]}],
             expect={"codec_name": "vp9", "pix_fmt": "yuv420p10le"}),
        Clip("D10", "av1_1080p.mp4", "AV1 8-bit 1080p in MP4 with AAC",
             "no hardware AV1 on the tablet: software path (dav1d or c2.android.av1)",
             vargs=["-c:v", "libsvtav1", "-preset", "8", "-b:v", "2M"],
             audio=[AAC2], mux=["-movflags", "+faststart"],
             expect={"codec_name": "av1", "pix_fmt": "yuv420p"}),
        Clip("D11", "av1_10bit_1080p.mkv", "AV1 10-bit 1080p with Opus 5.1, like modern AV1 rips",
             "software path at 1080p 10-bit; downmix keeps the centre", pix="yuv420p10le",
             vargs=["-c:v", "libsvtav1", "-preset", "8", "-b:v", "2M"],
             audio=[{"layout": "5.1", "rate": 48000, "args": ["-c:a", "libopus", "-b:a", "256k"]}],
             expect={"codec_name": "av1", "pix_fmt": "yuv420p10le"}),
        Clip("D12", "av1_10bit_2160p.mkv", "AV1 10-bit 3840x2160",
             "worst case: 4K software decode on a 32-bit ARM", size=(3840, 2160),
             seconds=D_SECONDS_4K, pix="yuv420p10le",
             vargs=["-c:v", "libsvtav1", "-preset", "8", "-b:v", "8M"],
             audio=[{"layout": "stereo", "rate": 48000, "args": ["-c:a", "libopus", "-b:a", "128k"]}],
             expect={"codec_name": "av1", "width": 3840, "pix_fmt": "yuv420p10le"}),
        Clip("D13", "mpeg2_dvd_ntsc.vob",
             "MPEG-2 interlaced 720x480 anamorphic 16:9 (SAR 32:27) with AC-3 5.1 in a DVD program stream",
             "deinterlacing, anamorphic aspect (picture must not look squeezed), MPEG-PS demux",
             size=(720, 480), sar="32/27", fps=None, post=interlace,
             vargs=["-c:v", "mpeg2video", "-b:v", "6M", "-maxrate", "9M", "-bufsize", "1835k",
                    "-g", "15", "-alternate_scan", "1"] + il_args + ["-aspect", "16:9"],
             audio=[{"layout": "5.1", "rate": 48000, "args": ["-c:a", "ac3", "-b:a", "448k"]}],
             mux=["-f", "dvd", "-muxrate", "10080k", "-packetsize", "2048"],
             expect={"codec_name": "mpeg2video", "field_order": "tt"}),
        Clip("D14", "xvid_640x352.avi", "MPEG-4 Part 2 (Xvid) 640x352 with MP3 in AVI, like an old DivX/Xvid rip",
             "MPEG-4 ASP decode, AVI demux", size=(640, 352), fps="25",
             vargs=["-c:v", "libxvid", "-b:v", "1200k", "-vtag", "XVID"],
             audio=[{"layout": "stereo", "rate": 48000, "args": ["-c:a", "libmp3lame", "-b:a", "128k"]}],
             expect={"codec_name": "mpeg4"}),
        Clip("D15", "wmv8_640x360.wmv", "Windows Media Video 8 with WMA 2 in ASF",
             "software-only legacy codec (no hardware decoder)", size=(640, 360), fps="25",
             vargs=["-c:v", "wmv2", "-b:v", "1M"],
             audio=[{"layout": "stereo", "rate": 44100, "args": ["-c:a", "wmav2", "-b:a", "128k"]}],
             expect={"codec_name": "wmv2"}),
        Clip("D16", "h263_qcif.3gp", "H.263 176x144 at 15 fps with mono AAC in 3GP, like an old phone video",
             "tiny source: upscaled, not stretched", size=(176, 144), crop="4:3", sar="12/11", fps="15",
             vargs=["-c:v", "h263", "-b:v", "128k"],
             audio=[{"layout": "mono", "rate": 16000, "args": ["-c:a", "aac", "-b:a", "32k"]}],
             expect={"codec_name": "h263", "width": 176}),
        Clip("D17", "mjpeg_640x480.avi", "Motion JPEG 640x480 30 fps with 8-bit PCM, like a digital camera",
             "MJPEG decode (full-range YUV), 4:3 aspect", size=(640, 480), crop="4:3", fps="30",
             pix="yuvj420p", seconds=10, vargs=["-c:v", "mjpeg", "-q:v", "8"],
             audio=[{"layout": "mono", "rate": 11025, "args": ["-c:a", "pcm_u8"]}],
             expect={"codec_name": "mjpeg"}),
        Clip("D18", "vp8_640x360.webm", "VP8 640x360 with Vorbis, like early WebM",
             "hardware or software VP8", size=(640, 360), fps="25",
             vargs=["-c:v", "libvpx", "-b:v", "1M", "-deadline", "good", "-cpu-used", "4"],
             audio=[{"layout": "stereo", "rate": 44100, "args": ["-c:a", "libvorbis", "-q:a", "4"]}],
             expect={"codec_name": "vp8"}),
        Clip("D19", "h264_1080i_broadcast.ts",
             "H.264 1080i 29.97 (top field first) with AC-3 in MPEG-TS, like a TV recording",
             "deinterlacing; transport stream with a non-zero start time", fps=None, post=interlace,
             vargs=X264_1080 + ["-level:v", "4.0", "-b:v", "8M", "-maxrate", "10M", "-bufsize", "10M"] + il_args,
             audio=[{"layout": "stereo", "rate": 48000, "args": ["-c:a", "ac3", "-b:a", "192k"]}],
             expect={"codec_name": "h264", "field_order": "tt"}),
    ]

    E = [
        Clip("E01", "portrait_rotated_tag.mp4",
             "Phone video: frames stored 1280x720, display-rotation tag of 90 degrees (portrait)",
             "picture upright (label reads normally), pillarboxed", size=(720, 1280), crop="9:16",
             post="transpose=clock", rotate=90, vargs=EDGE_H264, audio=[AAC2],
             mux=["-movflags", "+faststart"], expect={"width": 1280, "height": 720}),
        Clip("E02", "portrait_native.mp4", "Portrait frames 720x1280 with no rotation tag",
             "picture upright, pillarboxed", size=(720, 1280), crop="9:16", vargs=EDGE_H264,
             audio=[AAC2], mux=["-movflags", "+faststart"], expect={"width": 720, "height": 1280}),
        Clip("E03", "anamorphic_hdv_1440x1080.mkv", "1440x1080 with SAR 4:3 (displays as 16:9), like HDV",
             "picture not squeezed: same shapes as D03", size=(1440, 1080), sar="4/3", vargs=EDGE_H264,
             audio=[AAC2], expect={"width": 1440, "sample_aspect_ratio": "4:3"}),
        Clip("E04", "letterboxed_in_16x9.mp4", "2.40:1 picture with black bars baked into a 1920x1080 frame",
             "how baked-in bars are handled (cropped or kept)", size=(1920, 800), crop="2.40",
             post="pad=1920:1080:0:140:black", vargs=EDGE_H264, audio=[AAC2],
             mux=["-movflags", "+faststart"], expect={"height": 1080}),
        Clip("E05", "scope_1920x800.mkv", "2.40:1 picture stored at 1920x800 (no bars)",
             "wide source: letterbox inside the window", size=(1920, 800), crop="2.40",
             vargs=EDGE_H264, audio=[AAC2], expect={"height": 800}),
        Clip("E06", "vfr_phone.mkv", "Variable frame rate: irregular frame gaps (as phones record)",
             "frame-rate conversion by timestamp (D-017); flash and beep stay in sync", size=(854, 480),
             fps=None, post="select='not(eq(mod(n\\,7)\\,3))*not(eq(mod(n\\,11)\\,5))*not(eq(mod(n\\,13)\\,8))'",
             vargs=EDGE_H264 + ["-fps_mode", "vfr"], audio=[AAC2], expect={"codec_name": "h264"}),
        Clip("E07", "film_23.976.mkv", "23.976 fps", "frame-rate conversion to 25 fps", size=(854, 480),
             fps="24000/1001", vargs=EDGE_H264, audio=[AAC2], expect={"r_frame_rate": "24000/1001"}),
        Clip("E08", "smooth_59.94.mp4", "59.94 fps", "frame-rate conversion drops frames before any work",
             size=(854, 480), fps="60000/1001", vargs=EDGE_H264, audio=[AAC2],
             mux=["-movflags", "+faststart"], expect={"r_frame_rate": "60000/1001"}),
        Clip("E09", "full_range.mp4", "Full-range (0-255) YUV H.264, as from phones and screen recorders",
             "levels: blacks not grey, whites not clipped (compare with E05)", size=(854, 480),
             pix="yuvj420p", vargs=EDGE_H264 + ["-color_range", "pc"], audio=[AAC2],
             mux=["-movflags", "+faststart"], expect={"color_range": "pc"}),
        Clip("E10", "no_audio.mkv", "Video with no audio stream",
             "converts with silent audio, does not fail", size=(854, 480), vargs=EDGE_H264, audio=[],
             expect={"codec_name": "h264"}),
        Clip("E11", "audio_only.m4a", "Audio file with no video stream",
             "rejected with a clear message, or converted with a black picture", size=None,
             vargs=[], audio=[{"layout": "stereo", "rate": 44100, "args": ["-c:a", "aac", "-b:a", "128k"]}],
             expect={"codec_name": "aac"}),
        Clip("E12", "mp3_with_cover_art.mp3", "MP3 with embedded cover art (a one-frame attached picture)",
             "not treated as a one-frame video; rejected or converted with a still picture", size=(500, 500),
             crop="4:3", vargs=[], cover_art=True,
             audio=[{"layout": "stereo", "rate": 44100, "args": ["-c:a", "libmp3lame", "-b:a", "128k"]}],
             expect={"codec_name": "mp3"}),
        Clip("E13", "multi_audio_tracks.mkv",
             "Three audio tracks: 1 English commentary (stereo, not default, no beep), 2 English main "
             "(5.1, default), 3 Spanish (stereo, not default)",
             "picks the default track (beep audible, no 300 Hz hum)", size=(854, 480), vargs=EDGE_H264,
             audio=[{"layout": "stereo", "rate": 48000, "args": ["-c:a", "aac", "-b:a", "96k"],
                     "kind": "commentary", "title": "Commentary", "lang": "eng", "default": False},
                    {"layout": "5.1", "rate": 48000, "args": ["-c:a", "ac3", "-b:a", "384k"],
                     "title": "Main 5.1", "lang": "eng", "default": True},
                    {"layout": "stereo", "rate": 48000, "args": ["-c:a", "aac", "-b:a", "96k"],
                     "kind": "commentary", "title": "Espanol", "lang": "spa", "default": False}],
             expect={"codec_name": "h264"}),
        Clip("E14", "subtitles_and_fonts.mkv",
             "SRT, styled ASS and a forced SRT track, plus an attached font",
             "subtitle and attachment streams ignored without error", size=(854, 480), vargs=EDGE_H264,
             audio=[AAC2], subs=True, expect={"codec_name": "h264"}),
        Clip("E15", "audio_starts_late.mkv", "Audio track starts 1.0 s after the video",
             "flash and beep stay in sync (silence for the first second)", size=(854, 480),
             vargs=EDGE_H264, audio=[AAC2], audio_offset=1.0, expect={"codec_name": "h264"}),
        Clip("E16", "odd_size_718x402.mkv", "Odd frame size 718x402 (not a multiple of 4 or 16)",
             "no green edge or skew from plane strides or padding", size=(718, 402), vargs=EDGE_H264,
             audio=[AAC2], expect={"width": 718, "height": 402}),
        Clip("E17", "tiny_128x96.mp4", "128x96 source, smaller than the output frame",
             "upscaled to fit the window", size=(128, 96), crop="4:3",
             vargs=EDGE_H264[:4] + ["-b:v", "150k"], audio=[AAC2],
             mux=["-movflags", "+faststart"], expect={"width": 128}),
        Clip("E18", "iphone_hevc_hlg_portrait.mov",
             "iPhone-style video: HEVC Main 10, HLG, BT.2020, 'hvc1' tag in MOV, portrait by rotation tag",
             "software HEVC 10-bit, HLG shown sensibly, picture upright", size=(1080, 1920), crop="9:16",
             pre=to_hlg, post="transpose=clock", rotate=90, pix="yuv420p10le", fps="30",
             vargs=["-c:v", "libx265", "-preset", "fast", "-b:v", "6M", "-tag:v", "hvc1",
                    "-x265-params", "colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc"] + hlg_tags,
             audio=[{"layout": "stereo", "rate": 44100, "args": ["-c:a", "aac", "-b:a", "128k"]}],
             expect={"codec_name": "hevc", "codec_tag_string": "hvc1", "color_transfer": "arib-std-b67"}),
    ]

    def audio_clip(cid, name, what, layout, rate, args, mux=None, container_v=None):
        v = container_v or EDGE_H264[:4] + ["-b:v", "200k"]
        return Clip(cid, name, what, "decodes; " + ("downmix keeps the centre (beep audible)"
                                                    if len(LAYOUTS[layout]) > 2 else "beep audible"),
                    size=TINY, vargs=v, audio=[{"layout": layout, "rate": rate, "args": args}],
                    mux=mux or [], expect={})

    E += [
        audio_clip("E19", "audio_ac3_5.1.mkv", "AC-3 5.1 (Dolby Digital)", "5.1", 48000,
                   ["-c:a", "ac3", "-b:a", "448k"]),
        audio_clip("E20", "audio_dts_5.1.mkv", "DTS 5.1", "5.1", 48000,
                   ["-c:a", "dca", "-strict", "-2", "-b:a", "768k"]),
        audio_clip("E21", "audio_truehd_5.1.mkv", "Dolby TrueHD 5.1 (lossless)", "5.1", 48000,
                   ["-c:a", "truehd", "-strict", "-2"]),
        audio_clip("E22", "audio_flac_7.1_96k.mkv", "FLAC 7.1 at 96 kHz, 24-bit", "7.1", 96000,
                   ["-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24"]),
        audio_clip("E23", "audio_pcm24_96k.mov", "PCM 24-bit stereo at 96 kHz in MOV", "stereo", 96000,
                   ["-c:a", "pcm_s24le"]),
        audio_clip("E24", "audio_vorbis_5.1.webm", "Vorbis 5.1 with VP8 in WebM", "5.1", 48000,
                   ["-c:a", "libvorbis", "-q:a", "4"],
                   container_v=["-c:v", "libvpx", "-b:v", "200k", "-deadline", "good", "-cpu-used", "5"]),
        audio_clip("E25", "audio_mp2.ts", "MPEG-1 Layer II stereo with MPEG-2 video in MPEG-TS (DVB)",
                   "stereo", 48000, ["-c:a", "mp2", "-b:a", "192k"],
                   container_v=["-c:v", "mpeg2video", "-b:v", "500k"]),
        audio_clip("E26", "audio_aac_7.1.mp4", "AAC-LC 7.1", "7.1", 48000, ["-c:a", "aac", "-b:a", "448k"],
                   mux=["-movflags", "+faststart"]),
        audio_clip("E27", "audio_aac_mono_22k.mp4", "AAC-LC mono at 22.05 kHz (AMV's own rate)",
                   "mono", 22050, ["-c:a", "aac", "-b:a", "48k"], mux=["-movflags", "+faststart"]),
        audio_clip("E28", "audio_opus_7.1.mkv", "Opus 7.1", "7.1", 48000,
                   ["-c:a", "libopus", "-b:a", "320k"]),
        audio_clip("E29", "audio_alac.m4v", "Apple Lossless stereo in MP4", "stereo", 44100,
                   ["-c:a", "alac"], mux=["-f", "mp4"]),
        Clip("E30", "damaged_truncated.mkv", "Matroska file cut off at 60% (an interrupted download)",
             "converts what is there, or fails cleanly with a message; never hangs or crashes",
             size=(854, 480), vargs=EDGE_H264, audio=[AAC2], damage="truncate60"),
        Clip("E31", "damaged_no_moov.mp4", "MP4 with its index (moov) at the end, cut off before it",
             "unreadable: fails cleanly with a message", size=(854, 480), vargs=EDGE_H264,
             audio=[AAC2], damage="moovcut"),
        Clip("E32", "damaged_corrupt_middle.ts", "MPEG-TS with 64 KB of garbage in the middle",
             "decoder errors are skipped; conversion continues past them", size=(854, 480),
             vargs=EDGE_H264, audio=[AAC2], damage="corrupt"),
        Clip("E33", "unicode_name.mkv", "File name with accents, CJK, an emoji, a dash, spaces and brackets",
             "file found, read and output named correctly", size=(854, 480), vargs=EDGE_H264,
             audio=[AAC2], filename="E33 ünïcödé 日本語 🚀 — test (1).mkv", expect={"codec_name": "h264"}),
    ]
    for c in E:
        c.start, c.seconds = E_START, E_SECONDS
        if c.fps == "24000/1001" and c.id not in ("E07",):
            c.fps = "25"
    return D + E


# --------------------------------------------------------------------------------------------

def run(cmd: list[str]):
    print("+ " + " ".join(cmd), flush=True)
    subprocess.run(cmd, check=True)


def font_path() -> str:
    for f in FONT_CANDIDATES:
        if Path(f).exists():
            return f
    sys.exit("DejaVuSans-Bold.ttf not found (install fonts-dejavu-core)")


def fetch_source(path: Path) -> Path:
    if path.exists() and sha256(path) == SOURCE_SHA256:
        print(f"source ok: {path}")
        return path
    print(f"downloading {SOURCE_URL}", flush=True)
    tmp = path.with_suffix(".part")
    with urllib.request.urlopen(SOURCE_URL) as r, open(tmp, "wb") as f:
        shutil.copyfileobj(r, f, 1 << 20)
    got = sha256(tmp)
    if got != SOURCE_SHA256:
        tmp.unlink()
        sys.exit(f"source checksum mismatch: {got}")
    tmp.rename(path)
    return path


def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def video_filter(c: Clip, font: str) -> str:
    w, h = c.size
    f = ["setpts=PTS-STARTPTS"]
    if c.fps:
        f.append(f"fps={c.fps}")
    f.append(CROPS[c.crop])
    f.append(f"scale={w}:{h}:flags=lanczos")
    # Label and flash, sized from the picture height (and width for narrow frames).
    big = max(10, min(h // 7, w // 4))
    small = max(8, min(h // 18, w // 14))
    box = max(6, min(h, w) // 6)
    desc = c.name.rsplit(".", 1)[0].replace("_", " ")
    f.append(f"drawtext=fontfile={font}:text='{c.id}':fontsize={big}:fontcolor=white:"
             f"borderw={max(1, big // 12)}:bordercolor=black:x=(w-text_w)/2:y=h/20")
    if small >= 10:
        f.append(f"drawtext=fontfile={font}:text='{desc}':fontsize={small}:fontcolor=white:"
                 f"borderw=1:bordercolor=black:x=(w-text_w)/2:y=h/20+{big}+{small // 2}")
    f.append(f"drawbox=x=(iw-{box})/2:y=ih-{box}-ih/20:w={box}:h={box}:color=white:t=fill:"
             f"enable='lt(mod(t\\,1)\\,0.1)'")
    if c.pre:  # colour conversion (HDR) after the overlay, so the overlay is drawn in 8-bit SDR
        f.append(c.pre)
    if c.post:
        f.append(c.post)
    f.append(f"setsar={c.sar}")
    f.append(f"format={c.pix}")
    return ",".join(f)


def audio_source(layout: str, seconds: float, rate: int, kind: str = "", shift: float = 0.0) -> str:
    """aevalsrc graph: beep on the 'dialog' channel(s), quiet low tones elsewhere."""
    names = LAYOUTS[layout]
    t = f"(t+{shift})" if shift else "t"
    beep = f"0.5*sin(2*PI*1000*{t})*lt(mod({t},1),0.1)"
    exprs = []
    for n in names:
        if kind == "commentary":
            exprs.append(f"0.15*sin(2*PI*300*{t})")
        elif len(names) <= 2 or n == "FC":
            exprs.append(beep)
        else:
            exprs.append(f"0.06*sin(2*PI*{BED_HZ[n]}*{t})")
    layout_name = {"mono": "mono", "stereo": "stereo", "5.1": "5.1", "7.1": "7.1"}[layout]
    return f"aevalsrc='{'|'.join(exprs)}':s={rate}:c={layout_name}:d={seconds}"


SRT = """1
00:00:01,000 --> 00:00:04,000
Plain SRT subtitle, line one.

2
00:00:05,000 --> 00:00:08,000
<i>Italic</i> second line.
"""
FORCED_SRT = """1
00:00:02,000 --> 00:00:06,000
[Forced] foreign-language line
"""
ASS = """[Script Info]
ScriptType: v4.00+
PlayResX: 854
PlayResY: 480

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,DejaVu Sans,36,&H0000FFFF,&H000000FF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,2,1,2,20,20,30,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:01.00,0:00:09.00,Default,,0,0,0,,{\\pos(427,400)\\c&H00FF00&}Styled ASS line
"""


def build(c: Clip, src: Path, work: Path, out: Path, font: str, quick: bool) -> Path:
    secs = min(c.seconds, 2) if quick else c.seconds
    dest = out / c.file
    tmp = work / (c.id + Path(c.name).suffix)
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "warning", "-stats", "-y"]
    maps, meta, inputs = [], [], 0

    if c.vargs or c.cover_art:
        cmd += ["-ss", str(c.start), "-t", str(secs), "-i", str(src)]
        vin = inputs
        inputs += 1
    for i, a in enumerate(c.audio):
        if c.audio_offset:
            cmd += ["-itsoffset", str(c.audio_offset)]
        dur = secs - c.audio_offset
        cmd += ["-f", "lavfi", "-i",
                audio_source(a["layout"], dur, a["rate"], a.get("kind", ""), c.audio_offset)]
        maps += ["-map", f"{inputs}:a"]
        inputs += 1
    sub_files = []
    if c.subs:
        for name, text in (("plain.srt", SRT), ("styled.ass", ASS), ("forced.srt", FORCED_SRT)):
            p = work / name
            p.write_text(text, encoding="utf-8")
            sub_files.append(p)
            cmd += ["-i", str(p)]
            maps += ["-map", f"{inputs}:s"]
            inputs += 1

    if c.cover_art:
        # One still frame becomes the attached picture.
        cmd += ["-map", f"{vin}:v", "-frames:v", "1", "-c:v", "mjpeg",
                "-vf", f"{CROPS[c.crop]},scale={c.size[0]}:{c.size[1]},format=yuvj420p",
                "-disposition:v", "attached_pic", "-id3v2_version", "3",
                "-metadata", "title=amvc E12 cover art test", "-metadata", "artist=amvc"]
    elif c.vargs:
        cmd += ["-map", f"{vin}:v", "-vf", video_filter(c, font)] + c.vargs
    cmd += maps
    for i, a in enumerate(c.audio):
        cmd += [f"-c:a:{i}" if x == "-c:a" else (f"-b:a:{i}" if x == "-b:a" else
                (f"-q:a:{i}" if x == "-q:a" else x)) for x in a["args"]]
        if "lang" in a:
            meta += [f"-metadata:s:a:{i}", f"language={a['lang']}", f"-metadata:s:a:{i}", f"title={a['title']}",
                     f"-disposition:a:{i}", "default" if a["default"] else "0"]
    if c.subs:
        meta += ["-c:s:0", "srt", "-c:s:1", "ass", "-c:s:2", "srt",
                 "-metadata:s:s:0", "language=eng", "-metadata:s:s:1", "language=eng",
                 "-metadata:s:s:1", "title=Styled", "-metadata:s:s:2", "language=eng",
                 "-metadata:s:s:2", "title=Forced", "-disposition:s:2", "forced",
                 "-attach", font, "-metadata:s:t:0", "mimetype=font/ttf",
                 "-metadata:s:t:0", "filename=DejaVuSans-Bold.ttf"]
    cmd += meta + c.mux
    if c.audio and c.vargs and not c.audio_offset:
        cmd += ["-shortest"]
    cmd += ["-metadata", f"comment=amvc test clip {c.id}. Source: {SOURCE_CREDIT}",
            str(tmp)]
    run(cmd)

    if c.rotate is not None:
        rotated = tmp.with_name(c.id + "_rot" + tmp.suffix)
        run(["ffmpeg", "-hide_banner", "-loglevel", "warning", "-y",
             "-display_rotation:v:0", str(c.rotate), "-i", str(tmp), "-map", "0", "-c", "copy",
             "-movflags", "+faststart", str(rotated)])
        tmp.unlink()
        tmp = rotated

    data = tmp.read_bytes()
    if c.damage == "truncate60":
        data = data[: int(len(data) * 0.6)]
    elif c.damage == "moovcut":
        idx = data.rfind(b"moov")
        if idx < 0 or idx < len(data) // 2:
            sys.exit(f"{c.id}: expected moov at the end of the file")
        data = data[: idx - 4 - 4096]
    elif c.damage == "corrupt":
        rnd = random.Random(1234)
        mid = len(data) // 2
        junk = bytes(rnd.getrandbits(8) for _ in range(65536))
        data = data[:mid] + junk + data[mid + 65536:]
    dest.write_bytes(data)
    tmp.unlink()
    for p in sub_files:
        p.unlink()
    return dest


def probe(path: Path) -> dict:
    r = subprocess.run(["ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json",
                        str(path)], capture_output=True, text=True)
    return json.loads(r.stdout or "{}")


def verify(c: Clip, path: Path) -> list[str]:
    errs = []
    info = probe(path)
    streams = info.get("streams", [])
    if c.damage == "moovcut":
        if streams:
            errs.append("expected an unreadable file, but ffprobe found streams")
        return errs
    v = [s for s in streams if s["codec_type"] == "video" and not s.get("disposition", {}).get("attached_pic")]
    a = [s for s in streams if s["codec_type"] == "audio"]
    target = v[0] if (v and c.vargs) else (a[0] if a else {})
    for k, want in c.expect.items():
        got = target.get(k)
        if str(got) != str(want):
            errs.append(f"{k}: expected {want}, got {got}")
    if c.vargs and not v:
        errs.append("no video stream")
    if len(a) != len(c.audio):
        errs.append(f"expected {len(c.audio)} audio streams, found {len(a)}")
    for s, spec in zip(a, c.audio):
        if s.get("channels") != len(LAYOUTS[spec["layout"]]):
            errs.append(f"audio {s['index']}: {s.get('channels')} channels, expected "
                        f"{len(LAYOUTS[spec['layout']])}")
    if c.rotate is not None:
        sd = v[0].get("side_data_list", []) if v else []
        rot = [x.get("rotation") for x in sd if "rotation" in x]
        if not rot or abs(int(rot[0])) != c.rotate:
            errs.append(f"rotation tag: expected {c.rotate}, got {rot}")
    if not c.damage:
        r = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v?",
                            "-map", "0:a?", "-f", "null", "-"], capture_output=True, text=True)
        # The null muxer's timestamp complaints are not decoding errors.
        msgs = [m for m in r.stderr.splitlines() if m.strip() and "monotonically" not in m]
        if r.returncode != 0 or msgs:
            errs.append("decode check failed: " + " | ".join(msgs)[-300:])
    return errs


def describe(c: Clip, path: Path) -> dict:
    info = probe(path)
    out = {"id": c.id, "file": c.file, "tier": c.tier, "tests": c.tests, "check": c.check,
           "bytes": path.stat().st_size}
    vs = []
    for s in info.get("streams", []):
        t = s["codec_type"]
        if t == "video":
            pic = " (cover art)" if s.get("disposition", {}).get("attached_pic") else ""
            vs.append(f"{s['codec_name']} {s.get('profile', '')} {s.get('pix_fmt', '')} "
                      f"{s.get('width')}x{s.get('height')} SAR {s.get('sample_aspect_ratio', '1:1')} "
                      f"{s.get('r_frame_rate')}{pic}".replace("  ", " "))
        elif t == "audio":
            vs.append(f"{s['codec_name']} {s.get('channels')}ch {s.get('sample_rate')} Hz")
        else:
            vs.append(t + (" " + s.get("codec_name", "") if s.get("codec_name") else ""))
    out["streams"] = vs
    out["container"] = info.get("format", {}).get("format_name", "unreadable")
    return out


def write_manifest(out: Path, rows: list[dict]):
    (out / "testclips.json").write_text(json.dumps({"source": SOURCE_CREDIT, "source_url": SOURCE_URL,
                                                     "clips": rows}, indent=2, ensure_ascii=False))
    lines = ["# amvc test clips", "",
             f"Source picture: {SOURCE_CREDIT}. Audio is synthetic.", "",
             "Every clip shows its id at the top centre and a white square at the bottom centre that "
             "flashes with a 1 kHz beep once a second. With a centre channel, the beep is on the "
             "centre only, so a downmix that drops the centre loses it.", "",
             "D clips are separate downloads. E clips are in " + EDGE_TAR + ".", "",
             "| Id | File | Streams | Tests | Check | MB |", "|---|---|---|---|---|---|"]
    for r in rows:
        lines.append(f"| {r['id']} | `{r['file']}` | {'<br>'.join(r['streams']) or '(none readable)'} | "
                     f"{r['tests']} | {r['check']} | {r['bytes'] / 1e6:.1f} |")
    (out / "testclips.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--out", default=str(Path(__file__).parent / "out"))
    ap.add_argument("--source", default=str(Path(__file__).parent / "source.mp4"),
                    help="where the source is kept (downloaded if missing)")
    ap.add_argument("--only", help="comma-separated clip ids")
    ap.add_argument("--quick", action="store_true", help="2-second clips, for checking the script")
    args = ap.parse_args()

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    work = out / ".work"
    work.mkdir(exist_ok=True)
    src = fetch_source(Path(args.source))
    font = font_path()
    todo = clips()
    if args.only:
        want = set(args.only.split(","))
        todo = [c for c in todo if c.id in want]

    rows, failures = [], []
    for c in todo:
        print(f"\n=== {c.id} {c.file} ===", flush=True)
        path = build(c, src, work, out, font, args.quick)
        errs = verify(c, path)
        for e in errs:
            print(f"!! {c.id}: {e}", flush=True)
        if errs:
            failures.append(c.id)
        rows.append(describe(c, path))
    shutil.rmtree(work)

    edge = [r for r in rows if r["tier"] == "E"]
    if edge:
        # The tar carries its own SHA256SUMS so it can be unpacked while downloading
        # (no copy of the tar on the device) and its contents verified afterwards.
        inner = out / "SHA256SUMS.edge"
        inner.write_text("".join(f"{sha256(out / r['file'])}  {r['file']}\n" for r in edge),
                         encoding="utf-8")
        tar_path = out / EDGE_TAR
        with tarfile.open(tar_path, "w", format=tarfile.PAX_FORMAT) as tar:
            tar.add(inner, arcname="amvc-testclips-edge/SHA256SUMS")
            for r in edge:
                tar.add(out / r["file"], arcname="amvc-testclips-edge/" + r["file"])
        inner.unlink()
        for r in edge:
            (out / r["file"]).unlink()
    write_manifest(out, rows)
    assets = sorted(p.name for p in out.iterdir() if p.is_file())
    sums = [f"{sha256(out / n)}  {n}" for n in assets]
    (out / "SHA256SUMS").write_text("\n".join(sums) + "\n")
    (out / "files.txt").write_text("\n".join(assets + ["SHA256SUMS"]) + "\n")

    print("\n=== summary ===")
    for r in rows:
        print(f"{r['id']}  {r['bytes'] / 1e6:7.1f} MB  {r['file']}")
    if failures:
        sys.exit("checks failed: " + ", ".join(failures))


if __name__ == "__main__":
    main()
