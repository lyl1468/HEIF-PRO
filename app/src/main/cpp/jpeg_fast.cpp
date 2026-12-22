// jpeg_fast.cpp
//
// JPEG 解码后处理（降采样 + 锐化 + Ultra HDR 增益图合成）的原生融合管线。
//
// 为什么单独编一个 libjpegfast.so：主库 libheifviewer.so 预编译时静态链接了 FFmpeg，
// 本机没有那份 FFmpeg 静态库，重编主库会失败；这个库只依赖 NDK 自带的 libc/libm/
// jnigraphics/android/log，可以单独用 clang 直接编。
//
// 三个环节合成一趟：
//   1. 降采样：面积平均（与 Kotlin areaTaps 同一套抽头/定点权重，先横后竖，逐级 8bit 量化一致）
//   2. 锐化：五点拉普拉斯（a=SHARPEN_A），在降采样后的行上用滑动的上/中/下三行做，不落中间位图
//   3. 合成：增益图双线性取值 + 小数插值 + (B+epsSdr)*e^(L*W)-epsHdr + PQ 软肩曲线查表
//      + 三角分布抖动 → 写 RGBA_F16（HDR 档）或 ARGB_8888（SDR / 无增益档）
//
// 全部按行分带多线程，直接锁源/目标 Bitmap 像素读写，不再 getPixels/setPixels 整张拷贝。
// 数学公式与 JpegImage.composeCore / filter / sharpen 保持逐项一致，Kotlin 侧保留原实现作兜底。

// 编译命令（arm64-v8a / x86_64 同理，triple 换成 x86_64-linux-android）：
//   $NDK/bin/aarch64-linux-android26-clang++ -shared -fPIC -O3 -std=c++17 -pthread \
//     -static-libstdc++ -Wl,-z,max-page-size=16384 \
//     -I$NDK/sysroot/usr/include -I$NDK/sysroot/usr/include/aarch64-linux-android \
//     app/src/main/cpp/jpeg_fast.cpp -o app/src/main/jniLibs/arm64-v8a/libjpegfast.so \
//     -L$NDK/sysroot/usr/lib/aarch64-linux-android/26 -ljnigraphics -landroid -llog -lm
//   注意 -L 必须指向 .../26（有 libc.so stub），指到上一级会误链 libc.a 报 gwp_asan TLS 错误。

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <thread>
#include <vector>

