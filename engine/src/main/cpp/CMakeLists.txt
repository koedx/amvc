# libamvc.so: amvc's native code, with FFmpeg and dav1d linked in statically.
# The static libraries come from engine/ffmpeg/build.sh (prefix passed as AMVC_NATIVE_DIR).
cmake_minimum_required(VERSION 3.22.1)
project(amvc C)

set(AMVC_NATIVE_DIR "" CACHE PATH "Output of engine/ffmpeg/build.sh (contains one folder per ABI)")
set(prefix "${AMVC_NATIVE_DIR}/${ANDROID_ABI}")
if(NOT EXISTS "${prefix}/lib/libavcodec.a")
  message(FATAL_ERROR "FFmpeg for ${ANDROID_ABI} not found in ${prefix}. Run engine/ffmpeg/build.sh first.")
endif()

add_library(amvc SHARED amvc_jni.c media_jni.c amv_encoders.c storage.c scale.c decode.c)
target_include_directories(amvc PRIVATE "${prefix}/include")
target_compile_options(amvc PRIVATE -O2 -Wall -Wextra -fvisibility=hidden)

# Link order matters for static libraries: users before what they use.
target_link_libraries(amvc PRIVATE
  "${prefix}/lib/libavformat.a"
  "${prefix}/lib/libavcodec.a"
  "${prefix}/lib/libswresample.a"
  "${prefix}/lib/libavutil.a"
  "${prefix}/lib/libdav1d.a"
  z m log)

set(version_script "${CMAKE_CURRENT_SOURCE_DIR}/libamvc.map")
target_link_options(amvc PRIVATE
  -Wl,--gc-sections                       # drop unreferenced FFmpeg code
  -Wl,--exclude-libs,ALL                  # nothing from the static libraries is exported
  -Wl,--version-script=${version_script}  # export only the JNI entry points
  -Wl,-z,text                             # fail the link on text relocations (Android refuses them)
  -Wl,-z,max-page-size=16384              # 16 KB page alignment for newer arm64 devices
  -Wl,--no-undefined)
set_property(TARGET amvc APPEND PROPERTY LINK_DEPENDS "${version_script}")
