// 苹果 HEIC 增益图专用：单通道（chroma_format_idc=0）HEVC 解码。
// Android 自带的 ImageDecoder / MediaCodec 都不支持单通道 HEVC（实测硬解报
// -2147483648、软解 c2.android.hevc.decoder 同样失败），所以这里自带一份
// 最小 FFmpeg（只开 hevc 解码器），直接吃 Annex-B 码流。

#include <jni.h>
#include <android/log.h>
#include <cstring>
#include <vector>

extern "C" {
#include "libavcodec/avcodec.h"
#include "libavutil/frame.h"
#include "libavutil/imgutils.h"
}

#define TAG "HevcMono"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

// 返回：前 8 字节 = 宽(int LE) + 高(int LE)，其后是逐像素灰度
jbyteArray makeResult(JNIEnv *env, int w, int h, const uint8_t *src, int stride) {
    if (w <= 0 || h <= 0) return nullptr;
    const int n = w * h;
    std::vector<uint8_t> out(8 + n);
    out[0] = (uint8_t) (w & 0xFF);
    out[1] = (uint8_t) ((w >> 8) & 0xFF);
    out[2] = (uint8_t) ((w >> 16) & 0xFF);
    out[3] = (uint8_t) ((w >> 24) & 0xFF);
    out[4] = (uint8_t) (h & 0xFF);
    out[5] = (uint8_t) ((h >> 8) & 0xFF);
    out[6] = (uint8_t) ((h >> 16) & 0xFF);
    out[7] = (uint8_t) ((h >> 24) & 0xFF);
    for (int y = 0; y < h; y++) {
        memcpy(out.data() + 8 + y * w, src + (size_t) y * stride, w);
    }
    jbyteArray arr = env->NewByteArray((jsize) out.size());
    if (arr == nullptr) return nullptr;
    env->SetByteArrayRegion(arr, 0, (jsize) out.size(), (const jbyte *) out.data());
    return arr;
}

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_heifviewer_HevcMono_decodeTile(JNIEnv *env, jclass, jbyteArray data, jint hintW, jint hintH) {
    if (data == nullptr) return nullptr;
    const jsize len = env->GetArrayLength(data);
    if (len <= 0) return nullptr;
    std::vector<uint8_t> buf((size_t) len);
    env->GetByteArrayRegion(data, 0, len, (jbyte *) buf.data());

    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
    if (codec == nullptr) {
        LOGW("没有 hevc 解码器");
        return nullptr;
    }
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (ctx == nullptr) return nullptr;
    ctx->thread_count = 1;
    if (avcodec_open2(ctx, codec, nullptr) < 0) {
        LOGW("avcodec_open2 失败");
        avcodec_free_context(&ctx);
        return nullptr;
    }

    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    jbyteArray out = nullptr;
    if (pkt != nullptr && frame != nullptr) {
        if (av_new_packet(pkt, (int) buf.size()) == 0) {
            memcpy(pkt->data, buf.data(), buf.size());
            int sr = avcodec_send_packet(ctx, pkt);
            LOGW("send=%d size=%d", sr, (int) pkt->size);
            if (sr == 0) {
                avcodec_send_packet(ctx, nullptr); // 单帧就冲一下，避免卡在 EAGAIN
                int rr;
                while ((rr = avcodec_receive_frame(ctx, frame)) == 0) {
                    const int w = frame->width > 0 ? frame->width : hintW;
                    const int h = frame->height > 0 ? frame->height : hintH;
                    if (frame->data[0] != nullptr && w > 0 && h > 0) {
                        out = makeResult(env, w, h, frame->data[0], frame->linesize[0]);
                    }
                    av_frame_unref(frame);
                    if (out != nullptr) break;
                }
                LOGW("receive 结束 rr=%d", rr);
            } else {
                LOGW("send_packet 失败");
            }
            av_packet_unref(pkt);
        }
    }
    if (out == nullptr) LOGW("没有解出画面 %dx%d", hintW, hintH);
    if (pkt != nullptr) av_packet_free(&pkt);
    if (frame != nullptr) av_frame_free(&frame);
    avcodec_free_context(&ctx);
    return out;
}
