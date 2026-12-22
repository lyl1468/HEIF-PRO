cmake_minimum_required(VERSION 3.22.1)

project(heifviewer CXX)

# 预编译 FFmpeg 的位置：app/src/main/cpp/ffmpeg/<ABI>/{include,lib}
set(FFMPEG_ROOT ${CMAKE_SOURCE_DIR}/ffmpeg/${ANDROID_ABI})

if (NOT EXISTS ${FFMPEG_ROOT}/lib/libavcodec.a)
    message(FATAL_ERROR
        "找不到 ${FFMPEG_ROOT}/lib/libavcodec.a\n"
        "请先执行 tools/build_ffmpeg_android.sh 生成 FFmpeg 静态库，"
        "并把产物放到 app/src/main/cpp/ffmpeg/<ABI>/ 下。")
endif ()

add_library(heifviewer SHARED heif_jni.cpp)

target_include_directories(heifviewer PRIVATE ${FFMPEG_ROOT}/include)

target_compile_options(heifviewer PRIVATE -O2 -fvisibility=hidden)

# 静态链接顺序很重要：avformat -> avcodec -> swscale -> avutil
target_link_libraries(heifviewer
    ${FFMPEG_ROOT}/lib/libavformat.a
    ${FFMPEG_ROOT}/lib/libavcodec.a
    ${FFMPEG_ROOT}/lib/libswscale.a
    ${FFMPEG_ROOT}/lib/libavutil.a
    jnigraphics
    android
    log
    z
    m)