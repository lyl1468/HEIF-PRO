#include <jni.h>
#include <cstdint>

static const float BAYER4[16] = {
        -0.46875f, 0.03125f, -0.34375f, 0.15625f,
        0.28125f, -0.21875f, 0.40625f, -0.09375f,
        -0.28125f, 0.21875f, -0.40625f, 0.09375f,
        0.46875f, -0.03125f, 0.34375f, -0.15625f
};

static inline int clamp255(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

// 16bit 打包节点: R<<32 | G<<16 | B
static inline float lutR(uint64_t v) { return (float) ((v >> 32) & 0xFFFFu); }
static inline float lutG(uint64_t v) { return (float) ((v >> 16) & 0xFFFFu); }
static inline float lutB(uint64_t v) { return (float) (v & 0xFFFFu); }

// 17³ 预览 LUT：16bit 节点 + 四面体插值 + 4×4 Bayer 抖动（行区间 [y0, y1)）
extern "C" __attribute__((visibility("default")))
void Java_com_heifviewer_ui_viewer_ToneGradingKt_applyToneLutNative(
        JNIEnv *env, jclass,
        jintArray srcArr, jintArray dstArr, jlongArray lutArr,
        jint w, jint h, jint y0, jint y1) {
    auto src = (const uint32_t *) env->GetPrimitiveArrayCritical(srcArr, nullptr);
    auto dst = (uint32_t *) env->GetPrimitiveArrayCritical(dstArr, nullptr);
    auto lut = (const uint64_t *) env->GetPrimitiveArrayCritical(lutArr, nullptr);
    if (!src || !dst || !lut) {
        if (src) env->ReleasePrimitiveArrayCritical(srcArr, (void *) src, JNI_ABORT);
        if (dst) env->ReleasePrimitiveArrayCritical(dstArr, (void *) dst, JNI_ABORT);
        if (lut) env->ReleasePrimitiveArrayCritical(lutArr, (void *) lut, JNI_ABORT);
        return;
    }
    const int start = y0 < 0 ? 0 : y0;
    const int end = y1 > h ? h : y1;
    for (int y = start; y < end; ++y) {
        const int row = y * w;
        const int by = (y & 3) << 2;
        for (int x = 0; x < w; ++x) {
            const uint32_t c = src[row + x];
            const int sr = (c >> 16) & 255;
            const int sg = (c >> 8) & 255;
            const int sb = c & 255;
            const int ri = sr >> 4;
            const int gi = sg >> 4;
            const int bi = sb >> 4;
            const float fr = (sr & 15) * (1.0f / 16.0f);
            const float fg = (sg & 15) * (1.0f / 16.0f);
            const float fb = (sb & 15) * (1.0f / 16.0f);

            const int idx = (ri * 17 + gi) * 17 + bi;
            const uint64_t c000 = lut[idx];
            const uint64_t c001 = lut[idx + 1];
            const uint64_t c010 = lut[idx + 17];
            const uint64_t c011 = lut[idx + 18];
            const uint64_t c100 = lut[idx + 289];
            const uint64_t c101 = lut[idx + 290];
            const uint64_t c110 = lut[idx + 306];
            const uint64_t c111 = lut[idx + 307];

            uint64_t v0, v1, v2, v3;
            float w0, w1, w2, w3;
            if (fr >= fg) {
                if (fg >= fb) {          // r >= g >= b
                    v0 = c000; v1 = c100; v2 = c110; v3 = c111;
                    w0 = 1.0f - fr; w1 = fr - fg; w2 = fg - fb; w3 = fb;
                } else if (fr >= fb) {   // r >= b > g
                    v0 = c000; v1 = c100; v2 = c101; v3 = c111;
                    w0 = 1.0f - fr; w1 = fr - fb; w2 = fb - fg; w3 = fg;
                } else {                 // b > r >= g
                    v0 = c000; v1 = c001; v2 = c101; v3 = c111;
                    w0 = 1.0f - fb; w1 = fb - fr; w2 = fr - fg; w3 = fg;
                }
            } else {
                if (fb >= fg) {          // b >= g > r
                    v0 = c000; v1 = c001; v2 = c011; v3 = c111;
                    w0 = 1.0f - fb; w1 = fb - fg; w2 = fg - fr; w3 = fr;
                } else if (fb >= fr) {   // g > b >= r
                    v0 = c000; v1 = c010; v2 = c011; v3 = c111;
                    w0 = 1.0f - fg; w1 = fg - fb; w2 = fb - fr; w3 = fr;
                } else {                 // g > r > b
                    v0 = c000; v1 = c010; v2 = c110; v3 = c111;
                    w0 = 1.0f - fg; w1 = fg - fr; w2 = fr - fb; w3 = fb;
                }
            }
            // 转到 8bit 输出尺度（65535 → 255），插值后再量化
            const float scale = 255.0f / 65535.0f;
            const float rr = (lutR(v0) * w0 + lutR(v1) * w1 + lutR(v2) * w2 + lutR(v3) * w3) * scale;
            const float gg = (lutG(v0) * w0 + lutG(v1) * w1 + lutG(v2) * w2 + lutG(v3) * w3) * scale;
            const float bb = (lutB(v0) * w0 + lutB(v1) * w1 + lutB(v2) * w2 + lutB(v3) * w3) * scale;

            const float d = BAYER4[by | (x & 3)] + 0.5f;
            const int orr = clamp255((int) (rr + d));
            const int ogg = clamp255((int) (gg + d));
            const int obb = clamp255((int) (bb + d));
            dst[row + x] = 0xFF000000u | ((uint32_t) orr << 16) | ((uint32_t) ogg << 8) | (uint32_t) obb;
        }
    }
    env->ReleasePrimitiveArrayCritical(srcArr, (void *) src, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(dstArr, (void *) dst, 0);
    env->ReleasePrimitiveArrayCritical(lutArr, (void *) lut, JNI_ABORT);
}