#define TAG "JpegFast"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Lock {
    JNIEnv *env = nullptr;
    jobject obj = nullptr;
    AndroidBitmapInfo info{};
    void *ptr = nullptr;
    bool ok = false;

    bool acquire(JNIEnv *e, jobject o) {
        env = e;
        obj = o;
        if (AndroidBitmap_getInfo(e, o, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
        if (info.width <= 0 || info.height <= 0) return false;
        if (AndroidBitmap_lockPixels(e, o, &ptr) != ANDROID_BITMAP_RESULT_SUCCESS) {
            ptr = nullptr;
            return false;
        }
        ok = true;
        return true;
    }

    ~Lock() {
        if (ok) AndroidBitmap_unlockPixels(env, obj);
    }
};

struct Taps {
    std::vector<int> start;
    std::vector<int> count;
    std::vector<int> w;
    int stride = 0;
};

// 与 Kotlin areaTaps 逐行对应：权重定点 1/1024，输出位序与像素打包一致
Taps areaTaps(int srcN, int dstN) {
    Taps t;
    t.start.assign(dstN, 0);
    t.count.assign(dstN, 0);
    const float sc = (float) srcN / (float) dstN;
    const int stride = (int) std::ceil(sc) + 2;
    t.stride = stride;
    t.w.assign((size_t) dstN * stride, 0);
    for (int i = 0; i < dstN; i++) {
        const float a = i * sc;
        const float b = a + sc;
        int lo = (int) std::floor(a);
        int hi = (int) std::ceil(b) - 1;
        if (lo < 0) lo = 0;
        if (hi > srcN - 1) hi = srcN - 1;
        if (hi < lo) hi = lo;
        int sum = 0, k = 0;
        for (int j = lo; j <= hi; j++) {
            const float ov = std::min(b, j + 1.0f) - std::max(a, (float) j);
            const int wi = ov > 0.f ? (int) ((ov / sc) * 1024.f + 0.5f) : 0;
            t.w[(size_t) i * stride + k] = wi;
            sum += wi;
            k++;
        }
        if (sum != 1024 && sum > 0) t.w[(size_t) i * stride] += 1024 - sum;
        t.start[i] = lo;
        t.count[i] = k;
    }
    return t;
}

inline int sh1024(int v) {
    const int x = (v + 512) >> 10;
    return x < 0 ? 0 : (x > 255 ? 255 : x);
}

struct GainCfg {
    int mode = 0;                 // 0 无增益，1 int[]（ARGB_8888 getPixels），2 byte[]（rowBytes 布局）
    const uint32_t *ints = nullptr;
    const uint8_t *bytes = nullptr;
    int gw = 0, gh = 0, strideBytes = 0, bpp = 1;
    float scaleX = 0.f, scaleY = 0.f, originX = 0.f, originY = 0.f;
    const float *lutR = nullptr, *lutG = nullptr, *lutB = nullptr;
    const float *srgb2lin = nullptr, *liftW = nullptr;
    const int32_t *lin8 = nullptr;
    const float *curve = nullptr;
    int curveN = 8192;
    float curvePeak = 1.f;
    float eps0 = 0.f, epsH = 0.f;
    bool lift = false;
    bool f16 = false;
};

struct Ctx {
    int w = 0, h = 0;
    const uint32_t *src = nullptr;
    int srcStride = 0;            // in uint32 units

    uint8_t *dst = nullptr;
    int dstStride = 0;            // bytes

    GainCfg g;

    // 每列增益图采样位置（只读，多线程共享）
    std::vector<int> cx0, cx1;
    std::vector<float> cw;

    const Taps *tx = nullptr, *ty = nullptr;
    float sharpenA = 0.f;
    bool identity = false;
};

static inline uint32_t sharpenPx(uint32_t c, uint32_t l, uint32_t r, uint32_t u, uint32_t d, float a) {
    auto ch = [a](int cv, int s) -> int {
        float v = cv + a * (float) (4 * cv - s);
        int iv = (int) v;
        return iv < 0 ? 0 : (iv > 255 ? 255 : iv);
    };
    // AndroidBitmap 的 ARGB_8888 内存按 R,G,B,A 字节排列：小端 uint32 = A<<24|B<<16|G<<8|R
    const int cvR = (int) (c & 0xFF), cvG = (int) ((c >> 8) & 0xFF), cvB = (int) ((c >> 16) & 0xFF);
    const int sR = (int) (l & 0xFF) + (int) (r & 0xFF) + (int) (u & 0xFF) + (int) (d & 0xFF);
    const int sG = (int) ((l >> 8) & 0xFF) + (int) ((r >> 8) & 0xFF) + (int) ((u >> 8) & 0xFF) + (int) ((d >> 8) & 0xFF);
    const int sB = (int) ((l >> 16) & 0xFF) + (int) ((r >> 16) & 0xFF) + (int) ((u >> 16) & 0xFF) + (int) ((d >> 16) & 0xFF);
    return (c & 0xFF000000u) | (uint32_t) ch(cvR, sR) | ((uint32_t) ch(cvG, sG) << 8) | ((uint32_t) ch(cvB, sB) << 16);
}

static inline float curveMap(float y, const float *lut, int n, float peak) {
    if (!(y > 0.f)) return 0.f;
    if (y <= 1.f) return y;
    const float pos = y * (float) n / peak;
    if (pos >= (float) n) return lut[n];
    const int i = (int) pos;
    return lut[i] + (lut[i + 1] - lut[i]) * (pos - (float) i);
}

static inline float shoulder(float v) {
    if (v <= 0.f) return 0.f;
    if (v <= 0.94f) return v;
    return 0.94f + 0.055f * (float) (1.0 - std::exp((double) (-(v - 0.94f) / 0.06f)));
}

static inline int lin8Of(float v, const int32_t *lin8) {
    float x = v;
    if (!(x > 0.f)) x = 0.f;
    if (x > 1.f) x = 1.f;
    const int i = (int) (x * 4095.f);
    return lin8[i < 0 ? 0 : (i > 4095 ? 4095 : i)];
}

// 与 Kotlin h2s 同一套舍入规则（就近舍入 + 溢出夹到最大有限值）
static inline uint16_t toHalf(float f) {
    uint32_t x;
    std::memcpy(&x, &f, 4);
    const uint32_t sign = (x >> 16) & 0x8000u;
    if ((x & 0x7FFFFFFFu) == 0) return (uint16_t) sign;
    int e = (int) ((x >> 23) & 0xFFu) - 127 + 15;
    uint32_t m = x & 0x7FFFFFu;
    if (e >= 0x1F) return (uint16_t) (sign | 0x7C00u);
    if (e <= 0) {
        if (e < -10) return (uint16_t) sign;
        m |= 0x800000u;
        const int shift = 14 - e;
        uint32_t h = m >> shift;
        if (((m >> (shift - 1)) & 1u) == 1u) h += 1u;
        return (uint16_t) (sign | (h & 0x3FFu));
    }
    uint32_t h = ((uint32_t) e << 10) | (m >> 13);
    if ((m & 0x1FFFu) > 0x1000u) h += 1u;
    if ((h & 0x7C00u) == 0x7C00u) return (uint16_t) (sign | 0x7BFFu);
    return (uint16_t) (sign | h);
}

// 输出一行（dst 行 y）。cur 是降采样后的行；sharpen=true 时用 prev/next 做五点拉普拉斯。
static void writeRow(const Ctx &c, int y, const uint32_t *cur, const uint32_t *prev,
                     const uint32_t *next, bool sharpen, uint32_t &seed) {
    const int W = c.w;
    const bool f16 = c.g.f16;
    uint16_t *d16 = f16 ? (uint16_t *) (c.dst + (size_t) y * c.dstStride) : nullptr;
    uint32_t *d32 = f16 ? nullptr : (uint32_t *) (c.dst + (size_t) y * c.dstStride);

    // 增益图行级采样（双线性：纵向只在这里算一次，横向在列循环里用预计算表）
    const bool hasGain = c.g.mode != 0;
    const float wvLift = c.g.lift ? 1.f : 1.f;   // 占位，逐像素按 LIFT_W[G] 取值
    (void) wvLift;

    int ya = 0, yb = 0;
    float tyv = 0.f;
    const uint32_t *gIntA = nullptr, *gIntB = nullptr;
    const uint8_t *gByteA = nullptr, *gByteB = nullptr;
    if (hasGain) {
        const float sy = c.g.scaleY > 0.f ? c.g.scaleY : (float) c.g.gh / (float) c.h;
        const float fy = (y + 0.5f) * sy - 0.5f - c.g.originY;
        const float fl = std::floor(fy);
        const int j = (int) fl;
        tyv = fy - fl;
        if (tyv < 0.f) tyv = 0.f;
        if (tyv > 1.f) tyv = 1.f;
        ya = std::max(0, std::min(c.g.gh - 1, j));
        yb = std::max(0, std::min(c.g.gh - 1, j + 1));
        if (c.g.mode == 1) {
            gIntA = c.g.ints + (size_t) ya * c.g.gw;
            gIntB = c.g.ints + (size_t) yb * c.g.gw;
        } else {
            gByteA = c.g.bytes + (size_t) ya * c.g.strideBytes;
            gByteB = c.g.bytes + (size_t) yb * c.g.strideBytes;
        }
    }

    const float a = c.sharpenA;
    for (int x = 0; x < W; x++) {
        uint32_t p;
        if (sharpen) {
            const uint32_t cl = x > 0 ? cur[x - 1] : cur[x];
            const uint32_t cr = x < W - 1 ? cur[x + 1] : cur[x];
            p = sharpenPx(cur[x], cl, cr, prev[x], next[x], a);
        } else {
            p = cur[x];
        }
        if (!hasGain) {
            if (f16) {
                // 不会走到（无增益不走 F16），保底写不透明
                d16[(size_t) x * 4 + 0] = toHalf((float) (p & 0xFF) / 255.f);
                d16[(size_t) x * 4 + 1] = toHalf((float) ((p >> 8) & 0xFF) / 255.f);
                d16[(size_t) x * 4 + 2] = toHalf((float) ((p >> 16) & 0xFF) / 255.f);
                d16[(size_t) x * 4 + 3] = 0x3C00;
            } else {
                d32[x] = p | 0xFF000000u;
            }
            continue;
        }
        // ---- 增益图双线性 ----
        const int xa = c.cx0[x], xb = c.cx1[x];
        const float txv = c.cw[x];
        float gv;
        if (gIntA != nullptr) {
            const float a00 = (float) ((gIntA[xa] >> 16) & 0xFF);
            const float a10 = (float) ((gIntA[xb] >> 16) & 0xFF);
            const float b00 = (float) ((gIntB[xa] >> 16) & 0xFF);
            const float b10 = (float) ((gIntB[xb] >> 16) & 0xFF);
            const float top = a00 + (a10 - a00) * txv;
            const float bot = b00 + (b10 - b00) * txv;
            gv = top + (bot - top) * tyv;
        } else {
            const int iA0 = xa * c.g.bpp, iA1 = xb * c.g.bpp;
            const float a00 = (float) gByteA[iA0];
            const float a10 = (float) gByteA[iA1];
            const float b00 = (float) gByteB[iA0];
            const float b10 = (float) gByteB[iA1];
            const float top = a00 + (a10 - a00) * txv;
            const float bot = b00 + (b10 - b00) * txv;
            gv = top + (bot - top) * tyv;
        }
        if (gv < 0.f) gv = 0.f;
        if (gv > 255.f) gv = 255.f;
        const int gi = (int) gv;
        const int gi1 = gi < 255 ? gi + 1 : 255;
        const float gt = gv - (float) gi;
        const float gt0 = 1.f - gt;

        const float gr = c.g.lutR[gi] * gt0 + c.g.lutR[gi1] * gt;
        const float gg = c.g.lutG[gi] * gt0 + c.g.lutG[gi1] * gt;
        const float gb = c.g.lutB[gi] * gt0 + c.g.lutB[gi1] * gt;

        const int R8 = (int) (p & 0xFF);
        const int G8 = (int) ((p >> 8) & 0xFF);
        const int B8 = (int) ((p >> 16) & 0xFF);
        const float wv = c.g.lift ? c.g.liftW[G8] : 1.f;
        const float eps0 = c.g.eps0, epsH = c.g.epsH;
        float r = (c.g.srgb2lin[R8] + eps0) * (1.f + (gr - 1.f) * wv) - epsH;
        float g = (c.g.srgb2lin[G8] + eps0) * (1.f + (gg - 1.f) * wv) - epsH;
        float b = (c.g.srgb2lin[B8] + eps0) * (1.f + (gb - 1.f) * wv) - epsH;

        // 三角分布抖动（打散 8bit 台阶）：与 Kotlin 同一随机数递推
        seed = seed * 1103515245u + 12345u;
        const float d1 = (float) ((seed >> 8) & 0xFFFFu) / 65536.f;
        seed = seed * 1103515245u + 12345u;
        const float d2 = (float) ((seed >> 8) & 0xFFFFu) / 65536.f;
        const float dn = (d1 - d2) * 0.0047f;

        const float mr = curveMap(r, c.g.curve, c.g.curveN, c.g.curvePeak) * (1.f + dn);
        const float mg = curveMap(g, c.g.curve, c.g.curveN, c.g.curvePeak) * (1.f + dn);
        const float mb = curveMap(b, c.g.curve, c.g.curveN, c.g.curvePeak) * (1.f + dn);

        if (f16) {
            d16[(size_t) x * 4 + 0] = toHalf(mr);
            d16[(size_t) x * 4 + 1] = toHalf(mg);
            d16[(size_t) x * 4 + 2] = toHalf(mb);
            d16[(size_t) x * 4 + 3] = 0x3C00;
        } else {
            const int ir = lin8Of(shoulder(mr), c.g.lin8);
            const int ig = lin8Of(shoulder(mg), c.g.lin8);
            const int ib = lin8Of(shoulder(mb), c.g.lin8);
            d32[x] = 0xFF000000u | (uint32_t) ir | ((uint32_t) ig << 8) | ((uint32_t) ib << 16);
        }
    }
}

// 每条线程自己的"横向降采样行"小缓存：竖向抽头会让相邻输出行复用同一批源行
struct RowProvider {
    const Ctx *c = nullptr;
    int K = 0;
    std::vector<int> keys;
    std::vector<std::vector<uint32_t>> rows;

    void init(const Ctx *ctx) {
        c = ctx;
        int maxTap = 1;
        for (size_t i = 0; i < ctx->ty->count.size(); i++)
            if (ctx->ty->count[i] > maxTap) maxTap = ctx->ty->count[i];
        K = maxTap + 4;
        keys.assign(K, -1);
        rows.assign(K, std::vector<uint32_t>(ctx->w));
    }

    uint32_t *hrow(int sr) {
        for (int i = 0; i < K; i++) {
            if (keys[i] == sr) return rows[i].data();
        }
        int slot = 0;
        int minKey = std::numeric_limits<int>::max();
        for (int i = 0; i < K; i++) {
            if (keys[i] < minKey) {
                minKey = keys[i];
                slot = i;
            }
        }
        keys[slot] = sr;
        uint32_t *out = rows[slot].data();
        const uint32_t *srow = c->src + (size_t) sr * c->srcStride;
        const Taps &tx = *c->tx;
        for (int x = 0; x < c->w; x++) {
            const int st = tx.start[x];
            const int n = tx.count[x];
            const int wb = x * tx.stride;
            int r = 0, g = 0, b = 0;
            for (int j = 0; j < n; j++) {
                const int wgt = tx.w[wb + j];
                const uint32_t p = srow[st + j];
                r += (int) (p & 0xFF) * wgt;
                g += (int) ((p >> 8) & 0xFF) * wgt;
                b += (int) ((p >> 16) & 0xFF) * wgt;
            }
            out[x] = 0xFF000000u | (uint32_t) sh1024(r) | ((uint32_t) sh1024(g) << 8) | ((uint32_t) sh1024(b) << 16);
        }
        return out;
    }

    void vrow(int y, std::vector<uint32_t> &out) {
        const Taps &ty = *c->ty;
        const int st = ty.start[y];
        const int n = ty.count[y];
        const int wb = y * ty.stride;
        const uint32_t *hs[8];
        int wt[8];
        const int nn = n > 8 ? 8 : n;
        for (int j = 0; j < nn; j++) {
            hs[j] = hrow(st + j);
            wt[j] = ty.w[wb + j];
        }
        const int W = c->w;
        uint32_t *o = out.data();
        for (int x = 0; x < W; x++) {
            int r = 0, g = 0, b = 0;
            for (int j = 0; j < nn; j++) {
                const uint32_t p = hs[j][x];
                const int wgt = wt[j];
                r += (int) (p & 0xFF) * wgt;
                g += (int) ((p >> 8) & 0xFF) * wgt;
                b += (int) ((p >> 16) & 0xFF) * wgt;
            }
            o[x] = 0xFF000000u | (uint32_t) sh1024(r) | ((uint32_t) sh1024(g) << 8) | ((uint32_t) sh1024(b) << 16);
        }
    }
};

static void processBand(const Ctx &c, int y0, int y1, uint32_t bandSeed) {
    if (y0 >= y1) return;
    uint32_t seed = bandSeed;

    // 快路径 1：尺寸相同且不锐化 → 每行直接合成
    if (c.identity && c.sharpenA <= 0.f) {
        for (int y = y0; y < y1; y++) {
            const uint32_t *row = c.src + (size_t) y * c.srcStride;
            writeRow(c, y, row, nullptr, nullptr, false, seed);
        }
        return;
    }
    // 快路径 2：尺寸相同、只锐化
    if (c.identity) {
        for (int y = y0; y < y1; y++) {
            const uint32_t *cur = c.src + (size_t) y * c.srcStride;
            const uint32_t *prev = c.src + (size_t) (y > 0 ? y - 1 : 0) * c.srcStride;
            const uint32_t *next = c.src + (size_t) (y < c.h - 1 ? y + 1 : y) * c.srcStride;
            writeRow(c, y, cur, prev, next, true, seed);
        }
        return;
    }
    // 通用路径：降采样（+可选锐化）后逐行写出
    RowProvider rp;
    rp.init(&c);
    std::vector<uint32_t> cur(c.w), prev(c.w), next(c.w);

    // 首次：cur = V(y0)；prev = V(y0==0 ? 0 : y0-1)
    rp.vrow(y0, cur);
    if (y0 == 0) prev = cur; else rp.vrow(y0 - 1, prev);

    const bool doSharpen = c.sharpenA > 0.f;
    for (int y = y0; y < y1; y++) {
        if (doSharpen) {
            const int ny = y < c.h - 1 ? y + 1 : y;
            if (ny == y) next = cur; else rp.vrow(ny, next);
            writeRow(c, y, cur.data(), prev.data(), next.data(), true, seed);
            prev.swap(cur);
            cur.swap(next);
        } else {
            writeRow(c, y, cur.data(), nullptr, nullptr, false, seed);
            prev.swap(cur);
            // 下一行（若还有）通过 vrow 重新算子；复用缓存行，成本低
            if (y + 1 < y1) rp.vrow(y + 1, cur);
        }
    }
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_heifviewer_JpegNative_process(
    JNIEnv *env, jclass,
    jobject srcBmp, jobject dstBmp,
    jint dstW_, jint dstH_, jfloat sharpenA,
    jint gainMode, jintArray gainInts, jbyteArray gainBytes,
    jint gw, jint gh, jint gainStride, jint gainBpp,
    jfloatArray lutR_, jfloatArray lutG_, jfloatArray lutB_,
    jfloatArray srgb2lin_, jfloatArray liftW_, jintArray lin8_,
    jfloatArray curveLut_, jint curveN, jfloat curvePeak,
    jfloat eps0, jfloat epsH, jboolean lift,
    jfloat gOriginX, jfloat gOriginY, jfloat gScaleX, jfloat gScaleY,
    jint threads) {

    Lock src, dst;
    if (!src.acquire(env, srcBmp)) return JNI_FALSE;
    if (!dst.acquire(env, dstBmp)) return JNI_FALSE;
    if (src.info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;

    Ctx c;
    c.w = dstW_;
    c.h = dstH_;
    if (c.w <= 0 || c.h <= 0 || c.w > dst.info.width || c.h > dst.info.height) return JNI_FALSE;
    c.src = (const uint32_t *) src.ptr;
    c.srcStride = (int) (src.info.stride / 4);
    c.dst = (uint8_t *) dst.ptr;
    c.dstStride = (int) dst.info.stride;
    c.sharpenA = sharpenA;

    const bool dstF16 = dst.info.format == ANDROID_BITMAP_FORMAT_RGBA_F16;
    c.g.mode = gainMode;
    c.g.f16 = dstF16;
    if (gainMode == 0 && dstF16) return JNI_FALSE;

    // 取数组指针（Get*ArrayElements 多数情况下直接 pin 不拷贝）
    jfloat *lutR = nullptr, *lutG = nullptr, *lutB = nullptr;
    jfloat *srgb2lin = nullptr, *liftW = nullptr;
    jint *lin8 = nullptr;
    jfloat *curveLut = nullptr;
    jint *gainIntsPtr = nullptr;
    jbyte *gainBytesPtr = nullptr;
    jboolean ok = JNI_FALSE;

    if (gainMode != 0) {
        if (lutR_ == nullptr || lutG_ == nullptr || lutB_ == nullptr || srgb2lin_ == nullptr ||
            curveLut_ == nullptr || lin8_ == nullptr || (gainMode == 2 && liftW_ == nullptr))
            goto cleanup;
        lutR = env->GetFloatArrayElements(lutR_, nullptr);
        lutG = env->GetFloatArrayElements(lutG_, nullptr);
        lutB = env->GetFloatArrayElements(lutB_, nullptr);
        srgb2lin = env->GetFloatArrayElements(srgb2lin_, nullptr);
        curveLut = env->GetFloatArrayElements(curveLut_, nullptr);
        lin8 = env->GetIntArrayElements(lin8_, nullptr);
        liftW = env->GetFloatArrayElements(liftW_, nullptr);
        if (!lutR || !lutG || !lutB || !srgb2lin || !curveLut || !lin8 || !liftW) goto cleanup;

        c.g.ints = nullptr;
        c.g.bytes = nullptr;
        if (gainMode == 1) {
            if (gainInts == nullptr || gw <= 0 || gh <= 0) goto cleanup;
            gainIntsPtr = env->GetIntArrayElements(gainInts, nullptr);
            if (!gainIntsPtr) goto cleanup;
            c.g.ints = (const uint32_t *) gainIntsPtr;
        } else {
            if (gainBytes == nullptr || gw <= 0 || gh <= 0 || gainStride <= 0) goto cleanup;
            gainBytesPtr = env->GetByteArrayElements(gainBytes, nullptr);
            if (!gainBytesPtr) goto cleanup;
            c.g.bytes = (const uint8_t *) gainBytesPtr;
        }
        c.g.gw = gw;
        c.g.gh = gh;
        c.g.strideBytes = gainStride;
        c.g.bpp = gainBpp > 0 ? gainBpp : 1;
        c.g.lutR = lutR;
        c.g.lutG = lutG;
        c.g.lutB = lutB;
        c.g.srgb2lin = srgb2lin;
        c.g.liftW = liftW;
        c.g.lin8 = lin8;
        c.g.curve = curveLut;
        c.g.curveN = curveN;
        c.g.curvePeak = curvePeak;
        c.g.eps0 = eps0;
        c.g.epsH = epsH;
        c.g.lift = (bool) lift;
        c.g.originX = gOriginX;
        c.g.originY = gOriginY;
        c.g.scaleX = gScaleX;
        c.g.scaleY = gScaleY;

        // 每列采样表
        const float sx = gScaleX > 0.f ? gScaleX : (float) gw / (float) c.w;
        const float sy = gScaleY > 0.f ? gScaleY : (float) gh / (float) c.h;
        c.g.scaleX = sx;
        c.g.scaleY = sy;
        c.cx0.resize(c.w);
        c.cx1.resize(c.w);
        c.cw.resize(c.w);
        for (int x = 0; x < c.w; x++) {
            const float fx = (x + 0.5f) * sx - 0.5f - gOriginX;
            const float fl = std::floor(fx);
            const int a = (int) fl;
            c.cx0[x] = std::max(0, std::min(gw - 1, a));
            c.cx1[x] = std::max(0, std::min(gw - 1, a + 1));
            float t = fx - fl;
            if (t < 0.f) t = 0.f;
            if (t > 1.f) t = 1.f;
            c.cw[x] = t;
        }
    }

    {
        const int sw = (int) src.info.width;
        const int sh = (int) src.info.height;
        c.identity = (sw == c.w && sh == c.h);
        Taps tx, ty;
        if (!c.identity) {
            tx = areaTaps(sw, c.w);
            ty = areaTaps(sh, c.h);
            c.tx = &tx;
            c.ty = &ty;
        }
        int T = (int) threads;
        if (T < 1) T = 1;
        if (T > 8) T = 8;
        if (c.h < 16 * T) T = std::max(1, c.h / 16);
        if (T <= 1) {
            const uint32_t seed0 = (uint32_t) (c.w * 31 + c.h * 17 + 0x9E37 + 0 * 7919);
            processBand(c, 0, c.h, seed0);
        } else {
            std::vector<std::thread> workers;
            workers.reserve(T);
            const int step = (c.h + T - 1) / T;
            for (int t = 0; t < T; t++) {
                const int y0 = t * step;
                const int y1 = std::min(c.h, y0 + step);
                if (y0 >= y1) break;
                const uint32_t seed0 = (uint32_t) (c.w * 31 + c.h * 17 + 0x9E37 + y0 * 7919);
                workers.emplace_back([&c, y0, y1, seed0]() { processBand(c, y0, y1, seed0); });
            }
            for (auto &th : workers) th.join();
        }
        ok = JNI_TRUE;
    }

cleanup:
    if (gainBytesPtr) env->ReleaseByteArrayElements(gainBytes, gainBytesPtr, JNI_ABORT);
    if (gainIntsPtr) env->ReleaseIntArrayElements(gainInts, gainIntsPtr, JNI_ABORT);
    if (liftW) env->ReleaseFloatArrayElements(liftW_, liftW, JNI_ABORT);
    if (lin8) env->ReleaseIntArrayElements(lin8_, lin8, JNI_ABORT);
    if (curveLut) env->ReleaseFloatArrayElements(curveLut_, curveLut, JNI_ABORT);
    if (srgb2lin) env->ReleaseFloatArrayElements(srgb2lin_, srgb2lin, JNI_ABORT);
    if (lutB) env->ReleaseFloatArrayElements(lutB_, lutB, JNI_ABORT);
    if (lutG) env->ReleaseFloatArrayElements(lutG_, lutG, JNI_ABORT);
    if (lutR) env->ReleaseFloatArrayElements(lutR_, lutR, JNI_ABORT);
    return ok;
}