// heif_jni.cpp
//
// 纯软件解码 Sony 相机的 HEIF（HEVC Main 4:2:2 10bit）。
//
// 为什么不直接用 libavformat：
//   Sony 的 .HIF 是把整张图切成若干 HEVC 图块，用 grid 描述符拼起来
//   （iref/dimg + idat 里的 8 字节网格头 + iloc 里各图块的 extent）。
//   FFmpeg 的 mov 解复用器只认"单张图 = 一个 hvc1 item"的写法，
//   遇到 grid 能打开容器、能找到流，但读不出完整帧（表现为"没有解出图像帧"）。
//
// 所以这里自己做 ISO-BMFF 解析：
//   1. 扫描顶层 box，找到 meta；
//   2. 解析 pitm / iinf / iloc / iprp(ipco+ipma) / iref / idat；
//   3. 主图是 grid 就按行列逐块解码，直接 sws_scale 画到 Bitmap 对应的矩形里，
//      不做"先拼一张巨图再缩放"——61MP 那样拼会吃掉 200MB 以上内存；
//   4. 解码器仍用 libavcodec 的 hevc 软解，hvcC 直接当 extradata 喂进去
//      （FFmpeg 的 hevc 解码器认 hvcC 格式，包是长度前缀 NAL，正好和 item data 一致）。

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

extern "C" {
#include "libavcodec/avcodec.h"
#include "libswscale/swscale.h"
#include "libavutil/pixdesc.h"
#include "libavutil/error.h"
#include "libavutil/frame.h"
}

#define LOG_TAG "HeifJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define FOURCC(a, b, c, d) \
    ((uint32_t)(a) << 24 | (uint32_t)(b) << 16 | (uint32_t)(c) << 8 | (uint32_t)(d))

namespace {

std::string g_error;
std::mutex g_errMutex;   // 图块是并行解的，错误信息要串起来写

void setError(const char *what) {
    {
        std::lock_guard<std::mutex> lock(g_errMutex);
        g_error = what;
    }
    LOGE("%s", what);
}

void setError(const char *what, int err) {
    char buf[AV_ERROR_MAX_STRING_SIZE] = {0};
    if (err != 0) av_strerror(err, buf, sizeof(buf));
    {
        std::lock_guard<std::mutex> lock(g_errMutex);
        g_error = what;
        if (err != 0) {
            g_error += " (";
            g_error += buf;
            g_error += ")";
        }
    }
    LOGE("%s %s", what, buf);
}

void setErrorStr(const std::string &what) {
    {
        std::lock_guard<std::mutex> lock(g_errMutex);
        g_error = what;
    }
    LOGE("%s", what.c_str());
}

// ---------------------------------------------------------------- 基础读取

bool preadAll(int fd, void *buf, size_t n, int64_t off) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < n) {
        const ssize_t r = pread(fd, p + done, n - done, off + static_cast<int64_t>(done));
        if (r <= 0) return false;
        done += static_cast<size_t>(r);
    }
    return true;
}

struct Cursor {
    const uint8_t *p = nullptr;
    size_t n = 0;
    size_t i = 0;
    bool ok = true;

    Cursor() = default;
    Cursor(const uint8_t *d, size_t len) : p(d), n(len) {}

    bool left(size_t k) const { return i + k <= n; }
    uint8_t u8() {
        if (!left(1)) { ok = false; return 0; }
        return p[i++];
    }
    uint16_t u16() {
        if (!left(2)) { ok = false; return 0; }
        const uint16_t v = static_cast<uint16_t>((p[i] << 8) | p[i + 1]);
        i += 2;
        return v;
    }
    uint32_t u32() {
        if (!left(4)) { ok = false; return 0; }
        const uint32_t v = (static_cast<uint32_t>(p[i]) << 24) |
                           (static_cast<uint32_t>(p[i + 1]) << 16) |
                           (static_cast<uint32_t>(p[i + 2]) << 8) |
                           static_cast<uint32_t>(p[i + 3]);
        i += 4;
        return v;
    }
    uint64_t u64() {
        const uint64_t hi = u32();
        const uint64_t lo = u32();
        return (hi << 32) | lo;
    }
    uint32_t fourcc() { return u32(); }
    void skip(size_t k) {
        if (!left(k)) { ok = false; return; }
        i += k;
    }
    size_t pos() const { return i; }
};

// 在内存 buffer 里迭代一个 box；返回 false 表示到头了
bool nextBox(Cursor &c, size_t end, uint32_t &type, size_t &bodyStart, size_t &bodyEnd) {
    const size_t start = c.pos();
    if (start + 8 > end) return false;
    uint64_t size = c.u32();
    type = c.fourcc();
    size_t hdr = 8;
    if (size == 1) {
        size = c.u64();
        hdr = 16;
    } else if (size == 0) {
        size = end - start;
    }
    if (!c.ok || size < hdr) return false;
    const size_t boxEnd = start + static_cast<size_t>(size);
    if (boxEnd > end) return false;
    bodyStart = start + hdr;
    bodyEnd = boxEnd;
    c.i = boxEnd;
    return true;
}

// ------------------------------------------------------------------ 容器结构

struct Extent {
    int64_t off = 0;
    int64_t len = 0;
};

struct Item {
    uint32_t id = 0;
    uint32_t type = 0;
    int method = 0;   // 0=文件偏移, 1=idat
    std::vector<Extent> extents;
    std::vector<int> props;  // ipco 里的 1-based 序号
};

struct Prop {
    uint32_t type = 0;
    std::vector<uint8_t> data;
    int w = 0, h = 0;   // ispe
    // colr(nclx)
    int primaries = 0, transfer = 0, matrix = 0, fullRange = -1;
    // hvcC 解析出的关键字段
    int profile = 0, chroma = 0, bitLuma = 8, bitChroma = 8;
    int level = 0, tier = 0;
    // irot：低 2 位是逆时针 90° 的倍数，bit7 是镜像轴
    int rot = 0, mirror = 0;
};

struct HeifFile {
    int fd = -1;
    int64_t size = 0;
    std::vector<Item> items;
    std::vector<Prop> props;
    std::vector<uint8_t> idat;
    uint32_t primary = 0;
    std::vector<uint32_t> tiles;   // grid 的图块顺序（行优先）
    int rows = 1, cols = 1;
    bool grid = false;
    int width = 0, height = 0;

    // thmb 引用里的缩略图，用来先出一张低清、再换成全尺寸
    std::vector<uint32_t> thmbIds;
    uint32_t previewId = 0;
    int previewW = 0, previewH = 0;
    uint32_t exifId = 0;   // Exif item（相机参数都在这）

    Item *findItem(uint32_t id) {
        for (auto &it : items) if (it.id == id) return &it;
        return nullptr;
    }

    Prop *findProp(const Item &it, uint32_t type) {
        for (int idx : it.props) {
            if (idx >= 1 && static_cast<size_t>(idx) <= props.size()) {
                Prop &p = props[static_cast<size_t>(idx - 1)];
                if (p.type == type) return &p;
            }
        }
        return nullptr;
    }

    // ---- 解析

    bool load(int f) {
        fd = f;
        const off_t end = lseek(fd, 0, SEEK_END);
        size = end > 0 ? static_cast<int64_t>(end) : 0;
        if (size <= 0) {
            setError("无法确定文件长度");
            return false;
        }

        int64_t metaOff = -1, metaSize = 0;
        if (!scanTop(metaOff, metaSize)) {
            setError("不是 HEIF/ISO-BMFF 文件（找不到 meta box）");
            return false;
        }
        if (metaSize <= 0 || metaSize > (16 << 20)) {
            setError("meta box 大小异常");
            return false;
        }

        std::vector<uint8_t> meta(static_cast<size_t>(metaSize));
        if (!preadAll(fd, meta.data(), meta.size(), metaOff)) {
            setError("读取 meta box 失败");
            return false;
        }
        if (!parseMeta(meta.data(), meta.size())) return false;

        if (!resolve()) return false;
        return true;
    }

    bool scanTop(int64_t &metaOff, int64_t &metaSize) {
        int64_t p = 0;
        while (p + 8 <= size) {
            uint8_t hdr[16];
            if (!preadAll(fd, hdr, 8, p)) return false;
            uint64_t sz = (static_cast<uint64_t>(hdr[0]) << 24) |
                          (static_cast<uint64_t>(hdr[1]) << 16) |
                          (static_cast<uint64_t>(hdr[2]) << 8) | hdr[3];
            const uint32_t t = (static_cast<uint32_t>(hdr[4]) << 24) |
                               (static_cast<uint32_t>(hdr[5]) << 16) |
                               (static_cast<uint32_t>(hdr[6]) << 8) | hdr[7];
            int64_t hsize = 8;
            if (sz == 1) {
                if (!preadAll(fd, hdr + 8, 8, p + 8)) return false;
                uint64_t big = 0;
                for (int k = 0; k < 8; k++) big = (big << 8) | hdr[8 + k];
                sz = big;
                hsize = 16;
            } else if (sz == 0) {
                sz = static_cast<uint64_t>(size - p);
            }
            if (static_cast<int64_t>(sz) < hsize) return false;
            if (t == FOURCC('m', 'e', 't', 'a')) {
                metaOff = p + hsize;
                metaSize = static_cast<int64_t>(sz) - hsize;
                return true;
            }
            p += static_cast<int64_t>(sz);
        }
        return false;
    }

    bool parseMeta(const uint8_t *d, size_t n) {
        // meta 是 FullBox，body 前 4 字节是 version+flags，之后才是子 box
        if (n < 4) return false;
        Cursor c(d + 4, n - 4);
        const size_t len = n - 4;
        uint32_t type;
        size_t bs, be;
        while (nextBox(c, len, type, bs, be)) {
            switch (type) {
                case FOURCC('p', 'i', 't', 'm'): parsePitm(d + 4 + bs, be - bs); break;
                case FOURCC('i', 'i', 'n', 'f'): parseIinf(d + 4 + bs, be - bs); break;
                case FOURCC('i', 'l', 'o', 'c'): parseIloc(d + 4 + bs, be - bs); break;
                case FOURCC('i', 'p', 'r', 'p'): parseIprp(d + 4 + bs, be - bs); break;
                case FOURCC('i', 'r', 'e', 'f'): parseIref(d + 4 + bs, be - bs); break;
                case FOURCC('i', 'd', 'a', 't'): idat.assign(d + 4 + bs, d + 4 + be); break;
                default: break;
            }
        }
        return true;
    }

    void parsePitm(const uint8_t *d, size_t n) {
        Cursor k(d, n);
        const uint8_t v = k.u8();
        k.skip(3);
        primary = (v == 0) ? k.u16() : k.u32();
    }

    void parseIinf(const uint8_t *d, size_t n) {
        Cursor k(d, n);
        const uint8_t v = k.u8();
        k.skip(3);
        const uint32_t count = (v == 0) ? k.u16() : k.u32();
        (void)count;
        while (k.pos() + 8 <= n) {
            const size_t start = k.pos();
            uint64_t sz = k.u32();
            const uint32_t t = k.fourcc();
            size_t hdr = 8;
            if (sz == 1) {
                sz = k.u64();
                hdr = 16;
            }
            if (!k.ok || sz < hdr || start + sz > n) break;
            if (t == FOURCC('i', 'n', 'f', 'e')) {
                Cursor e(d + start + hdr, static_cast<size_t>(sz) - hdr);
                const uint8_t ver = e.u8();
                e.skip(3);
                Item it;
                it.id = (ver < 3) ? e.u16() : e.u32();
                e.u16();  // protection index
                if (ver >= 2) {
                    it.type = e.fourcc();
                } else {
                    it.type = 0;  // v0/v1 用名字，Sony 不会这么写
                }
                if (e.ok && it.id != 0) items.push_back(it);
            }
            k.i = start + static_cast<size_t>(sz);
        }
    }

    void parseIloc(const uint8_t *d, size_t n) {
        Cursor k(d, n);
        const uint8_t v = k.u8();
        k.skip(3);
        const uint8_t b0 = k.u8();
        const uint8_t b1 = k.u8();
        const int offSz = b0 >> 4;
        const int lenSz = b0 & 0xF;
        const int baseSz = b1 >> 4;
        const int idxSz = b1 & 0xF;
        const uint32_t count = (v < 2) ? k.u16() : k.u32();

        for (uint32_t i = 0; i < count && k.ok; i++) {
            const uint32_t id = (v < 2) ? k.u16() : k.u32();
            int method = 0;
            if (v >= 1) method = k.u16() & 0xF;
            k.u16();  // data_reference_index
            int64_t base = 0;
            if (baseSz == 4) base = static_cast<int64_t>(k.u32());
            else if (baseSz == 8) base = static_cast<int64_t>(k.u64());
            const uint16_t ec = k.u16();

            Item *it = findItem(id);
            if (it == nullptr) {
                // iloc 可能先于 iinf 出现，先建个占位
                items.push_back(Item());
                it = &items.back();
                it->id = id;
            }
            it->method = method;
            for (uint16_t e = 0; e < ec && k.ok; e++) {
                if (idxSz > 0) k.skip(static_cast<size_t>(idxSz));
                int64_t off = 0, len = 0;
                if (offSz == 4) off = static_cast<int64_t>(k.u32());
                else if (offSz == 8) off = static_cast<int64_t>(k.u64());
                if (lenSz == 4) len = static_cast<int64_t>(k.u32());
                else if (lenSz == 8) len = static_cast<int64_t>(k.u64());
                it->extents.push_back({base + off, len});
            }
        }
    }

    void parseIprp(const uint8_t *d, size_t n) {
        Cursor c(d, n);
        uint32_t type;
        size_t bs, be;
        while (nextBox(c, n, type, bs, be)) {
            if (type == FOURCC('i', 'p', 'c', 'o')) parseIpco(d + bs, be - bs);
            else if (type == FOURCC('i', 'p', 'm', 'a')) parseIpma(d + bs, be - bs);
        }
    }

    void parseIpco(const uint8_t *d, size_t n) {
        Cursor c(d, n);
        uint32_t type;
        size_t bs, be;
        while (nextBox(c, n, type, bs, be)) {
            Prop p;
            p.type = type;
            p.data.assign(d + bs, d + be);

            Cursor k(d + bs, be - bs);
            if (type == FOURCC('i', 's', 'p', 'e')) {
                k.skip(4);
                p.w = static_cast<int>(k.u32());
                p.h = static_cast<int>(k.u32());
            } else if (type == FOURCC('i', 'r', 'o', 't')) {
                // 1 字节：bit0-1 = angle（逆时针 90° 的倍数），bit7 = 镜像轴
                if (!p.data.empty()) {
                    p.rot = p.data[0] & 0x03;
                    p.mirror = (p.data[0] >> 7) & 0x01;
                }
            } else if (type == FOURCC('c', 'o', 'l', 'r')) {
                const uint32_t kind = k.fourcc();
                if (kind == FOURCC('n', 'c', 'l', 'x')) {
                    p.primaries = k.u16();
                    p.transfer = k.u16();
                    p.matrix = k.u16();
                    p.fullRange = (k.u8() >> 7) & 1;
                }
            } else if (type == FOURCC('h', 'v', 'c', 'C')) {
                if (p.data.size() > 22) {
                    const uint8_t *b = p.data.data();
                    p.profile = b[1] & 0x1F;
                    p.tier = (b[1] >> 5) & 0x01;
                    p.chroma = b[16] & 0x03;
                    p.bitLuma = 8 + (b[17] & 0x07);
                    p.bitChroma = 8 + (b[18] & 0x07);
                    p.level = (p.data.size() > 12) ? b[12] : 0;
                }
            }
            props.push_back(std::move(p));
        }
    }

    void parseIpma(const uint8_t *d, size_t n) {
        Cursor k(d, n);
        const uint8_t v = k.u8();
        k.skip(2);
        const uint8_t flags = k.u8();
        const uint32_t count = k.u32();
        for (uint32_t i = 0; i < count && k.ok; i++) {
            const uint32_t id = (v < 1) ? k.u16() : k.u32();
            const uint8_t ac = k.u8();
            Item *it = findItem(id);
            if (it == nullptr) {
                items.push_back(Item());
                it = &items.back();
                it->id = id;
            }
            for (uint8_t j = 0; j < ac && k.ok; j++) {
                int idx;
                if (flags & 1) idx = static_cast<int>(k.u16() & 0x7FFF);
                else idx = static_cast<int>(k.u8() & 0x7F);
                it->props.push_back(idx);
            }
        }
    }

    void parseIref(const uint8_t *d, size_t n) {
        Cursor c(d, n);
        const uint8_t v = c.u8();
        c.skip(3);
        uint32_t type;
        size_t bs, be;
        while (nextBox(c, n, type, bs, be)) {
            Cursor k(d + bs, be - bs);
            const uint32_t from = (v == 0) ? k.u16() : k.u32();
            const uint16_t cnt = k.u16();
            std::vector<uint32_t> to;
            for (uint16_t i = 0; i < cnt && k.ok; i++) to.push_back((v == 0) ? k.u16() : k.u32());
            if (type == FOURCC('d', 'i', 'm', 'g') && from == primary) {
                tiles = to;
            } else if (type == FOURCC('t', 'h', 'm', 'b') && from == primary) {
                thmbIds = to;
            }
        }
    }

    bool readItem(const Item &it, std::vector<uint8_t> &out) {
        int64_t total = 0;
        for (const auto &e : it.extents) total += e.len;
        if (total <= 0 || total > (64 << 20)) {
            setError("图块数据长度异常");
            return false;
        }
        out.resize(static_cast<size_t>(total));
        size_t done = 0;
        for (const auto &e : it.extents) {
            if (e.len <= 0) continue;
            if (it.method == 1) {
                const int64_t off = e.off;
                if (off < 0 || static_cast<size_t>(off + e.len) > idat.size()) {
                    setError("idat 偏移越界");
                    return false;
                }
                memcpy(out.data() + done, idat.data() + off, static_cast<size_t>(e.len));
            } else {
                if (!preadAll(fd, out.data() + done, static_cast<size_t>(e.len), e.off)) {
                    setError("读取图块数据失败");
                    return false;
                }
            }
            done += static_cast<size_t>(e.len);
        }
        return true;
    }

    bool resolve() {
        if (primary == 0) {
            setError("文件里没有 pitm 主图");
            return false;
        }
        Item *p = findItem(primary);
        if (p == nullptr) {
            setError("找不到主图 item");
            return false;
        }

        if (p->type == FOURCC('g', 'r', 'i', 'd')) {
            std::vector<uint8_t> gd;
            if (!readItem(*p, gd) || gd.size() < 8) {
                setError("读取 grid 描述符失败");
                return false;
            }
            const int rowsMinusOne = gd[2];
            const int colsMinusOne = gd[3];
            const int outW = (gd[4] << 8) | gd[5];
            const int outH = (gd[6] << 8) | gd[7];
            rows = rowsMinusOne + 1;
            cols = colsMinusOne + 1;
            width = outW;
            height = outH;
            grid = true;
            if (tiles.empty()) {
                setError("grid 缺少 dimg 图块引用");
                return false;
            }
            LOGI("grid %dx%d, 输出 %dx%d, 图块 %zu 个", cols, rows, width, height, tiles.size());
            pickPreview();
            findExif();
            return true;
        }

        // 单张图
        Prop *ispe = findProp(*p, FOURCC('i', 's', 'p', 'e'));
        if (ispe != nullptr) {
            width = ispe->w;
            height = ispe->h;
        }
        if (width <= 0 || height <= 0) {
            setError("读不到图像尺寸");
            return false;
        }
        tiles.assign(1, p->id);
        grid = false;
        rows = cols = 1;
        pickPreview();
        findExif();
        return true;
    }

    // 缩略图：优先 thmb 引用；没有就挑一个比主图小很多的 hvc1 item
    void pickPreview() {
        uint32_t best = 0;
        int bestW = 0, bestH = 0;
        auto consider = [&](uint32_t id) {
            if (id == primary) return;
            if (std::find(tiles.begin(), tiles.end(), id) != tiles.end()) return;
            Item *it = findItem(id);
            if (it == nullptr) return;
            if (it->type != FOURCC('h', 'v', 'c', '1') && it->type != FOURCC('h', 'e', 'v', '1')) return;
            Prop *ispe = findProp(*it, FOURCC('i', 's', 'p', 'e'));
            if (ispe == nullptr || ispe->w <= 0 || ispe->h <= 0) return;
            if (findProp(*it, FOURCC('h', 'v', 'c', 'C')) == nullptr) return;
            const int64_t area = static_cast<int64_t>(ispe->w) * ispe->h;
            if (best != 0 && area <= static_cast<int64_t>(bestW) * bestH) return;
            best = id;
            bestW = ispe->w;
            bestH = ispe->h;
        };
        for (uint32_t id : thmbIds) consider(id);
        if (best == 0) {
            // Sony 的缩略图一般 1620×1080 左右，远小于主图
            const int64_t limit = static_cast<int64_t>(width) * height / 4;
            for (const Item &it : items) {
                Item *p = findItem(it.id);
                if (p == nullptr) continue;
                Prop *ispe = findProp(*p, FOURCC('i', 's', 'p', 'e'));
                if (ispe == nullptr) continue;
                if (static_cast<int64_t>(ispe->w) * ispe->h > limit) continue;
                consider(it.id);
            }
        }
        previewId = best;
        previewW = bestW;
        previewH = bestH;
    }

    void findExif() {
        for (const Item &it : items) {
            if (it.type == FOURCC('E', 'x', 'i', 'f') || it.type == FOURCC('e', 'x', 'i', 'f')) {
                exifId = it.id;
                return;
            }
        }
    }

    Prop *primaryColr() {
        Item *p = findItem(primary);
        if (p != nullptr) {
            Prop *c = findProp(*p, FOURCC('c', 'o', 'l', 'r'));
            if (c != nullptr) return c;
        }
        // Sony 把 colr 挂在图块/缩略图上，主图（grid）自己往往没有
        for (uint32_t id : tiles) {
            Item *t = findItem(id);
            if (t == nullptr) continue;
            Prop *c = findProp(*t, FOURCC('c', 'o', 'l', 'r'));
            if (c != nullptr) return c;
        }
        return nullptr;
    }

    // 优先取像素格式更"高"的那一类（图块是主图，缩略图是 8bit，要跳过）
    Prop *mainHvcC() {
        for (uint32_t id : tiles) {
            Item *t = findItem(id);
            if (t == nullptr) continue;
            Prop *c = findProp(*t, FOURCC('h', 'v', 'c', 'C'));
            if (c != nullptr) return c;
        }
        Item *p = findItem(primary);
        return p ? findProp(*p, FOURCC('h', 'v', 'c', 'C')) : nullptr;
    }

    // 主图的 irot：优先主图，其次图块（Sony 有时只挂在其中一处）
    Prop *primaryIrot() {
        Item *p = findItem(primary);
        if (p != nullptr) {
            Prop *r = findProp(*p, FOURCC('i', 'r', 'o', 't'));
            if (r != nullptr) return r;
        }
        for (uint32_t id : tiles) {
            Item *t = findItem(id);
            if (t == nullptr) continue;
            Prop *r = findProp(*t, FOURCC('i', 'r', 'o', 't'));
            if (r != nullptr) return r;
        }
        return nullptr;
    }

    // 由 hvcC 推断像素格式
    AVPixelFormat guessPixFmt() const {
        const Prop *p = const_cast<HeifFile *>(this)->mainHvcC();
        if (p == nullptr) return AV_PIX_FMT_NONE;
        const bool ten = p->bitLuma > 8;
        switch (p->chroma) {
            case 1: return ten ? AV_PIX_FMT_YUV420P10LE : AV_PIX_FMT_YUV420P;
            case 2: return ten ? AV_PIX_FMT_YUV422P10LE : AV_PIX_FMT_YUV422P;
            case 3: return ten ? AV_PIX_FMT_YUV444P10LE : AV_PIX_FMT_YUV444P;
            default: return AV_PIX_FMT_NONE;
        }
    }
};

// ------------------------------------------------------------------ 色彩处理

int swsCsFromMatrix(int matrix) {
    switch (matrix) {
        case 1: return SWS_CS_ITU709;
        case 5:
        case 6: return SWS_CS_ITU601;
        case 7: return SWS_CS_SMPTE240M;
        case 9:
        case 10: return SWS_CS_BT2020;
        default: return SWS_CS_ITU709;
    }
}

// ---- 色调映射 ----
//
// 目标：关掉 HDR 和打开 HDR 时，画面结构必须一样，只是 HDR 的亮部更亮。
// 两种输出共用同一条曲线，唯一区别是"峰值":
//   SDR: peak = 1.0（1.0 = 203nit 参考白，BT.2408）
//   HDR: peak = 屏幕 HDR 余量（本机 SurfaceFlinger 给 5 倍，实际用 4.6×）
// HLG 的绝对亮度标定：203nit 白 = 1.0，1000nit 峰值 = 4.926。
//
// 上一版这条曲线有四个问题，都会在画面上看出来：
//
//   1) 逐通道压：R/G/B 各压各的，三个通道压的比例不同，色相和饱和度跟着漂。
//      夕阳、霓虹、逆光发丝的高光最明显。正确做法是在亮度域求增益，
//      三通道乘同一个系数，色度严格不变。
//   2) 硬编码 BT.2020→BT.709：只有 primaries=9 时成立。BT.709 或 P3 的文件
//      被套错矩阵，整张偏色。现在按 colr 的 primaries 选矩阵。
//   3) 全图加 kToe：纯黑被抬到 3/255，夜景、黑边、竖图留边全部发灰。
//   4) 自造 shoulder：高光全挤在 0.99 附近，层次被压平。换成 BT.2390 的
//      Hermite EETF 滚降（PQ 域，p0 斜率 1、p1 斜率 0），曲线连续、单调、
//      末端精确落到目标峰值。
//
// 绝对亮度约定不变：1.0 = 203nit（BT.2408 图形白），
// 于是 HLG 1000nit 峰值 = 4.926，PQ 10000nit = 49.26。
//
// 保留"开关 HDR 结构不变"这个性质：EETF 在膝点以下恒等，而亮度域增益
// 乘同一个系数，所以膝点以下两种输出逐像素相同。

constexpr double kRefWhiteNits = 203.0;
constexpr double kHlgPeak = 4.926;    // 1000nit / 203nit
constexpr double kPqPeak = 49.26;     // 10000nit / 203nit
// SDR 输出高光肩部锚点：0.80 时 162nit 以上只剩 25 个 sRGB 码值，
// 降到 0.50（约 102nit）让白点落在 225 左右，高光层次扩到 40 级，
// 同时给天空等高亮彩色留出亮度余量，避免色域压缩后发白。
constexpr double kSdrAnchor = 0.50;

inline double pqEncodeNits(double nits) {
    const double m1 = 0.1593017578125, m2 = 78.84375;
    const double c1 = 0.8359375, c2 = 18.8515625, c3 = 18.6875;
    const double y = std::max(nits, 0.0) / 10000.0;
    const double p = std::pow(y, m1);
    return std::pow((c1 + c2 * p) / (1.0 + c3 * p), m2);
}

inline double pqDecodeNits(double e) {
    const double m1 = 0.1593017578125, m2 = 78.84375;
    const double c1 = 0.8359375, c2 = 18.8515625, c3 = 18.6875;
    const double p = std::pow(std::max(e, 0.0), 1.0 / m2);
    const double num = std::max(p - c1, 0.0);
    const double den = c2 - c3 * p;
    return den > 1e-9 ? std::pow(num / den, 1.0 / m1) * 10000.0 : 0.0;
}

// 线性亮度（1.0 = 203nit）→ 线性亮度。1025 项查表 + 线性插值，
// 逐像素只有一次查表一次乘加，比原来的三次 toneMap 还便宜。
//
// anchor 是"白点锚"：这个亮度以下逐像素不变，以上用 Hermite EETF 滚降到
// dstPeak。为什么不直接把 BT.2408 的 1000→203 EETF 套满全程？算过：
// 那样 203nit 的白会落到 0.78（8bit 200/255），整张照片的雪、白墙、
// 天空全变灰。参考白必须锚住，只压缩它上面的 HDR 余量。
struct ToneCurve {
    float lut[1026] = {0.0f};
    float srcMax = 1.0f;   // 内容绝对峰值（多少个 203nit）
    float dstMax = 1.0f;   // 目标峰值（SDR 1.0 / 屏幕余量）

    void build(double srcPeak, double dstPeak, double anchor) {
        srcMax = static_cast<float>(srcPeak);
        dstMax = static_cast<float>(dstPeak);

        double a = anchor;
        if (!(a > 0.0) || a >= srcPeak) a = srcPeak * 0.999;

        // PQ 域里做：Ea = 锚点码，Eb = 峰值码，Ed = 目标码
        const double ea = pqEncodeNits(a * kRefWhiteNits);
        const double eb = pqEncodeNits(srcPeak * kRefWhiteNits);
        const double ed = pqEncodeNits(dstPeak * kRefWhiteNits);
        const double span = eb - ea;

        // 滚降曲线在锚点处必须和直线段 C1 连续（斜率 1），顶端必须精确落到 ed。
        // 取 y(t) = Ea + (Ed-Ea)·(1 - 1/(1+q·t)) / (1 - 1/(1+q))：
        //   斜率(0) = (Ed-Ea)·(1+q)  ⇒  q = span/(Ed-Ea) - 1
        // 这样是解析单调的，不会像 Hermite 那样在锚点附近过冲再回落
        // （试过：Ed 离 Ea 近的时候 Hermite 会冲到目标的 113%，还非单调）。
        const double denom = ed - ea;
        double q = denom > 1e-9 ? span / denom - 1.0 : 0.0;
        if (!(q > 1e-6)) q = 1e-6;
        const double norm = 1.0 - 1.0 / (1.0 + q);

        for (int i = 0; i <= 1025; i++) {
            const double y = srcPeak * i / 1025.0;
            double out;
            if (y <= a || span <= 1e-9) {
                out = y;
            } else {
                const double e = pqEncodeNits(y * kRefWhiteNits);
                const double t = std::min((e - ea) / span, 1.0);
                const double e2 = ea + denom * (1.0 - 1.0 / (1.0 + q * t)) / norm;
                out = pqDecodeNits(e2) / kRefWhiteNits;
            }
            lut[i] = static_cast<float>(out);
        }
        // 顶端钉死，避免浮点误差让最亮的一档溢出到 dstMax 之外
        lut[1025] = static_cast<float>(dstPeak);
    }

    inline float operator()(float y) const {
        if (!(y > 0.0f)) return 0.0f;
        const float pos = y * (1025.0f / srcMax);
        if (pos >= 1025.0f) return dstMax;
        const int i = static_cast<int>(pos);
        const float f = pos - static_cast<float>(i);
        return lut[i] + (lut[i + 1] - lut[i]) * f;
    }
};

// colr 的 primaries → 到 BT.709 的线性矩阵。只认得出 BT.2020 / P3 才转，
// 认不出来就原样输出：宁可不转，也不要转错。
struct Matrix3 {
    float m[3][3];
};

Matrix3 matrixForPrimaries(int primaries) {
    if (primaries == 9 || primaries == 10) {          // BT.2020
        return {{{ 1.66049f, -0.58764f, -0.07285f},
                 {-0.12455f,  1.13290f, -0.00835f},
                 {-0.01818f, -0.10060f,  1.11878f}}};
    }
    if (primaries == 12) {                            // Display P3 (D65)
        return {{{ 0.82246f,  0.17754f,  0.00000f},
                 { 0.03320f,  0.96680f,  0.00000f},
                 { 0.01708f,  0.07240f,  0.91052f}}};
    }
    return {{{1.0f, 0.0f, 0.0f}, {0.0f, 1.0f, 0.0f}, {0.0f, 0.0f, 1.0f}}};
}

// 源原色 → F-Gamut（BT.2020 原色，D65）的线性矩阵。滤镜直通管线用：
// 不再绕 BT.709 再做逐通道 clamp，避免广色域/高光被裁掉。
Matrix3 matrixForFgamut(int primaries) {
    if (primaries == 9 || primaries == 10) {          // BT.2020 原色即 F-Gamut
        return {{{1.0f, 0.0f, 0.0f}, {0.0f, 1.0f, 0.0f}, {0.0f, 0.0f, 1.0f}}};
    }
    if (primaries == 12) {                            // Display P3 (D65) → BT.2020
        return {{{ 0.753833f,  0.198597f,  0.047570f},
                 { 0.045744f,  0.941777f,  0.012479f},
                 {-0.001210f,  0.017602f,  0.983609f}}};
    }
    if (primaries == 1) {                             // BT.709 → BT.2020
        return {{{ 0.627404f,  0.329283f,  0.043313f},
                 { 0.069097f,  0.919540f,  0.011362f},
                 { 0.016391f,  0.088013f,  0.895595f}}};
    }
    return {{{1.0f, 0.0f, 0.0f}, {0.0f, 1.0f, 0.0f}, {0.0f, 0.0f, 1.0f}}};
}

// 线性 0..1 -> sRGB 码值（0..255 的浮点），8192 段足够细，配合抖动不出断层
struct SrgbLut {
    float v[8193];
};

void buildSrgbLut(SrgbLut &lut) {
    for (int i = 0; i <= 8192; i++) {
        const double x = i / 8192.0;
        const double s = x <= 0.0031308 ? 12.92 * x
                                        : 1.055 * std::pow(x, 1.0 / 2.4) - 0.055;
        lut.v[i] = static_cast<float>(std::min(std::max(s, 0.0), 1.0) * 255.0);
    }
}

inline float srgbEncode(const SrgbLut &lut, float lin) {
    if (lin <= 0.0f) return 0.0f;
    int i = static_cast<int>(lin * 8192.0f + 0.5f);
    if (i > 8192) i = 8192;
    return lut.v[i];
}

// 4x4 Bayer 抖动，避免 8bit 输出在暗部/渐变处出现色阶
constexpr float kBayer4[16] = {
        -0.46875f, 0.03125f, -0.34375f, 0.15625f,
        0.28125f, -0.21875f, 0.40625f, -0.09375f,
        -0.28125f, 0.21875f, -0.15625f, 0.34375f,
        0.46875f, -0.03125f, 0.40625f, -0.40625f,
};

// ------------------------------------------------------------------ 解码

// 0 = 让 FFmpeg 自己按核数定；调试时可强制指定，用来量线程收益
static int g_decThreads = 0;
// 块级并行的工作线程数：各块是独立 IDR，多块同时解才是真正的并行
static int g_tileWorkers = 3;

struct Decoder {
    AVCodecContext *ctx = nullptr;

    bool open(const std::vector<uint8_t> &hvcC) {
        const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
        if (codec == nullptr) {
            setError("找不到 HEVC 解码器，检查 FFmpeg 是否 --enable-decoder=hevc");
            return false;
        }
        ctx = avcodec_alloc_context3(codec);
        if (ctx == nullptr) {
            setError("avcodec_alloc_context3 失败");
            return false;
        }
        ctx->extradata = static_cast<uint8_t *>(
                av_mallocz(hvcC.size() + AV_INPUT_BUFFER_PADDING_SIZE));
        if (ctx->extradata == nullptr) {
            setError("内存不足");
            return false;
        }
        memcpy(ctx->extradata, hvcC.data(), hvcC.size());
        ctx->extradata_size = static_cast<int>(hvcC.size());
        ctx->thread_count = g_decThreads;
        ctx->thread_type = FF_THREAD_SLICE;

        const int ret = avcodec_open2(ctx, codec, nullptr);
        if (ret < 0) {
            setError("avcodec_open2 失败", ret);
            return false;
        }
        __android_log_print(ANDROID_LOG_INFO, "HeifDec",
                            "open: thread_count=%d active_thread_type=%d cores=%u",
                            ctx->thread_count, ctx->active_thread_type,
                            std::thread::hardware_concurrency());
        return true;
    }

    bool decode(const std::vector<uint8_t> &data, AVFrame *frame) {
        AVPacket *pkt = av_packet_alloc();
        if (pkt == nullptr) {
            setError("av_packet_alloc 失败");
            return false;
        }
        bool ok = false;
        if (av_new_packet(pkt, static_cast<int>(data.size())) == 0) {
            memcpy(pkt->data, data.data(), data.size());
            int ret = avcodec_send_packet(ctx, pkt);
            if (ret < 0) {
                setError("送包给解码器失败", ret);
            } else {
                ret = avcodec_receive_frame(ctx, frame);
                if (ret == 0) {
                    ok = true;
                } else if (ret == AVERROR(EAGAIN)) {
                    avcodec_send_packet(ctx, nullptr);
                    ok = avcodec_receive_frame(ctx, frame) == 0;
                } else {
                    setError("解码失败", ret);
                }
            }
        }
        av_packet_free(&pkt);
        return ok;
    }

    void flush() {
        if (ctx != nullptr) avcodec_flush_buffers(ctx);
    }

    void close() {
        if (ctx != nullptr) avcodec_free_context(&ctx);
    }
};

// ---------------------------------------------------------------- 图块缓存
//
// 平移出旧范围之后要重新解的那块，熵解码 195~337ms、色彩转换只要 45~56ms。
// 而同一张图的同一块像素永远不变 —— 所以把"解码之后的 10bit 平面"直接落盘：
// 命中就跳过熵解码，只做转换。iOS 相册"拖回去立刻清楚"靠的也是同一件事
// （它是靠导入时预生成多级派生图，我们是按需落盘，效果一样但不占导入时间）。
//
// 文件格式（小端，一块一个文件，写完 rename 保证原子）：
//   "HTL2" | int32 w,h,fmt,ls[4] | 三个平面的原始数据（ls[i] * 平面行数 字节）
//
// 为什么缓存的是"YUV 平面"而不是 RGBA：HDR/SDR 两种输出共用同一份，
// 切换色彩模式不用重解；而且 10bit 平面 22.5MB，RGBA_8888 要约 45MB。
std::mutex g_cacheMutex;
std::string g_cacheDir;
int64_t g_cacheBytes = 0;
// 上限 800MB：一张 61MP 图 6 块共 129MB，够最近 6 张来回切都还是热的。
// 手机上这点空间基本不占（61MP 用户相册本身就是 GB 级），
// 但换来的是翻回去看哪张都能立刻放大，而不是重解 0.5s。
const int64_t kCacheLimit = 800LL * 1024 * 1024;

void setCacheDir(const std::string &dir) {
    std::lock_guard<std::mutex> lk(g_cacheMutex);
    g_cacheDir = dir;
    g_cacheBytes = 0;
}

std::string cacheDirCopy() {
    std::lock_guard<std::mutex> lk(g_cacheMutex);
    return g_cacheDir;
}

int planeRows(int fmt, int plane, int h) {
    if (plane == 0 || plane > 2) return h;
    const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(static_cast<AVPixelFormat>(fmt));
    if (d == nullptr) return h;
    return (h + (1 << d->log2_chroma_h) - 1) >> d->log2_chroma_h;
}

// key 里必须带 size + mtime：测试时同一个路径会被反复覆盖写新图，
// 只靠 inode 会命中上一张图的缓存（表现为"放大后看到的不是这张图的内容"）。
std::string tileFileName(const struct stat &st, int idx) {
    const long long mt = static_cast<long long>(st.st_mtim.tv_sec) * 1000000000LL + st.st_mtim.tv_nsec;
    char name[192];
    snprintf(name, sizeof(name), "%llx_%llx_%llx_%lld_t%d.bin",
             static_cast<unsigned long long>(st.st_dev),
             static_cast<unsigned long long>(st.st_ino),
             static_cast<unsigned long long>(mt),
             static_cast<long long>(st.st_size), idx);
    return name;
}

// 命中返回 true，并让 frame 指向 store（调用方保证 store 活得比 frame 用法久）
bool cacheLoad(const std::string &dir, const std::string &name,
               AVFrame *frame, std::vector<uint8_t> &store) {
    if (dir.empty()) return false;
    const std::string path = dir + "/" + name;
    FILE *fp = fopen(path.c_str(), "rb");
    if (fp == nullptr) return false;
    char magic[4] = {0};
    int32_t hdr[7] = {0};
    bool ok = fread(magic, 1, 4, fp) == 4 && std::memcmp(magic, "HTL2", 4) == 0 &&
              fread(hdr, sizeof(int32_t), 7, fp) == 7;
    if (!ok) {
        fclose(fp);
        return false;
    }
    const int w = hdr[0], h = hdr[1], fmt = hdr[2];
    const int ls[4] = {hdr[3], hdr[4], hdr[5], hdr[6]};
    if (w <= 0 || h <= 0 || fmt <= 0) {
        fclose(fp);
        return false;
    }
    int64_t total = 0;
    int64_t off[4] = {0, 0, 0, 0};
    for (int i = 0; i < 4; i++) {
        if (ls[i] <= 0) continue;
        off[i] = total;
        total += static_cast<int64_t>(ls[i]) * planeRows(fmt, i, h);
    }
    if (total <= 0) {
        fclose(fp);
        return false;
    }
    store.resize(static_cast<size_t>(total));
    const bool got = fread(store.data(), 1, static_cast<size_t>(total), fp) == static_cast<size_t>(total);
    fclose(fp);
    if (!got) return false;
    // 命中即刷新 mtime，让 cacheTrim 的"写到最久"近似变成"访问最久"（LRU）
    utimensat(AT_FDCWD, path.c_str(), nullptr, 0);

    frame->width = w;
    frame->height = h;
    frame->format = fmt;
    for (int i = 0; i < 4; i++) {
        frame->data[i] = ls[i] > 0 ? store.data() + off[i] : nullptr;
        frame->linesize[i] = ls[i];
    }
    return true;
}

bool cacheSave(const std::string &dir, const std::string &name, const AVFrame *f) {
    if (dir.empty() || f == nullptr || f->width <= 0 || f->height <= 0) return false;
    int64_t total = 0;
    for (int i = 0; i < 4; i++) {
        if (f->data[i] == nullptr || f->linesize[i] <= 0) continue;
        total += static_cast<int64_t>(f->linesize[i]) * planeRows(f->format, i, f->height);
    }
    if (total <= 0) return false;

    const std::string path = dir + "/" + name;
    // 临时名带原子序号：多线程写同一块（整图 vs 补丁并发）时不互相踩
    static std::atomic<uint64_t> tmpSeq{0};
    char suffix[64];
    snprintf(suffix, sizeof(suffix), ".tmp.%llu",
             static_cast<unsigned long long>(++tmpSeq));
    const std::string tmp = path + suffix;
    FILE *fp = fopen(tmp.c_str(), "wb");
    if (fp == nullptr) return false;
    const int32_t hdr[7] = {f->width, f->height, f->format,
                            f->linesize[0], f->linesize[1], f->linesize[2], f->linesize[3]};
    bool ok = fwrite("HTL2", 1, 4, fp) == 4 && fwrite(hdr, sizeof(int32_t), 7, fp) == 7;
    for (int i = 0; ok && i < 4; i++) {
        if (f->data[i] == nullptr || f->linesize[i] <= 0) continue;
        const int64_t n = static_cast<int64_t>(f->linesize[i]) * planeRows(f->format, i, f->height);
        ok = fwrite(f->data[i], 1, static_cast<size_t>(n), fp) == static_cast<size_t>(n);
    }
    ok = (fclose(fp) == 0) && ok;
    if (!ok) {
        unlink(tmp.c_str());
        return false;
    }
    if (rename(tmp.c_str(), path.c_str()) != 0) {
        unlink(tmp.c_str());
        return false;
    }
    std::lock_guard<std::mutex> lk(g_cacheMutex);
    g_cacheBytes += total;
    return true;
}

// 超上限就按"最久没被写过"删掉 1/4。不做真正的访问时间（touch 每次都要 syscall），
// 命中读的时候顺手 utimensat 一下就够把热块留在里面了。
void cacheTrim(const std::string &dir) {
    {
        std::lock_guard<std::mutex> lk(g_cacheMutex);
        if (g_cacheBytes < kCacheLimit) return;
    }
    // 只在超限时扫一次目录（几十个文件，开销可以忽略）
    struct Entry {
        std::string path;
        int64_t size;
        int64_t mtime;
    };
    std::vector<Entry> all;
    int64_t total = 0;
    DIR *d = opendir(dir.c_str());
    if (d == nullptr) return;
    while (struct dirent *e = readdir(d)) {
        if (e->d_name[0] == '.') continue;
        const std::string p = dir + "/" + e->d_name;
        struct stat st {};
        if (stat(p.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) continue;
        all.push_back({p, static_cast<int64_t>(st.st_size),
                       static_cast<int64_t>(st.st_mtim.tv_sec) * 1000000000LL + st.st_mtim.tv_nsec});
        total += static_cast<int64_t>(st.st_size);
    }
    closedir(d);
    if (total < kCacheLimit) {
        std::lock_guard<std::mutex> lk(g_cacheMutex);
        g_cacheBytes = total;
        return;
    }
    std::sort(all.begin(), all.end(), [](const Entry &a, const Entry &b) {
        return a.mtime > b.mtime;   // 新的在前
    });
    int64_t keep = 0;
    const int64_t target = kCacheLimit * 3 / 4;
    for (auto &e : all) {
        keep += e.size;
        if (keep > target) unlink(e.path.c_str());
    }
    std::lock_guard<std::mutex> lk(g_cacheMutex);
    g_cacheBytes = std::min(keep, target);
}

// 把一帧的 (sx,sy) 当原点，算出各平面的起始指针。
// 4:2:2 / 4:2:0 的色度平面在水平和/或垂直方向上都是半分辨率，偏移量要跟着减半，
// 否则裁出来的色度会整体错位（表现为裁切区边缘串色、色块）。
bool planePtrs(AVFrame *frame, int sx, int sy, uint8_t *out[4]) {
    const AVPixFmtDescriptor *desc =
            av_pix_fmt_desc_get(static_cast<AVPixelFormat>(frame->format));
    if (desc == nullptr) {
        setError("未知的像素格式");
        return false;
    }
    for (int i = 0; i < 4; i++) {
        out[i] = nullptr;
        if (frame->data[i] == nullptr) continue;
        const bool chroma = (i == 1 || i == 2);
        const int px = chroma ? (sx >> desc->log2_chroma_w) : sx;
        const int py = chroma ? (sy >> desc->log2_chroma_h) : sy;
        const int step = desc->comp[i].step > 0 ? desc->comp[i].step : 1;
        out[i] = frame->data[i] + static_cast<int64_t>(py) * frame->linesize[i]
                 + static_cast<int64_t>(px) * step;
    }
    return true;
}

// 缩放方式：缩小时必须做区域平均，双线性在缩 2~3 倍时会跳采样，
// 高频内容直接混叠成摩尔纹（LED 灯点糊成一片就是这么来的）。
int swsFlagFor(int srcW, int dstW) {
    if (dstW <= 0) return SWS_BICUBIC;
    const double factor = static_cast<double>(srcW) / dstW;
    return factor >= 1.5 ? (SWS_AREA | SWS_ACCURATE_RND) : SWS_BICUBIC;
}

// 把一帧里 (sx,sy,w,h) 这块缩放并画到 bitmap 的指定矩形里（8bit，走 sws 自带转换）
bool drawToRectAt(AVFrame *frame, int sx, int sy, int srcW, int srcH,
                  uint8_t *base, int stride, int dstX, int dstY, int dstW, int dstH,
                  const AVColorSpace cs, int fullRange) {
    SwsContext *sws = sws_getContext(srcW, srcH, static_cast<AVPixelFormat>(frame->format),
                                     dstW, dstH, AV_PIX_FMT_RGBA,
                                     swsFlagFor(srcW, dstW), nullptr, nullptr, nullptr);
    if (sws == nullptr) {
        setError("创建 sws 上下文失败");
        return false;
    }
    sws_setColorspaceDetails(sws, sws_getCoefficients(swsCsFromMatrix(cs)), fullRange,
                             sws_getCoefficients(SWS_CS_ITU709), 1, 0, 1 << 16, 1 << 16);

    uint8_t *srcData[4];
    if (!planePtrs(frame, sx, sy, srcData)) {
        sws_freeContext(sws);
        return false;
    }
    uint8_t *dstData[4] = {base + static_cast<int64_t>(dstY) * stride + dstX * 4, nullptr, nullptr, nullptr};
    int dstLinesize[4] = {stride, 0, 0, 0};

    const int scaled = sws_scale(sws, srcData, frame->linesize, 0, srcH, dstData, dstLinesize);
    sws_freeContext(sws);

    if (scaled <= 0) {
        setError("sws_scale 失败");
        return false;
    }
    return true;
}

bool drawToRect(AVFrame *frame, int srcW, int srcH, uint8_t *base, int stride,
                int dstX, int dstY, int dstW, int dstH, const AVColorSpace cs,
                int fullRange) {
    return drawToRectAt(frame, 0, 0, srcW, srcH, base, stride, dstX, dstY, dstW, dstH,
                        cs, fullRange);
}

// 缩放并输出 RGBA1010102（只做矩阵，不做传递函数，后面自己算）
bool drawTileToRgb10At(AVFrame *frame, int sx, int sy, int srcW, int srcH,
                       uint8_t *dst, int dstStride, int dstW, int dstH,
                       int matrix, int fullRange) {
    // 缩小一律区域平均：双线性在缩 2.8 倍（整幅到屏幕）时等于跳采样，必然出摩尔纹
    const int flag = swsFlagFor(srcW, dstW);
    SwsContext *sws = sws_getContext(srcW, srcH, static_cast<AVPixelFormat>(frame->format),
                                     dstW, dstH, AV_PIX_FMT_X2RGB10,
                                     flag, nullptr, nullptr, nullptr);
    if (sws == nullptr) {
        setError("创建 sws 上下文失败（10bit 输出）");
        return false;
    }
    sws_setColorspaceDetails(sws, sws_getCoefficients(swsCsFromMatrix(matrix)), fullRange,
                             sws_getCoefficients(SWS_CS_ITU709), 1, 0, 1 << 16, 1 << 16);
    uint8_t *srcData[4];
    if (!planePtrs(frame, sx, sy, srcData)) {
        sws_freeContext(sws);
        return false;
    }
    uint8_t *d[4] = {dst, nullptr, nullptr, nullptr};
    int ls[4] = {dstStride, 0, 0, 0};
    const int scaled = sws_scale(sws, srcData, frame->linesize, 0, srcH, d, ls);
    sws_freeContext(sws);
    if (scaled <= 0) {
        setError("sws_scale 失败（10bit 输出）");
        return false;
    }
    return true;
}

bool drawTileToRgb10(AVFrame *frame, int srcW, int srcH, uint8_t *dst, int dstStride,
                     int dstW, int dstH, int matrix, int fullRange) {
    return drawTileToRgb10At(frame, 0, 0, srcW, srcH, dst, dstStride, dstW, dstH,
                             matrix, fullRange);
}

// ---------------------------------------------------------------- HDR 输出
//
// 思路：不走 sws 的色彩转换（它只做矩阵、不懂传递函数），改成
//   YUV --sws--> RGBA1010102 --自己算--> 线性扩展 sRGB 半浮点
// 线性光里做 BT.2020 -> BT.709 的色域转换，高光按 1.0 = 203nit 的约定留给系统
// 去做 tone mapping（屏幕有多少亮度就映射到多少）。

inline uint16_t f2h(float f) {
    uint32_t x;
    memcpy(&x, &f, 4);
    const uint32_t sign = (x >> 16) & 0x8000;
    int32_t exp = static_cast<int32_t>((x >> 23) & 0xFF) - 127 + 15;
    const uint32_t mant = x & 0x7FFFFF;
    if (exp <= 0) return static_cast<uint16_t>(sign);
    if (exp >= 31) return static_cast<uint16_t>(sign | 0x7BFF);
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (mant >> 13));
}

inline float h2f(uint16_t h) {
    const uint32_t sign = (static_cast<uint32_t>(h & 0x8000) << 16);
    const uint32_t exp = (h >> 10) & 0x1F;
    const uint32_t mant = h & 0x3FF;
    uint32_t x;
    if (exp == 0) {
        if (mant == 0) {
            x = sign;
        } else {
            double v = static_cast<double>(mant) * std::pow(2.0, -24.0);
            if (sign) v = -v;
            return static_cast<float>(v);
        }
    } else if (exp == 31) {
        x = sign | 0x7F800000u | (mant << 13);
    } else {
        x = sign | ((exp - 15 + 127) << 23) | (mant << 13);
    }
    float f;
    memcpy(&f, &x, 4);
    return f;
}

// 10bit 码值 -> 线性光。
// HLG：这里只做逆 OETF，得到场景线性光（0..1）。OOTF 是亮度域的统一增益
//      （三通道同乘 Y^(γ-1)），不能逐通道做 gamma，否则高饱和颜色会被额外增艳、
//      色相偏移；拿到 R/G/B 三通道后在 convertTile 里按亮度算。
// PQ ：直接输出显示线性光（单位 SDR 白 = 1.0，即 203nit）。
void buildLinearLut(int transfer, float *lut) {
    constexpr double kRefWhite = 203.0;
    for (int i = 0; i < 1024; i++) {
        const double e = i / 1023.0;
        double lin;
        if (transfer == 18) {  // HLG：逆 OETF（场景线性）
            if (e <= 0.5) lin = e * e / 3.0;
            else lin = (std::exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
        } else {              // PQ
            const double m1 = 0.1593017578125, m2 = 78.84375;
            const double c1 = 0.8359375, c2 = 18.8515625, c3 = 18.6875;
            const double p = std::pow(e, 1.0 / m2);
            const double num = std::max(p - c1, 0.0);
            const double den = c2 - c3 * p;
            const double y = den > 1e-9 ? std::pow(num / den, 1.0 / m1) : 0.0;
            lin = y * 10000.0 / kRefWhite;
        }
        lut[i] = static_cast<float>(lin);
    }
}

// BT.2100 HLG OOTF：显示线性 RGB = Y^(γ-1) × 场景线性 RGB，三通道共用同一个增益。
// 场景线性值域 0..1，按 1024 段查表 + 线性插值；乘 kHlgPeak 归一到 203nit 白 = 1.0。
struct HlgOotfLut {
    static constexpr int N = 1024;
    float gain[N + 1];
    HlgOotfLut() {
        for (int i = 0; i <= N; i++) {
            const double y = static_cast<double>(i) / N;
            gain[i] = static_cast<float>(std::pow(y, 0.2) * kHlgPeak);
        }
    }
    inline float operator()(float y) const {
        if (!(y > 0.0f)) return 0.0f;
        if (y >= 1.0f) return gain[N];
        const float pos = y * N;
        const int i = static_cast<int>(pos);
        const float f = pos - static_cast<float>(i);
        return gain[i] + (gain[i + 1] - gain[i]) * f;
    }
};

const HlgOotfLut &hlgOotf() {
    static const HlgOotfLut lut;
    return lut;
}

inline void applyHlgOotf(const HlgOotfLut *ootf, float &r, float &g, float &b) {
    if (ootf == nullptr) return;
    // HLG/BT.2020 亮度系数（与下方 F-Gamut 亮度一致）
    const float y = 0.2627f * r + 0.6780f * g + 0.0593f * b;
    const float k = (*ootf)(y);
    r *= k;
    g *= k;
    b *= k;
}

// 10bit 缓冲 -> 目标像素。
// 关键点：增益算在亮度上，三个通道乘同一个 k，色度不变；膝点以下 k==1，
// 所以 SDR / HDR 两种输出在膝点以下是逐像素一致的。
void convertTile(const uint8_t *src, int srcStride, int w, int h,
                 uint8_t *dst, int dstStride, const float *lut, const SrgbLut &srgb,
                 const ToneCurve &curve, const Matrix3 &mat, bool hdrOut, int dstY0,
                 bool fgamutOut, bool linearOut = false, const HlgOotfLut *ootf = nullptr) {
    for (int y = 0; y < h; y++) {
        auto *row = reinterpret_cast<const uint32_t *>(src + static_cast<int64_t>(y) * srcStride);
        const int by = (dstY0 + y) & 3;
        if (hdrOut) {
            auto *out = reinterpret_cast<uint16_t *>(dst + static_cast<int64_t>(y) * dstStride);
            for (int x = 0; x < w; x++) {
                const uint32_t v = row[x];
                float r = lut[(v >> 20) & 0x3FF];
                float g = lut[(v >> 10) & 0x3FF];
                float b = lut[v & 0x3FF];
                applyHlgOotf(ootf, r, g, b);
                const float rr = mat.m[0][0] * r + mat.m[0][1] * g + mat.m[0][2] * b;
                const float gg = mat.m[1][0] * r + mat.m[1][1] * g + mat.m[1][2] * b;
                const float bb = mat.m[2][0] * r + mat.m[2][1] * g + mat.m[2][2] * b;
                const float luma = fgamutOut ? (0.2627f * rr + 0.6780f * gg + 0.0593f * bb)
                                             : (0.2126f * rr + 0.7152f * gg + 0.0722f * bb);
                if (fgamutOut) {
                    const float k = luma > 1e-6f ? curve(luma) / luma : 0.0f;
                    out[x * 4 + 0] = f2h(std::min(std::max(rr * k, 0.0f), curve.dstMax));
                    out[x * 4 + 1] = f2h(std::min(std::max(gg * k, 0.0f), curve.dstMax));
                    out[x * 4 + 2] = f2h(std::min(std::max(bb * k, 0.0f), curve.dstMax));
                } else {
                    // 与 SDR 底图同一颜色规则：亮度域统一增益 + 保亮度/色相的软色域压缩，
                    // 只把上限从 1.0 换成屏幕 HDR 峰值。宽色域高光不再逐通道硬裁导致偏色。
                    const float lumaOut = luma > 1e-6f
                                          ? std::min(std::max(curve(luma), 0.0f), curve.dstMax)
                                          : 0.0f;
                    const float k = luma > 1e-6f ? lumaOut / luma : 0.0f;
                    float ro = rr * k, go = gg * k, bo = bb * k;
                    const float maxOut = curve.dstMax;
                    // HDR 输出位图是 LINEAR_EXTENDED_SRGB（scRGB 线性，允许 -0.5..7.499）：
                    // BT.2020/P3 转 709 后落在 sRGB 三角外的颜色表现为负通道，
                    // 不再把它去饱和压回 0，保留到 scRGB 下界 -0.5，广色域颜色与饱和度才能留下来。
                    const float kMinExt = -0.5f;
                    const float mx = std::max(ro, std::max(go, bo));
                    if (mx > maxOut) {
                        const float sc = maxOut / mx;
                        ro *= sc;
                        go *= sc;
                        bo *= sc;
                    }
                    out[x * 4 + 0] = f2h(std::min(std::max(ro, kMinExt), maxOut));
                    out[x * 4 + 1] = f2h(std::min(std::max(go, kMinExt), maxOut));
                    out[x * 4 + 2] = f2h(std::min(std::max(bo, kMinExt), maxOut));
                }
                out[x * 4 + 3] = f2h(1.0f);
            }
        } else if (linearOut) {
            // 新版 SDR 底图：先把完整线性 HDR 原样落到 half 缓冲（不压高光、不裁切），
            // 等整图/补丁解完再做 Base/Detail 分离的局部色调映射。
            auto *out = reinterpret_cast<uint16_t *>(dst + static_cast<int64_t>(y) * dstStride);
            for (int x = 0; x < w; x++) {
                const uint32_t v = row[x];
                float r = lut[(v >> 20) & 0x3FF];
                float g = lut[(v >> 10) & 0x3FF];
                float b = lut[v & 0x3FF];
                applyHlgOotf(ootf, r, g, b);
                const float rr = mat.m[0][0] * r + mat.m[0][1] * g + mat.m[0][2] * b;
                const float gg = mat.m[1][0] * r + mat.m[1][1] * g + mat.m[1][2] * b;
                const float bb = mat.m[2][0] * r + mat.m[2][1] * g + mat.m[2][2] * b;
                out[x * 4 + 0] = f2h(rr);
                out[x * 4 + 1] = f2h(gg);
                out[x * 4 + 2] = f2h(bb);
                out[x * 4 + 3] = f2h(1.0f);
            }
        } else {
            uint8_t *out = dst + static_cast<int64_t>(y) * dstStride;
            for (int x = 0; x < w; x++) {
                const uint32_t v = row[x];
                float r = lut[(v >> 20) & 0x3FF];
                float g = lut[(v >> 10) & 0x3FF];
                float b = lut[v & 0x3FF];
                applyHlgOotf(ootf, r, g, b);
                const float rr = mat.m[0][0] * r + mat.m[0][1] * g + mat.m[0][2] * b;
                const float gg = mat.m[1][0] * r + mat.m[1][1] * g + mat.m[1][2] * b;
                const float bb = mat.m[2][0] * r + mat.m[2][1] * g + mat.m[2][2] * b;
                const float luma = fgamutOut ? (0.2627f * rr + 0.6780f * gg + 0.0593f * bb)
                                             : (0.2126f * rr + 0.7152f * gg + 0.0722f * bb);
                const float lumaOut = luma > 1e-6f ? std::min(curve(luma), 1.0f) : 0.0f;
                const float k = luma > 1e-6f ? lumaOut / luma : 0.0f;
                float ro = rr * k, go = gg * k, bo = bb * k;
                // 转 BT.709 后宽色域高光会超出 0..1：不能逐通道硬 clamp（会把天空/电线压平、偏青），
                // 而是以亮度为轴做最小去饱和，把三通道收进色域，保住亮度关系和层次。
                float chr = 1.0f;
                const float ch[3] = {ro, go, bo};
                for (int ci = 0; ci < 3; ci++) {
                    const float dv = ch[ci] - lumaOut;
                    if (dv > 1e-6f) {
                        chr = std::min(chr, (1.0f - lumaOut) / dv);
                    } else if (dv < -1e-6f) {
                        chr = std::min(chr, lumaOut / (-dv));
                    }
                }
                chr = std::min(std::max(chr, 0.0f), 1.0f);
                ro = lumaOut + (ro - lumaOut) * chr;
                go = lumaOut + (go - lumaOut) * chr;
                bo = lumaOut + (bo - lumaOut) * chr;
                const float d = kBayer4[by * 4 + (x & 3)];
                int ir = static_cast<int>(
                        srgbEncode(srgb, std::min(std::max(ro, 0.0f), 1.0f)) + d + 0.5f);
                int ig = static_cast<int>(
                        srgbEncode(srgb, std::min(std::max(go, 0.0f), 1.0f)) + d + 0.5f);
                int ib = static_cast<int>(
                        srgbEncode(srgb, std::min(std::max(bo, 0.0f), 1.0f)) + d + 0.5f);
                out[x * 4 + 0] = static_cast<uint8_t>(ir < 0 ? 0 : (ir > 255 ? 255 : ir));
                out[x * 4 + 1] = static_cast<uint8_t>(ig < 0 ? 0 : (ig > 255 ? 255 : ig));
                out[x * 4 + 2] = static_cast<uint8_t>(ib < 0 ? 0 : (ib > 255 ? 255 : ib));
                out[x * 4 + 3] = 255;
            }
        }
    }
}

// ------------------------------------------------------ 新版 SDR 底图（Base/Detail）
//
// 目标：像 Ultra HDR 的 SDR 底图那样——颜色、局部细节和层次都在，只是整体没那么亮。
// 做法：把亮度拆成低频 Base 与高频 Detail：
//   · Base 在 1/4 分辨率的 log2 亮度域上做双边滤波（细电线/发丝被平均掉，建筑/天空大边缘保留）；
//   · 只对 Base 套全局 shoulder 曲线（整体亮度下降）；
//   · Detail 原幅度加回（电线、纹理不会被肩部斜率吃掉）；
//   · 颜色只在亮度域求统一增益，BT.709 边界做保亮度软色域压缩，不逐通道硬裁。
// Base 用双边滤波而不是普通高斯，是为了避免大边缘两侧出现亮/暗光晕。

struct LogToneLut {
    static constexpr int N = 2048;
    float lut[N + 1];
    float lo = -12.0f;
    float hi = 2.4f;

    void build(const ToneCurve &curve, float srcMax) {
        hi = std::log2(std::max(srcMax, 1.01f));
        for (int i = 0; i <= N; i++) {
            const float L = lo + (hi - lo) * static_cast<float>(i) / N;
            const float lin = std::exp2(L);
            float out = curve(std::min(lin, srcMax));
            if (!(out > 1e-6f)) out = 1e-6f;
            lut[i] = std::log2(out);
        }
    }

    inline float operator()(float L) const {
        if (L <= lo) return lut[0];
        if (L >= hi) return lut[N];
        const float pos = (L - lo) * (N / (hi - lo));
        const int i = static_cast<int>(pos);
        const float f = pos - static_cast<float>(i);
        return lut[i] + (lut[i + 1] - lut[i]) * f;
    }
};

// 参考 HDR 曲线的局部对比度（对数斜率 d logYout / d logYin）。
// SDR 底图的高频 Detail 乘上这个斜率后，亮部里电线/纹理的相对反差与 HDR 输出一致，
// 切换时才是"同一张图只是变暗"，而不是 SDR 反而比 HDR 更锐、更硬。
struct LogSlopeLut {
    static constexpr int N = 2048;
    float lut[N + 1];
    float lo = -12.0f;
    float hi = 2.4f;

    void build(const ToneCurve &curve, float srcMax) {
        hi = std::log2(std::max(srcMax, 1.01f));
        for (int i = 0; i <= N; i++) {
            const float L = lo + (hi - lo) * static_cast<float>(i) / N;
            const float y = std::exp2(L);
            const float y0 = std::max(y / 1.004f, 1e-6f);
            const float y1 = std::min(y * 1.004f, srcMax);
            const float o0 = std::max(curve(y0), 1e-6f);
            const float o1 = std::max(curve(y1), 1e-6f);
            const float dl = std::log2(y1) - std::log2(y0);
            float s = dl > 1e-6f ? (std::log2(o1) - std::log2(o0)) / dl : 1.0f;
            lut[i] = std::clamp(s, 0.0f, 1.0f);
        }
    }

    inline float operator()(float L) const {
        if (L <= lo) return lut[0];
        if (L >= hi) return lut[N];
        const float pos = (L - lo) * (N / (hi - lo));
        const int i = static_cast<int>(pos);
        const float f = pos - static_cast<float>(i);
        return lut[i] + (lut[i + 1] - lut[i]) * f;
    }
};

// 1/4 分辨率 log2 亮度底图：块内先平均线性亮度（避免单根黑电线被 log 放大），再取 log2；
// 然后做两遍双边滤波：空间 sigma 3 格（≈12 原图像素），值域 sigma 0.45 stop。
void buildBaseGrid(const uint16_t *lin, int w, int h, int strideBytes,
                   std::vector<float> &grid, int &bw, int &bh) {
    constexpr int BS = 4;
    bw = (w + BS - 1) / BS;
    bh = (h + BS - 1) / BS;
    grid.resize(static_cast<size_t>(bw) * bh);

    for (int by = 0; by < bh; by++) {
        const int y0 = by * BS;
        const int y1 = std::min(h, y0 + BS);
        for (int bx = 0; bx < bw; bx++) {
            const int x0 = bx * BS;
            const int x1 = std::min(w, x0 + BS);
            double sum = 0.0;
            int cnt = 0;
            for (int y = y0; y < y1; y++) {
                const auto *row = reinterpret_cast<const uint16_t *>(
                        reinterpret_cast<const uint8_t *>(lin) + static_cast<int64_t>(y) * strideBytes);
                for (int x = x0; x < x1; x++) {
                    const float r = h2f(row[x * 4 + 0]);
                    const float g = h2f(row[x * 4 + 1]);
                    const float b = h2f(row[x * 4 + 2]);
                    float Y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    if (!(Y > 0.0f)) Y = 0.0f;
                    sum += std::min(static_cast<double>(Y), 64.0);
                    cnt++;
                }
            }
            const float meanY = cnt > 0 ? static_cast<float>(sum / cnt) : 0.0f;
            grid[static_cast<size_t>(by) * bw + bx] = std::log2(std::max(meanY, 1e-5f));
        }
    }

    // 值域权重查表（0..4 stop，256 档），避免每个邻域都算 exp
    constexpr int R = 5;
    constexpr float kRangeSigma = 0.45f;
    constexpr int RN = 256;
    float rangeW[RN + 1];
    const float rangeCut = 4.0f;
    for (int i = 0; i <= RN; i++) {
        const float d = rangeCut * i / RN;
        rangeW[i] = std::exp(-(d * d) / (2.0f * kRangeSigma * kRangeSigma));
    }
    float spatialW[2 * R + 1][2 * R + 1];
    for (int dy = -R; dy <= R; dy++) {
        for (int dx = -R; dx <= R; dx++) {
            const float d2 = static_cast<float>(dx * dx + dy * dy);
            spatialW[dy + R][dx + R] = std::exp(-d2 / (2.0f * 3.0f * 3.0f));
        }
    }

    std::vector<float> tmp(grid.size());
    for (int pass = 0; pass < 2; pass++) {
        const std::vector<float> &src = (pass == 0) ? grid : tmp;
        std::vector<float> &dst = (pass == 0) ? tmp : grid;
        #pragma omp parallel for schedule(static)
        for (int y = 0; y < bh; y++) {
            for (int x = 0; x < bw; x++) {
                const float c = src[static_cast<size_t>(y) * bw + x];
                float acc = 0.0f, wsum = 0.0f;
                for (int dy = -R; dy <= R; dy++) {
                    const int yy = std::clamp(y + dy, 0, bh - 1);
                    for (int dx = -R; dx <= R; dx++) {
                        const int xx = std::clamp(x + dx, 0, bw - 1);
                        const float v = src[static_cast<size_t>(yy) * bw + xx];
                        const float d = std::fabs(v - c);
                        float rw = 0.0f;
                        if (d < rangeCut) {
                            const float pos = d * (RN / rangeCut);
                            const int i = static_cast<int>(pos);
                            rw = rangeW[i] + (rangeW[i + 1] - rangeW[i]) * (pos - static_cast<float>(i));
                        }
                        const float wgt = spatialW[dy + R][dx + R] * rw;
                        acc += v * wgt;
                        wsum += wgt;
                    }
                }
                dst[static_cast<size_t>(y) * bw + x] = wsum > 1e-6f ? acc / wsum : c;
            }
        }
    }
}

inline float sampleBaseBilinear(const std::vector<float> &grid, int bw, int bh, int x, int y) {
    constexpr float BS = 4.0f;
    const float fx = (static_cast<float>(x) + 0.5f) / BS - 0.5f;
    const float fy = (static_cast<float>(y) + 0.5f) / BS - 0.5f;
    const int x0 = static_cast<int>(std::floor(fx));
    const int y0 = static_cast<int>(std::floor(fy));
    const float tx = fx - static_cast<float>(x0);
    const float ty = fy - static_cast<float>(y0);
    const int xa = std::clamp(x0, 0, bw - 1);
    const int xb = std::clamp(x0 + 1, 0, bw - 1);
    const int ya = std::clamp(y0, 0, bh - 1);
    const int yb = std::clamp(y0 + 1, 0, bh - 1);
    const float v00 = grid[static_cast<size_t>(ya) * bw + xa];
    const float v10 = grid[static_cast<size_t>(ya) * bw + xb];
    const float v01 = grid[static_cast<size_t>(yb) * bw + xa];
    const float v11 = grid[static_cast<size_t>(yb) * bw + xb];
    const float top = v00 + (v10 - v00) * tx;
    const float bot = v01 + (v11 - v01) * tx;
    return top + (bot - top) * ty;
}

// 把线性 half 缓冲渲染成 ARGB_8888 SDR 底图。按行分 band 并行。
void renderLocalSdr(const uint16_t *lin, int w, int h, int linStride,
                    uint8_t *dst, int dstStride, const std::vector<float> &grid,
                    int bw, int bh, const LogToneLut &tone, const LogSlopeLut &detailSlope,
                    const SrgbLut &srgb, int dstY0) {
    constexpr float kDetailGain = 1.0f;
    constexpr float kSoftKnee = 0.92f;
    constexpr float kSoftRange = 1.0f - kSoftKnee;

    for (int y = 0; y < h; y++) {
        const auto *row = reinterpret_cast<const uint16_t *>(
                reinterpret_cast<const uint8_t *>(lin) + static_cast<int64_t>(y) * linStride);
        uint8_t *out = dst + static_cast<int64_t>(y) * dstStride;
        const int by = (dstY0 + y) & 3;
        for (int x = 0; x < w; x++) {
            const float r = h2f(row[x * 4 + 0]);
            const float g = h2f(row[x * 4 + 1]);
            const float b = h2f(row[x * 4 + 2]);
            float Y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            const bool isBlack = !(Y > 1e-5f);
            if (isBlack) Y = 1e-5f;

            const float L = std::log2(Y);
            const float B = sampleBaseBilinear(grid, bw, bh, x, dstY0 + y);
            const float D = L - B;
            const float Lout = tone(B) + D * kDetailGain * detailSlope(B);
            float yOut = std::exp2(Lout);
            if (yOut > kSoftKnee) {
                const float over = yOut - kSoftKnee;
                yOut = kSoftKnee + kSoftRange * (1.0f - std::exp(-over / kSoftRange));
            }
            if (isBlack) yOut = 0.0f;
            // SDR 高亮整体降一档（线性亮度 0.20 以上平滑压到 70% 斜率）：
            // 亮天空的通道峰值回到 1.0 以内，不再需要在像素级截断/缩放，色相和饱和度原样保留；
            // 这是作用在亮度上的整体压暗，高频 Detail 的反差比例基本不变。
            if (yOut > 0.20f) {
                yOut = 0.20f + (yOut - 0.20f) * 0.60f;
            }

            const float k = Y > 1e-5f ? yOut / Y : 0.0f;
            float ro = r * k, go = g * k, bo = b * k;
            const float lumaOut = std::min(std::max(yOut, 0.0f), 1.0f);
            // 色域处理分两步，尽量只动亮度、不动色相/饱和度：
            // 1) 源广色域转 709 后出现负通道（SDR 物理上显示不了的那部分颜色）才做保亮度去饱和；
            // 2) 上界溢出（某通道 >1）不再往白里冲，而是三通道同比缩到 1.0——相当于这个像素再暗一点，
            //    色度比例完全不变。否则亮蓝天会被压成发白的浅蓝。
            float chr = 1.0f;
            const float ch[3] = {ro, go, bo};
            for (int ci = 0; ci < 3; ci++) {
                const float dv = ch[ci] - lumaOut;
                if (dv < -1e-6f) {
                    chr = std::min(chr, lumaOut / (-dv));
                }
            }
            chr = std::min(std::max(chr, 0.0f), 1.0f);
            ro = lumaOut + (ro - lumaOut) * chr;
            go = lumaOut + (go - lumaOut) * chr;
            bo = lumaOut + (bo - lumaOut) * chr;
            // 上界溢出时做保亮度去饱和（只减色度、不动亮度），保住明暗关系与细节；
            // 若按 max 通道同比缩放，亮天空会被压暗而中性电线不变，电线会消失在天空里。
            const float mx = std::max(ro, std::max(go, bo));
            if (mx > 1.0f && lumaOut < 1.0f) {
                const float sc = std::max((1.0f - lumaOut) / (mx - lumaOut), 0.0f);
                ro = lumaOut + (ro - lumaOut) * sc;
                go = lumaOut + (go - lumaOut) * sc;
                bo = lumaOut + (bo - lumaOut) * sc;
            }

            const float d = kBayer4[by * 4 + (x & 3)];
            int ir = static_cast<int>(
                    srgbEncode(srgb, std::min(std::max(ro, 0.0f), 1.0f)) + d + 0.5f);
            int ig = static_cast<int>(
                    srgbEncode(srgb, std::min(std::max(go, 0.0f), 1.0f)) + d + 0.5f);
            int ib = static_cast<int>(
                    srgbEncode(srgb, std::min(std::max(bo, 0.0f), 1.0f)) + d + 0.5f);
            out[x * 4 + 0] = static_cast<uint8_t>(ir < 0 ? 0 : (ir > 255 ? 255 : ir));
            out[x * 4 + 1] = static_cast<uint8_t>(ig < 0 ? 0 : (ig > 255 ? 255 : ig));
            out[x * 4 + 2] = static_cast<uint8_t>(ib < 0 ? 0 : (ib > 255 ? 255 : ib));
            out[x * 4 + 3] = 255;
        }
    }
}

// ------------------------------------------------ HDR→SDR：ITU-R BT.2446-1 Method A
//
// 严格按 ITU-R BT.2446-1 §4.1（Tables 2 & 3）实现，替换此前手调的 Base/Detail 与高亮斜率：
//   输入：BT.2020 线性显示光，归一化到 1000 cd/m² = 1.0（我们的 half 缓冲 1.0 = 203nit，先乘 203/1000）
//   步骤：1) R'=R^(1/2.4) → Y'=0.2627R'+0.6780G'+0.0593B'
//         2) Yp'=log(1+(rhoHDR-1)Y')/log(rhoHDR)  → 分段膝点 Yc'
//         3) Ysdr'=(rhoSDR^Yc'-1)/(rhoSDR-1)
//   色彩校正（Table 3）：f=Ysdr'/(1.1·Y')，Cb/Cr=f·(B'-Y')/1.8814、f·(R'-Y')/1.4746
//                       Ytmo'=Ysdr'-max(0.1·Cr,0)，再按 BT.2020 还原 R'G'B'
//   输出：^2.4 还原线性 → BT.2020→BT.709 → 保亮度等色相去饱和到 709 色域 → sRGB 编码 + 抖动
// 所有常量都来自标准文本，没有任何逐内容调参。
struct Bt2446Lut {
    static constexpr int N = 4096;
    float enc[static_cast<size_t>(N) + 1];   // 线性 0..1 -> x^(1/2.4)
    float dec[static_cast<size_t>(N) + 1];   // gamma 0..1 -> x^2.4
    float tone[static_cast<size_t>(N) + 1];  // Y' -> Ysdr'（三段膝点 + 输出 gamma）
    double rhoHdr = 1.0;
    double rhoSdr = 1.0;
    double invLogRho = 1.0;

    void build() {
        rhoHdr = 1.0 + 32.0 * std::pow(1000.0 / 10000.0, 1.0 / 2.4);
        rhoSdr = 1.0 + 32.0 * std::pow(100.0 / 10000.0, 1.0 / 2.4);
        invLogRho = 1.0 / std::log(rhoHdr);
        const double denom = std::max(rhoSdr - 1.0, 1e-12);
        for (int i = 0; i <= N; i++) {
            const double x = static_cast<double>(i) / N;
            enc[i] = static_cast<float>(std::pow(x, 1.0 / 2.4));
            dec[i] = static_cast<float>(std::pow(x, 2.4));
            const double yp = std::log1p((rhoHdr - 1.0) * x) * invLogRho;
            double yc;
            if (yp <= 0.7399) yc = 1.0770 * yp;
            else if (yp < 0.9909) yc = (-1.1510 * yp + 2.7811) * yp - 0.6302;
            else yc = 0.5000 * yp + 0.5000;
            const double ys = (std::pow(rhoSdr, yc) - 1.0) / denom;
            tone[i] = static_cast<float>(std::min(std::max(ys, 0.0), 1.0));
        }
    }

    inline float encAt(float x) const {
        if (!(x > 0.0f)) return 0.0f;
        const float pos = std::min(x, 1.0f) * N;
        const int i = static_cast<int>(pos);
        if (i >= N) return enc[N];
        const float f = pos - static_cast<float>(i);
        return enc[i] + (enc[i + 1] - enc[i]) * f;
    }

    inline float decAt(float x) const {
        if (!(x > 0.0f)) return 0.0f;
        const float pos = std::min(x, 1.0f) * N;
        const int i = static_cast<int>(pos);
        if (i >= N) return dec[N];
        const float f = pos - static_cast<float>(i);
        return dec[i] + (dec[i + 1] - dec[i]) * f;
    }

    inline float toneAt(float y) const {
        if (!(y > 0.0f)) return 0.0f;
        const float pos = std::min(y, 1.0f) * N;
        const int i = static_cast<int>(pos);
        if (i >= N) return tone[N];
        const float f = pos - static_cast<float>(i);
        return tone[i] + (tone[i + 1] - tone[i]) * f;
    }
};

// 把 BT.2020 线性 RGB 按 BT.2446-1 Method A 渲染成 BT.709 sRGB 8bit（按行分 band 并行）。
void renderBt2446A(const uint16_t *lin, int w, int h, int linStride,
                   uint8_t *dst, int dstStride, const Bt2446Lut &lut,
                   const SrgbLut &srgb, int dstY0) {
    // 我们的线性缓冲单位：1.0 = 203 cd/m²；标准输入单位：1.0 = 1000 cd/m²
    constexpr float kInScale = 203.0f / 1000.0f;
    // BT.2020 线性 → BT.709 线性（与 matrixForPrimaries(9) 同一组标准矩阵）
    constexpr float k2020to709[3][3] = {
            { 1.66049f, -0.58764f, -0.07285f},
            {-0.12455f,  1.13290f, -0.00835f},
            {-0.01818f, -0.10060f,  1.11878f}};
    for (int y = 0; y < h; y++) {
        const auto *row = reinterpret_cast<const uint16_t *>(
                reinterpret_cast<const uint8_t *>(lin) + static_cast<int64_t>(y) * linStride);
        uint8_t *out = dst + static_cast<int64_t>(y) * dstStride;
        const int by = (dstY0 + y) & 3;
        for (int x = 0; x < w; x++) {
            const float R = std::min(std::max(h2f(row[x * 4 + 0]) * kInScale, 0.0f), 1.0f);
            const float G = std::min(std::max(h2f(row[x * 4 + 1]) * kInScale, 0.0f), 1.0f);
            const float B = std::min(std::max(h2f(row[x * 4 + 2]) * kInScale, 0.0f), 1.0f);

            const float r1 = lut.encAt(R);
            const float g1 = lut.encAt(G);
            const float b1 = lut.encAt(B);
            const float y1 = 0.2627f * r1 + 0.6780f * g1 + 0.0593f * b1;

            const float ysdr = lut.toneAt(y1);
            float ro = 0.0f, go = 0.0f, bo = 0.0f;
            if (y1 > 1e-6f && ysdr > 1e-6f) {
                const float f = ysdr / (1.1f * y1);
                const float cb = f * (b1 - y1) / 1.8814f;
                const float cr = f * (r1 - y1) / 1.4746f;
                const float yt = ysdr - std::max(0.1f * cr, 0.0f);
                const float rt = std::min(std::max(yt + 1.4746f * cr, 0.0f), 1.0f);
                const float gt = std::min(std::max(yt - 0.164553f * cb - 0.571353f * cr, 0.0f), 1.0f);
                const float bt = std::min(std::max(yt + 1.8814f * cb, 0.0f), 1.0f);

                const float lr = lut.decAt(rt);
                const float lg = lut.decAt(gt);
                const float lb = lut.decAt(bt);
                const float rr = k2020to709[0][0] * lr + k2020to709[0][1] * lg + k2020to709[0][2] * lb;
                const float gg = k2020to709[1][0] * lr + k2020to709[1][1] * lg + k2020to709[1][2] * lb;
                const float bb = k2020to709[2][0] * lr + k2020to709[2][1] * lg + k2020to709[2][2] * lb;

                // 709 色域映射：保持线性亮度与色相，只降色度到色域边界（BT.2446-A 输出是 BT.2020，
                // 显示到 709 屏幕时必须做色域收拢；这是最小改动的饱和映射，无内容相关参数）。
                const float Y = std::min(std::max(0.2126f * rr + 0.7152f * gg + 0.0722f * bb, 0.0f), 1.0f);
                float sc = 1.0f;
                const float ch[3] = {rr, gg, bb};
                for (int ci = 0; ci < 3; ci++) {
                    const float dv = ch[ci] - Y;
                    if (dv > 1e-6f) sc = std::min(sc, (1.0f - Y) / dv);
                    else if (dv < -1e-6f) sc = std::min(sc, Y / (-dv));
                }
                sc = std::min(std::max(sc, 0.0f), 1.0f);
                ro = Y + (rr - Y) * sc;
                go = Y + (gg - Y) * sc;
                bo = Y + (bb - Y) * sc;
            }

            const float d = kBayer4[by * 4 + (x & 3)];
            int ir = static_cast<int>(srgbEncode(srgb, std::min(std::max(ro, 0.0f), 1.0f)) + d + 0.5f);
            int ig = static_cast<int>(srgbEncode(srgb, std::min(std::max(go, 0.0f), 1.0f)) + d + 0.5f);
            int ib = static_cast<int>(srgbEncode(srgb, std::min(std::max(bo, 0.0f), 1.0f)) + d + 0.5f);
            out[x * 4 + 0] = static_cast<uint8_t>(ir < 0 ? 0 : (ir > 255 ? 255 : ir));
            out[x * 4 + 1] = static_cast<uint8_t>(ig < 0 ? 0 : (ig > 255 ? 255 : ig));
            out[x * 4 + 2] = static_cast<uint8_t>(ib < 0 ? 0 : (ib > 255 ? 255 : ib));
            out[x * 4 + 3] = 255;
        }
    }
}

// 整图/局部共用的 SDR 渲染入口：统一走 ITU-R BT.2446-1 Method A。
void renderLocalSdrAll(const uint16_t *lin, int w, int h, int linStride,
                       uint8_t *dst, int dstStride, const ToneCurve &curve,
                       const SrgbLut &srgb) {
    (void)curve;
    static const Bt2446Lut lut = [] { Bt2446Lut l; l.build(); return l; }();

    int threads = static_cast<int>(std::thread::hardware_concurrency());
    if (threads <= 0) threads = 4;
    threads -= 1;
    if (threads < 1) threads = 1;
    if (threads > 6) threads = 6;
    if (threads <= 1 || h < 128) {
        renderBt2446A(lin, w, h, linStride, dst, dstStride, lut, srgb, 0);
        return;
    }
    const int band = (h + threads - 1) / threads;
    std::vector<std::thread> pool;
    for (int t = 0; t < threads; t++) {
        const int y0 = t * band;
        const int y1 = std::min(h, y0 + band);
        if (y0 >= y1) break;
        pool.emplace_back([&, y0, y1]() {
            renderBt2446A(lin + static_cast<int64_t>(y0) * (linStride / 2),
                          w, y1 - y0, linStride,
                          dst + static_cast<int64_t>(y0) * dstStride, dstStride,
                          lut, srgb, y0);
        });
    }
    for (auto &th : pool) th.join();
}

// ------------------------------------------------------------------ 解码主流程
//
// 一块 grid 图块 = 一个独立的 HEVC 帧（IDR），彼此没有参考关系，
// 所以可以按块并行：每个线程一个自己的解码器上下文，解完直接写进
// Bitmap 上属于它的那块矩形（矩形互不重叠，不用加锁）。
// 7008×4672 的 6 块图在 4 线程下约 300~400ms，比串行快 3 倍左右。

struct ColorCfg {
    // 没有可用的 colr(nclx) 时按 SDR BT.709/sRGB 处理：不能默认成 HLG/BT.2020，
    // 否则缺色彩盒的普通 SDR HEIF 会被误当 HDR 走错传输曲线与矩阵。
    int matrix = 1;
    int transfer = 1;
    int primaries = 1;      // colr 的 colour_primaries：1=BT.709，9=BT.2020，12=P3
    int fullRange = 0;
    bool hdrContent = false;
};

struct RenderTarget {
    uint8_t *base = nullptr;
    int stride = 0;
    int width = 0, height = 0;
    bool hdrOut = false;     // true: RGBA_F16 线性；false: ARGB_8888 sRGB
    bool fgamutOut = false;  // true: 滤镜直通，输出线性 F-Gamut（BT.2020 原色）不折 BT.709
    bool localSdr = false;   // true: HDR 内容出 SDR 底图，先写线性 half 缓冲再走 Base/Detail
    uint16_t *linBase = nullptr;
    int linStride = 0;
    float peak = 1.0f;       // 目标峰值（多少个 203nit）：SDR 1.0 / 屏幕余量
    bool cache = true;       // 整图解码是否复用/写入图块平面缓存（内嵌预览必须关，否则污染主图 0 号块）
};

struct Layout {
    std::vector<uint32_t> ids;   // 图块 item id，行优先
    int cols = 1;
    int tileW = 0, tileH = 0;    // grid 单元尺寸
    int width = 0, height = 0;
};

Layout layoutOf(HeifFile &hf) {
    Layout l;
    l.ids = hf.tiles;
    l.cols = hf.grid ? hf.cols : 1;
    l.width = hf.width;
    l.height = hf.height;
    if (!l.ids.empty()) {
        Item *t = hf.findItem(l.ids[0]);
        if (t != nullptr) {
            Prop *ispe = hf.findProp(*t, FOURCC('i', 's', 'p', 'e'));
            if (ispe != nullptr && ispe->w > 0 && ispe->h > 0) {
                l.tileW = ispe->w;
                l.tileH = ispe->h;
            }
        }
    }
    if (l.tileW <= 0 || l.tileH <= 0) {
        l.tileW = l.width;
        l.tileH = l.height;
    }
    return l;
}

void convertTileThreaded(const uint8_t *src, int srcStride, int w, int h,
                         uint8_t *dst, int dstStride, const float *lut, const SrgbLut &srgb,
                         const ToneCurve &curve, const Matrix3 &mat, bool hdrOut, int dstY0,
                         bool fgamutOut, bool linearOut = false,
                         const HlgOotfLut *ootf = nullptr);

// 一个线程负责 [begin, end) 这几块
void runTileRange(HeifFile &hf, const Layout &lay, const ColorCfg &cc,
                  RenderTarget &rt, const Prop *hvcc,
                  const float *linLut, const SrgbLut &srgb,
                  const ToneCurve &curve, const Matrix3 &mat,
                  size_t begin, size_t end, std::string &err,
                  const bool cacheUsable, const struct stat *fst, const std::string &cacheDir) {
    Decoder dec;
    bool opened = false;
    AVFrame *frame = av_frame_alloc();
    AVFrame *cframe = av_frame_alloc();
    if (frame == nullptr || cframe == nullptr) {
        if (frame != nullptr) av_frame_free(&frame);
        if (cframe != nullptr) av_frame_free(&cframe);
        err = "内存不足";
        return;
    }

    std::vector<uint8_t> data;
    std::vector<uint8_t> tile10;
    std::vector<uint8_t> store;
    const double sx = static_cast<double>(rt.width) / lay.width;
    const double sy = static_cast<double>(rt.height) / lay.height;
    const int bpp = rt.hdrOut ? 8 : 4;
    const bool single = (end - begin == 1);
    const HlgOotfLut *ootf = (cc.hdrContent && cc.transfer == 18) ? &hlgOotf() : nullptr;

    for (size_t i = begin; i < end; i++) {
        Item *tile = hf.findItem(lay.ids[i]);
        if (tile == nullptr) continue;

        // 先问图块缓存：HDR/SDR 切换、缩回再放大、翻回去重看都只需要做色彩转换，
        // 不用把 6 块 HEVC 再熵解码一遍（每块 195~337ms）。
        AVFrame *use = nullptr;
        const std::string cname = cacheUsable ? tileFileName(*fst, static_cast<int>(i)) : std::string();
        bool hit = false;
        if (cacheUsable && cacheLoad(cacheDir, cname, cframe, store)) {
            hit = true;
            // 旧版本把内嵌预览写进过 0 号块缓存，尺寸对不上的一律当脏数据清掉重解
            if (lay.tileW > 0 && lay.tileH > 0) {
                const double rw = static_cast<double>(cframe->width) / lay.tileW;
                const double rh = static_cast<double>(cframe->height) / lay.tileH;
                if (rw < 0.90 || rw > 1.10 || rh < 0.90 || rh > 1.10) {
                    ::remove((cacheDir + "/" + cname).c_str());
                    hit = false;
                }
            }
            if (hit) use = cframe;
        }
        if (!hit) {
            if (!opened) {
                if (!dec.open(hvcc->data)) {
                    err = "打开 HEVC 解码器失败";
                    break;
                }
                opened = true;
            }
            if (!hf.readItem(*tile, data)) {
                err = "读取图块数据失败";
                break;
            }
            dec.flush();
            if (!dec.decode(data, frame)) {
                err = "图块解码失败（第 " + std::to_string(i + 1) + " 块）";
                break;
            }
            use = frame;
            // 顺手把这块的原始平面落盘：整图解码本来就要解每一块，
            // 存一份之后用户第一次捏合放大就直接命中，不用再等 0.5s 的首次解码。
            if (cacheUsable) {
                cacheSave(cacheDir, cname, frame);
            }
        }
        if (use->width <= 0 || use->height <= 0) {
            err = "图块尺寸无效";
            break;
        }

        const int col = static_cast<int>(i) % lay.cols;
        const int row = static_cast<int>(i) / lay.cols;

        // 这块在整图坐标系里的可见区域（右/下边缘的块可能被裁掉）
        const int srcVisW = std::min(use->width, lay.width - col * lay.tileW);
        const int srcVisH = std::min(use->height, lay.height - row * lay.tileH);
        if (srcVisW <= 0 || srcVisH <= 0) continue;

        const int dx0 = static_cast<int>(std::lround(col * lay.tileW * sx));
        const int dy0 = static_cast<int>(std::lround(row * lay.tileH * sy));
        const int dx1 = static_cast<int>(
                std::lround(std::min(col * lay.tileW + srcVisW, lay.width) * sx));
        const int dy1 = static_cast<int>(
                std::lround(std::min(row * lay.tileH + srcVisH, lay.height) * sy));
        const int dw = dx1 - dx0;
        const int dh = dy1 - dy0;
        if (dw <= 0 || dh <= 0) continue;

        const AVColorSpace cs = static_cast<AVColorSpace>(cc.matrix);
        if (!cc.hdrContent) {
            // 普通 SDR 图（BT.709/P3），sws 直出即可
            if (!drawToRect(use, srcVisW, srcVisH, rt.base, rt.stride, dx0, dy0, dw, dh,
                            cs, cc.fullRange)) {
                err = "sws_scale 失败";
                break;
            }
        } else {
            tile10.resize(static_cast<size_t>(dw) * dh * 4);
            if (!drawTileToRgb10(use, srcVisW, srcVisH, tile10.data(), dw * 4, dw, dh,
                                 cc.matrix, cc.fullRange)) {
                err = "sws_scale 失败（10bit）";
                break;
            }
            uint8_t *dst = rt.localSdr
                           ? reinterpret_cast<uint8_t *>(rt.linBase)
                             + static_cast<int64_t>(dy0) * rt.linStride
                             + static_cast<int64_t>(dx0) * 8
                           : rt.base + static_cast<int64_t>(dy0) * rt.stride
                             + static_cast<int64_t>(dx0) * bpp;
            // 整图多块时每块各占一个解码线程，转换单线程即可；只有单块（预览/单图块）才按行并行
            if (single) {
                convertTileThreaded(tile10.data(), dw * 4, dw, dh,
                                    dst, rt.localSdr ? rt.linStride : rt.stride,
                                    linLut, srgb, curve, mat, rt.hdrOut, dy0,
                                    rt.fgamutOut, rt.localSdr, ootf);
            } else {
                convertTile(tile10.data(), dw * 4, dw, dh,
                            dst, rt.localSdr ? rt.linStride : rt.stride,
                            linLut, srgb, curve, mat, rt.hdrOut, dy0,
                            rt.fgamutOut, rt.localSdr, ootf);
            }
        }
    }

    av_frame_free(&frame);
    av_frame_free(&cframe);
    if (opened) dec.close();
}

bool decodeImage(HeifFile &hf, const Layout &lay, const ColorCfg &cc, RenderTarget &rt) {
    if (lay.ids.empty()) {
        setError("没有可解码的图块");
        return false;
    }
    Item *first = hf.findItem(lay.ids[0]);
    if (first == nullptr) {
        setError("找不到图块 item");
        return false;
    }
    Prop *hvcc = hf.findProp(*first, FOURCC('h', 'v', 'c', 'C'));
    if (hvcc == nullptr) hvcc = hf.mainHvcC();
    if (hvcc == nullptr) {
        setError("图块没有 hvcC 参数集");
        return false;
    }
    if (rt.hdrOut && !cc.hdrContent) {
        setError("这不是 HDR 内容（transfer 不是 HLG/PQ）");
        return false;
    }

    float linLut[1024];
    if (cc.hdrContent) buildLinearLut(cc.transfer, linLut);
    SrgbLut srgb;
    buildSrgbLut(srgb);

    // 曲线按内容峰值和输出峰值各建一次，后面所有图块共用（只读，线程安全）
    // 锚点：HDR 输出锚 1.0（203nit 白原样给屏幕余量去映射），
    //       SDR 输出锚 kSdrAnchor（0.60），以下逐像素不动，以上滚降。
    ToneCurve curve;
    if (cc.hdrContent) {
        const double srcPeak = cc.transfer == 16 ? kPqPeak : kHlgPeak;
        if (rt.hdrOut) {
            curve.build(srcPeak, rt.peak, 1.0);
        } else {
            curve.build(srcPeak, 1.0, kSdrAnchor);
        }
    }
    // 新版 SDR 底图：HDR 内容 + 8bit SDR 输出先落线性 half 缓冲，解完统一做 Base/Detail。
    rt.localSdr = cc.hdrContent && !rt.hdrOut && !rt.fgamutOut;
    std::vector<uint16_t> linBuf;
    if (rt.localSdr) {
        const size_t n = static_cast<size_t>(rt.width) * static_cast<size_t>(rt.height) * 4;
        if (rt.width <= 0 || rt.height <= 0 || n / 4 != static_cast<size_t>(rt.width) * rt.height) {
            setError("SDR 中间缓冲尺寸无效");
            return false;
        }
        linBuf.resize(n);
        rt.linBase = linBuf.data();
        rt.linStride = rt.width * 8;
    }

    const Matrix3 mat = (rt.fgamutOut || rt.localSdr) ? matrixForFgamut(cc.primaries) : matrixForPrimaries(cc.primaries);

    const size_t total = lay.ids.size();
    // 整图解码时顺手把图块平面写进缓存（key 和局部解码完全一致，见 tileFileName）
    struct stat fst {};
    const bool cacheUsable = rt.cache && (fstat(hf.fd, &fst) == 0) && !cacheDirCopy().empty();
    const std::string cacheDir = cacheUsable ? cacheDirCopy() : std::string();

    int threads = static_cast<int>(std::thread::hardware_concurrency());
    if (threads <= 0) threads = 4;
    threads -= 1;                                 // 留一个核给界面线程
    if (threads < 1) threads = 1;
    if (threads > 6) threads = 6;
    if (static_cast<size_t>(threads) > total) threads = static_cast<int>(total);

    if (threads <= 1) {
        std::string err;
        runTileRange(hf, lay, cc, rt, hvcc, linLut, srgb, curve, mat, 0, total, err,
                     cacheUsable, &fst, cacheDir);
        if (!err.empty()) {
            setErrorStr(err);
            return false;
        }
        if (rt.localSdr) {
            renderLocalSdrAll(rt.linBase, rt.width, rt.height, rt.linStride,
                              rt.base, rt.stride, curve, srgb);
        }
        return true;
    }

    // 按块数切成若干段，每段一个线程
    std::vector<std::thread> pool;
    std::vector<std::string> errs(static_cast<size_t>(threads));
    const size_t per = (total + static_cast<size_t>(threads) - 1) / static_cast<size_t>(threads);
    for (int t = 0; t < threads; t++) {
        const size_t b = static_cast<size_t>(t) * per;
        const size_t e = std::min(total, b + per);
        if (b >= e) break;
        pool.emplace_back([&, b, e, t]() {
            runTileRange(hf, lay, cc, rt, hvcc, linLut, srgb, curve, mat, b, e,
                         errs[static_cast<size_t>(t)], cacheUsable, &fst, cacheDir);
        });
    }
    for (auto &th : pool) th.join();

    for (const auto &e : errs) {
        if (!e.empty()) {
            setErrorStr(e);
            return false;
        }
    }
    if (rt.localSdr) {
        renderLocalSdrAll(rt.linBase, rt.width, rt.height, rt.linStride,
                          rt.base, rt.stride, curve, srgb);
    }
    return true;
}

// 1:1 区域动辄 6MP，逐像素的色彩转换（10bit 矩阵 + 曲线 + sRGB）本身就要几百毫秒。
// 局部解码只有 1~2 块图，并行图块没意义，就按行切band 并行。
void convertTileThreaded(const uint8_t *src, int srcStride, int w, int h,
                         uint8_t *dst, int dstStride, const float *lut, const SrgbLut &srgb,
                         const ToneCurve &curve, const Matrix3 &mat, bool hdrOut, int dstY0,
                         bool fgamutOut, bool linearOut, const HlgOotfLut *ootf) {
    int threads = static_cast<int>(std::thread::hardware_concurrency());
    if (threads <= 0) threads = 4;
    threads -= 1;
    if (threads < 1) threads = 1;
    if (threads > 4) threads = 4;
    if (threads <= 1 || h < 256) {
        convertTile(src, srcStride, w, h, dst, dstStride, lut, srgb, curve, mat, hdrOut, dstY0,
                    fgamutOut, linearOut, ootf);
        return;
    }
    const int band = (h + threads - 1) / threads;
    std::vector<std::thread> pool;
    for (int t = 0; t < threads; t++) {
        const int y0 = t * band;
        const int y1 = std::min(h, y0 + band);
        if (y0 >= y1) break;
        pool.emplace_back([&, y0, y1]() {
            convertTile(src + static_cast<int64_t>(y0) * srcStride, srcStride, w, y1 - y0,
                        dst + static_cast<int64_t>(y0) * dstStride, dstStride,
                        lut, srgb, curve, mat, hdrOut, dstY0 + y0, fgamutOut, linearOut, ootf);
        });
    }
    for (auto &th : pool) th.join();
}

// ---------------------------------------------------------------- 局部解码（1:1 看细节）
//
// 整图缩到屏幕长边之后，"放大到 1:1"其实是在放大一张已经被缩过 2.8 倍的图 ——
// 61MP 的细节一点不剩。真正的 1:1 只能去原始像素里取：
// 图块彼此独立（每块都是 IDR），所以按可见矩形挑出相交的那 1~2 块单独解，
// 每块只解一次、按偏移裁切、直接 1:1 写进目标矩形。
bool decodeRegion(HeifFile &hf, const Layout &lay, const ColorCfg &cc, RenderTarget &rt,
                  int sx, int sy, int sw, int sh,
                  JNIEnv *env = nullptr, jobject cb = nullptr, jmethodID cbMid = nullptr,
                  JavaVM *vm = nullptr, int tileWorkers = 1) {
    if (lay.ids.empty()) {
        setError("没有可解码的图块");
        return false;
    }
    if (sw <= 0 || sh <= 0 || rt.width <= 0 || rt.height <= 0) {
        setError("局部解码参数无效");
        return false;
    }
    if (sx < 0 || sy < 0 || sx >= lay.width || sy >= lay.height) {
        setError("局部解码超出画面");
        return false;
    }
    sw = std::min(sw, lay.width - sx);
    sh = std::min(sh, lay.height - sy);

    Item *first = hf.findItem(lay.ids[0]);
    if (first == nullptr) {
        setError("找不到图块 item");
        return false;
    }
    Prop *hvcc = hf.findProp(*first, FOURCC('h', 'v', 'c', 'C'));
    if (hvcc == nullptr) hvcc = hf.mainHvcC();
    if (hvcc == nullptr) {
        setError("图块没有 hvcC 参数集");
        return false;
    }
    if (rt.hdrOut && !cc.hdrContent) {
        setError("这不是 HDR 内容（transfer 不是 HLG/PQ）");
        return false;
    }

    float linLut[1024];
    if (cc.hdrContent) buildLinearLut(cc.transfer, linLut);
    const HlgOotfLut *ootf = (cc.hdrContent && cc.transfer == 18) ? &hlgOotf() : nullptr;
    SrgbLut srgb;
    buildSrgbLut(srgb);

    // 曲线和整图那条完全一致：整图 <-> 局部之间切换时亮度不能跳
    ToneCurve curve;
    if (cc.hdrContent) {
        const double srcPeak = cc.transfer == 16 ? kPqPeak : kHlgPeak;
        if (rt.hdrOut) {
            curve.build(srcPeak, rt.peak, 1.0);
        } else {
            curve.build(srcPeak, 1.0, kSdrAnchor);
        }
    }
    // 先判定 SDR 局部补丁模式，再选输入矩阵：BT.2446-A 需要 BT.2020 线性输入。
    // 顺序反了会让补丁先转成 709 再被当成 2020 喂进 BT.2446，放大补丁整块泛红。
    rt.localSdr = cc.hdrContent && !rt.hdrOut && !rt.fgamutOut;
    const Matrix3 mat = (rt.fgamutOut || rt.localSdr) ? matrixForFgamut(cc.primaries) : matrixForPrimaries(cc.primaries);

    // 先落线性 half，等这块补丁解完再渲染。
    std::vector<uint16_t> linBuf;
    if (rt.localSdr) {
        const size_t n = static_cast<size_t>(rt.width) * static_cast<size_t>(rt.height) * 4;
        linBuf.resize(n);
        rt.linBase = linBuf.data();
        rt.linStride = rt.width * 8;
    }

    const double kx = static_cast<double>(rt.width) / sw;
    const double ky = static_cast<double>(rt.height) / sh;
    const int bpp = rt.hdrOut ? 8 : 4;
    const AVColorSpace cs = static_cast<AVColorSpace>(cc.matrix);
    const int dimW = rt.width;
    const int dimH = rt.height;

    // 分阶段计时：熵解码 vs 色彩转换，决定优化该往哪走
    const auto clockNow = [] { return std::chrono::steady_clock::now(); };
    const auto msSince = [](const std::chrono::steady_clock::time_point &a) {
        return static_cast<int64_t>(std::chrono::duration_cast<std::chrono::microseconds>(
                std::chrono::steady_clock::now() - a).count() / 1000);
    };
    struct stat fst {};
    const bool cacheUsable = (fstat(hf.fd, &fst) == 0);
    const std::string cacheDir = cacheDirCopy();

    const auto tRegion0 = clockNow();

    // 从视口中心往外解：第一块出来就该是用户正盯着的地方（左上角先出等于没出）
    std::vector<size_t> order;
    order.reserve(lay.ids.size());
    const double cenX = sx + sw * 0.5;
    const double cenY = sy + sh * 0.5;
    for (size_t i = 0; i < lay.ids.size(); i++) {
        const int col = static_cast<int>(i) % lay.cols;
        const int row = static_cast<int>(i) / lay.cols;
        const int tx = col * lay.tileW;
        const int ty = row * lay.tileH;
        if (ty >= sy + sh || ty + lay.tileH <= sy) continue;
        if (tx >= sx + sw || tx + lay.tileW <= sx) continue;
        order.push_back(i);
    }
    auto dist = [&](size_t i) {
        const double cx = static_cast<double>(i % lay.cols) * lay.tileW + lay.tileW * 0.5;
        const double cy = static_cast<double>(i / lay.cols) * lay.tileH + lay.tileH * 0.5;
        return (cx - cenX) * (cx - cenX) + (cy - cenY) * (cy - cenY);
    };
    std::sort(order.begin(), order.end(),
              [&](size_t a, size_t b) { return dist(a) < dist(b); });

    // 单块任务：一块解完就写进目标矩形。
    // 每块都是独立 IDR，所以不同 worker 用各自的解码器；写入区域互不相交，不需要锁。
    struct TileCtx {
        Decoder dec;
        AVFrame *frame = nullptr;
        AVFrame *cframe = nullptr;      // 缓存命中时用的"从磁盘读出来的帧"
        std::vector<uint8_t> store;     // cframe 的平面数据就放在这
        std::vector<uint8_t> data;
        std::vector<uint8_t> tile10;
        JNIEnv *env = nullptr;
        bool attached = false;
        int64_t tRead = 0, tDec = 0, tConv = 0, tCache = 0;
        int nTiles = 0;
        int nHit = 0;
    };

    const bool wantCb = (cb != nullptr && cbMid != nullptr) && !rt.localSdr;
    const int want = static_cast<int>(order.size());
    const int workers = tileWorkers > 0 ? std::min(tileWorkers, want) : 1;

    auto oneTile = [&](size_t i, TileCtx &tc) -> bool {
        const int col = static_cast<int>(i) % lay.cols;
        const int row = static_cast<int>(i) / lay.cols;
        const int tx = col * lay.tileW;
        const int ty = row * lay.tileH;
        if (ty >= sy + sh) return true;
        if (tx >= sx + sw || tx + lay.tileW <= sx) return true;

        Item *tile = hf.findItem(lay.ids[i]);
        if (tile == nullptr) return true;
        auto t0 = clockNow();
        // 先问缓存：命中就跳过"读码流 + 熵解码"这一整段（195~337ms/块），只做色彩转换
        AVFrame *use = nullptr;
        const bool canCache = cacheUsable && !cacheDir.empty() && tc.cframe != nullptr;
        const std::string cname = canCache ? tileFileName(fst, static_cast<int>(i)) : std::string();
        bool hit = false;
        if (canCache && cacheLoad(cacheDir, cname, tc.cframe, tc.store)) {
            // 这一帧必须就是"这一块"。旧缓存里可能留着内嵌预览/整图缩略帧，
            // 尺寸对不上就当没命中：删掉后走正常解码并覆盖写回，不能直接跳过这块。
            hit = true;
            if (lay.tileW > 0 && lay.tileH > 0) {
                const double rw = static_cast<double>(tc.cframe->width) / static_cast<double>(lay.tileW);
                const double rh = static_cast<double>(tc.cframe->height) / static_cast<double>(lay.tileH);
                if (rw < 0.90 || rw > 1.10 || rh < 0.90 || rh > 1.10) {
                    ::remove((cacheDir + "/" + cname).c_str());
                    hit = false;
                }
            }
            if (hit) {
                use = tc.cframe;
                tc.nHit++;
            }
        }
        tc.tCache += msSince(t0);
        if (!hit) {
            // 解码器按需打开：整块都命中缓存时连 avcodec_open2 都不用做
            if (tc.dec.ctx == nullptr && !tc.dec.open(hvcc->data)) return false;
            if (!hf.readItem(*tile, tc.data)) {
                setError("读取图块数据失败");
                return false;
            }
            auto tr = clockNow();
            tc.tRead += msSince(tr);
            tc.dec.flush();
            if (!tc.dec.decode(tc.data, tc.frame)) {
                setError("图块解码失败");
                return false;
            }
            tc.tDec += msSince(tr);
            use = tc.frame;
            // 解完立刻落盘：这样用户下次平移回来就不用再解（写盘 22.5MB 约 20ms，值）
            if (canCache) {
                const auto tw = clockNow();
                cacheSave(cacheDir, cname, use);
                tc.tCache += msSince(tw);
            }
        }
        t0 = clockNow();
        if (use->width <= 0 || use->height <= 0) {
            setError("图块尺寸无效");
            return false;
        }
        const int visW = std::min(use->width, lay.width - tx);
        const int visH = std::min(use->height, lay.height - ty);
        const int ix0 = std::max(sx, tx);
        const int iy0 = std::max(sy, ty);
        const int ix1 = std::min(sx + sw, tx + visW);
        const int iy1 = std::min(sy + sh, ty + visH);
        if (ix1 <= ix0 || iy1 <= iy0) return true;

        // 图块内偏移（色度半分辨率由 planePtrs 处理）
        const int cx = ix0 - tx;
        const int cy = iy0 - ty;
        const int cw = ix1 - ix0;
        const int ch = iy1 - iy0;

        const int dx0 = static_cast<int>(std::lround((ix0 - sx) * kx));
        const int dy0 = static_cast<int>(std::lround((iy0 - sy) * ky));
        const int dx1 = static_cast<int>(std::lround((ix1 - sx) * kx));
        const int dy1 = static_cast<int>(std::lround((iy1 - sy) * ky));
        const int dw = dx1 - dx0;
        const int dh = dy1 - dy0;
        if (dw <= 0 || dh <= 0) return true;

        bool good;
        if (!cc.hdrContent) {
            good = drawToRectAt(use, cx, cy, cw, ch, rt.base, rt.stride,
                                dx0, dy0, dw, dh, cs, cc.fullRange);
        } else {
            tc.tile10.resize(static_cast<size_t>(dw) * dh * 4);
            good = drawTileToRgb10At(use, cx, cy, cw, ch, tc.tile10.data(), dw * 4,
                                     dw, dh, cc.matrix, cc.fullRange);
            if (good) {
                // 多块并行时每块已经各占一个 worker，转换单线程即可；单块补丁才按行并行
                uint8_t *dst = rt.localSdr
                                   ? reinterpret_cast<uint8_t *>(rt.linBase)
                                     + static_cast<int64_t>(dy0) * rt.linStride
                                     + static_cast<int64_t>(dx0) * 8
                                   : rt.base + static_cast<int64_t>(dy0) * rt.stride
                                     + static_cast<int64_t>(dx0) * bpp;
                if (workers <= 1) {
                    convertTileThreaded(tc.tile10.data(), dw * 4, dw, dh, dst,
                                        rt.localSdr ? rt.linStride : rt.stride,
                                        linLut, srgb, curve, mat, rt.hdrOut, dy0,
                                        rt.fgamutOut, rt.localSdr, ootf);
                } else {
                    convertTile(tc.tile10.data(), dw * 4, dw, dh, dst,
                                rt.localSdr ? rt.linStride : rt.stride,
                                linLut, srgb, curve, mat, rt.hdrOut, dy0,
                                rt.fgamutOut, rt.localSdr, ootf);
                }
            }
        }
        // 每解完一块就通知 Kotlin 刷一帧：用户先看到中间那块，不用等整片解完
        if (good && wantCb && tc.env != nullptr) {
            tc.env->CallVoidMethod(cb, cbMid);
        }
        tc.tConv += msSince(t0);
        tc.nTiles++;
        return good;
    };

    bool ok = true;
    int64_t sumRead = 0, sumDec = 0, sumConv = 0, sumCache = 0;
    int totalTiles = 0;
    int totalHits = 0;

    if (workers <= 1) {
        TileCtx tc;
        tc.frame = av_frame_alloc();
        tc.cframe = av_frame_alloc();
        if (tc.frame == nullptr || tc.cframe == nullptr) {
            setError("内存不足");
            if (tc.frame != nullptr) av_frame_free(&tc.frame);
            if (tc.cframe != nullptr) av_frame_free(&tc.cframe);
            return false;
        }
        tc.env = env;
        for (size_t k = 0; k < order.size() && ok; k++) ok = oneTile(order[k], tc);
        sumRead = tc.tRead;
        sumDec = tc.tDec;
        sumConv = tc.tConv;
        sumCache = tc.tCache;
        totalTiles = tc.nTiles;
        totalHits = tc.nHit;
        av_frame_free(&tc.frame);
        av_frame_free(&tc.cframe);
        tc.dec.close();
    } else {
        std::atomic<size_t> next{0};
        std::atomic<bool> failed{false};
        std::mutex statsMu;
        std::vector<std::thread> pool;
        pool.reserve(static_cast<size_t>(workers));
        for (int w = 0; w < workers; w++) {
            pool.emplace_back([&] {
                TileCtx tc;
                tc.frame = av_frame_alloc();
                tc.cframe = av_frame_alloc();
                const bool opened = tc.frame != nullptr && tc.cframe != nullptr;
                if (opened && wantCb && vm != nullptr) {
                    JNIEnv *e = nullptr;
                    if (vm->AttachCurrentThread(&e, nullptr) == JNI_OK) {
                        tc.env = e;
                        tc.attached = true;
                    }
                }
                if (opened) {
                    while (!failed.load(std::memory_order_relaxed)) {
                        const size_t k = next.fetch_add(1);
                        if (k >= order.size()) break;
                        if (!oneTile(order[k], tc)) {
                            failed.store(true);
                            break;
                        }
                    }
                } else {
                    failed.store(true);
                }
                {
                    std::lock_guard<std::mutex> lk(statsMu);
                    sumRead += tc.tRead;
                    sumDec += tc.tDec;
                    sumConv += tc.tConv;
                    sumCache += tc.tCache;
                    totalTiles += tc.nTiles;
                    totalHits += tc.nHit;
                }
                if (tc.attached && vm != nullptr) vm->DetachCurrentThread();
                if (tc.frame != nullptr) av_frame_free(&tc.frame);
                if (tc.cframe != nullptr) av_frame_free(&tc.cframe);
                tc.dec.close();
            });
        }
        for (auto &t : pool) t.join();
        ok = !failed.load();
    }

    if (ok && rt.localSdr) {
        renderLocalSdrAll(rt.linBase, rt.width, rt.height, rt.linStride,
                          rt.base, rt.stride, curve, srgb);
        if (cb != nullptr && cbMid != nullptr && env != nullptr) {
            env->CallVoidMethod(cb, cbMid);
        }
    }

    __android_log_print(ANDROID_LOG_INFO, "HeifDec",
                        "region %dx%d@(%d,%d) 块=%d/命中%d 线程=%d 读=%lldms 解码=%lldms 转换=%lldms 缓存=%lldms 总计=%lldms",
                        sw, sh, sx, sy, totalTiles, totalHits, workers,
                        static_cast<long long>(sumRead), static_cast<long long>(sumDec),
                        static_cast<long long>(sumConv), static_cast<long long>(sumCache),
                        static_cast<long long>(msSince(tRegion0)));
    // 超限就把最旧的图块扔了（没超时这里只花一把锁的时间）
    if (!cacheDir.empty()) cacheTrim(cacheDir);
    (void) dimW;
    (void) dimH;
    return ok;
}

// 从容器里取色彩参数：主图没有 colr 就退到图块
ColorCfg colorOf(HeifFile &hf) {
    ColorCfg cc;
    Prop *colr = hf.primaryColr();
    if (colr == nullptr && !hf.tiles.empty()) {
        if (Item *t = hf.findItem(hf.tiles[0])) {
            colr = hf.findProp(*t, FOURCC('c', 'o', 'l', 'r'));
        }
    }
    if (colr != nullptr && colr->matrix != 0 && colr->transfer != 0) {
        cc.matrix = colr->matrix;
        cc.transfer = colr->transfer;
        cc.primaries = colr->primaries > 0 ? colr->primaries : 1;
        cc.fullRange = colr->fullRange == 1 ? 1 : 0;
    }
    cc.hdrContent = (cc.transfer == 18 || cc.transfer == 16);
    return cc;
}
// ---------------------------------------------------------------- 元数据
//
// HEIF 把 EXIF 放在独立的 'Exif' item 里：前 4 字节是到 TIFF 头的偏移，
// 之后可能还有一个 "Exif\0\0"，再往下才是标准的 TIFF（IFD0 / ExifIFD / GPS）。
// 这里自己解，不引 ExifInterface —— 省一个依赖，也能把 Sony 的字段按专业口径格式化。

struct MetaLine {
    char kind = 'K';     // 'S' = 分组标题，'K' = 键值
    std::string a;
    std::string b;
};

void metaSection(std::vector<MetaLine> &out, const char *title) {
    MetaLine l;
    l.kind = 'S';
    l.a = title;
    out.push_back(l);
}

void metaKv(std::vector<MetaLine> &out, const std::string &k, const std::string &v) {
    if (v.empty()) return;
    MetaLine l;
    l.kind = 'K';
    l.a = k;
    l.b = v;
    out.push_back(l);
}

std::string fmtStr(const char *f, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, f);
    vsnprintf(buf, sizeof(buf), f, ap);
    va_end(ap);
    return std::string(buf);
}

int tiffTypeSize(uint16_t t) {
    switch (t) {
        case 1: case 2: case 6: case 7: return 1;
        case 3: case 8: return 2;
        case 4: case 9: case 11: case 13: return 4;
        case 5: case 10: case 12: return 8;
        default: return 0;
    }
}

struct Tiff {
    const uint8_t *d = nullptr;
    size_t n = 0;
    bool le = true;

    bool has(size_t o, size_t k) const { return d != nullptr && o <= n && k <= n - o; }

    uint16_t u16(size_t o) const {
        if (!has(o, 2)) return 0;
        return le ? static_cast<uint16_t>(d[o] | (d[o + 1] << 8))
                  : static_cast<uint16_t>((d[o] << 8) | d[o + 1]);
    }
    uint32_t u32(size_t o) const {
        if (!has(o, 4)) return 0;
        if (le) {
            return static_cast<uint32_t>(d[o]) | (static_cast<uint32_t>(d[o + 1]) << 8) |
                   (static_cast<uint32_t>(d[o + 2]) << 16) | (static_cast<uint32_t>(d[o + 3]) << 24);
        }
        return (static_cast<uint32_t>(d[o]) << 24) | (static_cast<uint32_t>(d[o + 1]) << 16) |
               (static_cast<uint32_t>(d[o + 2]) << 8) | static_cast<uint32_t>(d[o + 3]);
    }
};

struct ExifEntry {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    size_t off = 0;      // 实际数据在 TIFF 里的偏移
};

bool readIfd(const Tiff &t, size_t ifdOff, std::vector<ExifEntry> &out, size_t &next) {
    next = 0;
    if (!t.has(ifdOff, 2)) return false;
    const uint16_t cnt = t.u16(ifdOff);
    if (cnt == 0 || cnt > 512) return false;
    size_t p = ifdOff + 2;
    for (uint16_t i = 0; i < cnt; i++) {
        if (!t.has(p, 12)) return false;
        ExifEntry e;
        e.tag = t.u16(p);
        e.type = t.u16(p + 2);
        e.count = t.u32(p + 4);
        const int sz = tiffTypeSize(e.type);
        const size_t bytes = sz > 0 ? static_cast<size_t>(sz) * e.count : 0;
        e.off = (bytes <= 4) ? (p + 8) : static_cast<size_t>(t.u32(p + 8));
        if (bytes > 4 && !t.has(e.off, bytes)) {
            p += 12;
            continue;
        }
        out.push_back(e);
        p += 12;
    }
    if (t.has(p, 4)) next = t.u32(p);
    return true;
}

const ExifEntry *findEntry(const std::vector<ExifEntry> &v, uint16_t tag) {
    for (const auto &e : v) if (e.tag == tag) return &e;
    return nullptr;
}

std::string entryAscii(const Tiff &t, const ExifEntry *e) {
    if (e == nullptr) return std::string();
    std::string s;
    const size_t n = e->type == 2 ? e->count : 0;
    for (size_t i = 0; i < n; i++) {
        const size_t p = e->off + i;
        if (!t.has(p, 1)) break;
        if (t.d[p] == 0) break;
        s.push_back(static_cast<char>(t.d[p]));
    }
    while (!s.empty() && (s.back() == ' ' || s.back() == '\n' || s.back() == '\r')) s.pop_back();
    return s;
}

double entryNum(const Tiff &t, const ExifEntry *e, size_t idx = 0) {
    if (e == nullptr) return 0.0;
    const int sz = tiffTypeSize(e->type);
    if (sz == 0) return 0.0;
    const size_t p = e->off + idx * static_cast<size_t>(sz);
    switch (e->type) {
        case 1: return t.has(p, 1) ? t.d[p] : 0.0;
        case 3: return t.u16(p);
        case 4: return t.u32(p);
        case 6: return t.has(p, 1) ? static_cast<int8_t>(t.d[p]) : 0.0;
        case 8: return static_cast<int16_t>(t.u16(p));
        case 9: return static_cast<int32_t>(t.u32(p));
        case 5: {
            const double a = t.u32(p);
            const double b = t.u32(p + 4);
            return b != 0.0 ? a / b : 0.0;
        }
        case 10: {
            const double a = static_cast<int32_t>(t.u32(p));
            const double b = static_cast<int32_t>(t.u32(p + 4));
            return b != 0.0 ? a / b : 0.0;
        }
        default: return 0.0;
    }
}

const char *meteringName(int v) {
    switch (v) {
        case 1: return "平均测光";
        case 2: return "中央重点平均";
        case 3: return "点测光";
        case 4: return "多区分割";
        case 5: return "评价测光（矩阵）";
        case 6: return "局部测光";
        default: return "";
    }
}

const char *programName(int v) {
    switch (v) {
        case 1: return "手动 M";
        case 2: return "程序自动 P";
        case 3: return "光圈优先 A";
        case 4: return "快门优先 S";
        case 5: return "创意程序（景深优先）";
        case 6: return "运动程序";
        case 7: return "人像模式";
        case 8: return "风景模式";
        default: return "";
    }
}

const char *lightName(int v) {
    switch (v) {
        case 1: return "日光";
        case 2: return "荧光灯";
        case 3: return "白炽灯/钨丝";
        case 4: return "闪光灯";
        case 9: return "晴天";
        case 10: return "阴天";
        case 11: return "阴影";
        default: return "";
    }
}

struct ExifData {
    bool ok = false;
    Tiff tiff;
    std::vector<ExifEntry> ifd0, exif, gps;
};

bool parseExifBlob(const std::vector<uint8_t> &raw, ExifData &out) {
    if (raw.size() < 12) return false;

    // 找 TIFF 头：正常是 "II*\0" 或 "MM\0*"。HEIF 里 Exif item 前面可能有
    // 4 字节偏移 + "Exif\0\0"，不同厂商写法不一，直接在前 64 字节里扫魔数最稳。
    size_t base = SIZE_MAX;
    const size_t scanEnd = std::min<size_t>(64, raw.size() > 8 ? raw.size() - 8 : 0);
    for (size_t i = 0; i < scanEnd; i++) {
        if (raw[i] == 0x49 && raw[i + 1] == 0x49 && raw[i + 2] == 0x2A && raw[i + 3] == 0x00) {
            base = i;
            break;
        }
        if (raw[i] == 0x4D && raw[i + 1] == 0x4D && raw[i + 2] == 0x00 && raw[i + 3] == 0x2A) {
            base = i;
            break;
        }
    }
    if (base == SIZE_MAX || base + 8 > raw.size()) {
        LOGI("EXIF: 找不到 TIFF 头（item %zu 字节，头 8 字节 %02x %02x %02x %02x %02x %02x %02x %02x）",
             raw.size(), raw[0], raw[1], raw[2], raw[3], raw[4], raw[5], raw[6], raw[7]);
        return false;
    }

    Tiff &t = out.tiff;
    t.d = raw.data() + base;
    t.n = raw.size() - base;
    if (t.d[0] == 'I' && t.d[1] == 'I') t.le = true;
    else if (t.d[0] == 'M' && t.d[1] == 'M') t.le = false;
    else return false;
    if (t.u16(2) != 42) return false;

    size_t next = 0;
    if (!readIfd(t, t.u32(4), out.ifd0, next)) return false;

    if (const ExifEntry *e = findEntry(out.ifd0, 0x8769)) {
        size_t dummy = 0;
        readIfd(t, static_cast<size_t>(entryNum(t, e)), out.exif, dummy);
    }
    if (const ExifEntry *e = findEntry(out.ifd0, 0x8825)) {
        size_t dummy = 0;
        readIfd(t, static_cast<size_t>(entryNum(t, e)), out.gps, dummy);
    }
    out.ok = true;
    return true;
}

// GPS 度分秒 -> 十进制度
double gpsDegrees(const Tiff &t, const ExifEntry *e) {
    if (e == nullptr || e->count < 3) return 0.0;
    const double d = entryNum(t, e, 0);
    const double m = entryNum(t, e, 1);
    const double s = entryNum(t, e, 2);
    return d + m / 60.0 + s / 3600.0;
}

void appendCameraSection(std::vector<MetaLine> &out, const ExifData &ex, int irot) {
    if (!ex.ok) return;
    const Tiff &t = ex.tiff;

    metaSection(out, "拍摄参数");

    const std::string make = entryAscii(t, findEntry(ex.ifd0, 0x010F));
    const std::string model = entryAscii(t, findEntry(ex.ifd0, 0x0110));
    if (!make.empty() || !model.empty()) {
        metaKv(out, "相机", make.empty() ? model : (model.rfind(make, 0) == 0 ? model : make + " " + model));
    }

    const std::string lensMake = entryAscii(t, findEntry(ex.exif, 0xA433));
    const std::string lensModel = entryAscii(t, findEntry(ex.exif, 0xA434));
    if (!lensModel.empty()) {
        metaKv(out, "镜头", lensMake.empty() ? lensModel : lensMake + " " + lensModel);
    }

    const std::string dt = entryAscii(t, findEntry(ex.exif, 0x9003));
    if (!dt.empty()) {
        // EXIF 存的是 "2026:12:03 16:13:48"，日期段要换成短横线才像人写的
        std::string d = dt.size() >= 19 ? dt.substr(0, 10) + " " + dt.substr(11) : dt;
        if (d.size() >= 10 && d[4] == ':' && d[7] == ':') {
            d[4] = '-';
            d[7] = '-';
        }
        metaKv(out, "拍摄时间", d);
    }

    if (const ExifEntry *e = findEntry(ex.exif, 0x829A)) {
        const double v = entryNum(t, e);
        if (v > 0) {
            metaKv(out, "快门", v >= 1.0 ? fmtStr("%.1f s", v)
                                          : fmtStr("1/%d s", static_cast<int>(std::lround(1.0 / v))));
        }
    }
    if (const ExifEntry *e = findEntry(ex.exif, 0x829D)) {
        const double v = entryNum(t, e);
        if (v > 0) metaKv(out, "光圈", fmtStr("f/%.1f", v));
    }
    if (const ExifEntry *e = findEntry(ex.exif, 0x8827)) {
        const double v = entryNum(t, e);
        if (v > 0) metaKv(out, "ISO", fmtStr("%.0f", v));
    }
    if (const ExifEntry *e = findEntry(ex.exif, 0x920A)) {
        const double v = entryNum(t, e);
        if (v > 0) metaKv(out, "焦距", fmtStr("%.0f mm", v));
    }
    if (const ExifEntry *e = findEntry(ex.exif, 0xA405)) {
        const double v = entryNum(t, e);
        if (v > 0) metaKv(out, "等效焦距", fmtStr("%.0f mm", v));
    }
    if (const ExifEntry *e = findEntry(ex.exif, 0x9204)) {
        const double v = entryNum(t, e);
        metaKv(out, "曝光补偿", fmtStr("%+.1f EV", v));
    }
    {
        const ExifEntry *e = findEntry(ex.exif, 0x8822);
        if (e != nullptr) metaKv(out, "曝光模式", programName(static_cast<int>(entryNum(t, e))));
    }
    {
        const ExifEntry *e = findEntry(ex.exif, 0xA402);
        if (e != nullptr) {
            const int v = static_cast<int>(entryNum(t, e));
            metaKv(out, "测光/自动", v == 1 ? "手动曝光" : (v == 2 ? "自动包围" : "自动曝光"));
        }
    }
    {
        const ExifEntry *e = findEntry(ex.exif, 0x9207);
        if (e != nullptr) metaKv(out, "测光模式", meteringName(static_cast<int>(entryNum(t, e))));
    }
    {
        const ExifEntry *e = findEntry(ex.exif, 0xA403);
        if (e != nullptr) {
            const int v = static_cast<int>(entryNum(t, e));
            metaKv(out, "白平衡", v == 1 ? "手动" : "自动");
        }
    }
    {
        const ExifEntry *e = findEntry(ex.exif, 0x9208);
        if (e != nullptr) metaKv(out, "光源", lightName(static_cast<int>(entryNum(t, e))));
    }
    {
        const ExifEntry *e = findEntry(ex.exif, 0x9209);
        if (e != nullptr) {
            const int v = static_cast<int>(entryNum(t, e));
            std::string s = (v & 1) ? "已闪光" : "未闪光";
            switch ((v >> 3) & 0x03) {
                case 1: s += "（强制）"; break;
                case 2: s += "（关闭）"; break;
                case 3: s += "（自动）"; break;
                default: break;
            }
            metaKv(out, "闪光灯", s);
        }
    }
    {
        const ExifEntry *e = findEntry(ex.exif, 0xA406);
        if (e != nullptr) {
            const int v = static_cast<int>(entryNum(t, e));
            const char *n = v == 1 ? "风景" : (v == 2 ? "人像" : (v == 3 ? "夜景" : "标准"));
            metaKv(out, "场景类型", n);
        }
    }
    if (const ExifEntry *e = findEntry(ex.exif, 0xA431)) {
        const std::string v = entryAscii(t, e);
        if (!v.empty()) metaKv(out, "机身序列号", v);
    }
    if (const ExifEntry *e = findEntry(ex.exif, 0xA435)) {
        const std::string v = entryAscii(t, e);
        if (!v.empty()) metaKv(out, "镜头序列号", v);
    }

    // GPS
    if (!ex.gps.empty()) {
        const ExifEntry *lat = findEntry(ex.gps, 0x0002);
        const ExifEntry *lon = findEntry(ex.gps, 0x0004);
        if (lat != nullptr && lon != nullptr) {
            double la = gpsDegrees(t, lat);
            double lo = gpsDegrees(t, lon);
            const std::string latRef = entryAscii(t, findEntry(ex.gps, 0x0001));
            const std::string lonRef = entryAscii(t, findEntry(ex.gps, 0x0003));
            if (latRef == "S") la = -la;
            if (lonRef == "W") lo = -lo;
            metaKv(out, "GPS", fmtStr("%.6f, %.6f", la, lo));
        }
        if (const ExifEntry *e = findEntry(ex.gps, 0x0006)) {
            const double v = entryNum(t, e);
            if (v > 0) metaKv(out, "海拔", fmtStr("%.0f m", v));
        }
    }

    if (irot != 0) metaKv(out, "方向", fmtStr("irot %d°", irot * 90));
}

void appendFormatSection(std::vector<MetaLine> &out, HeifFile &hf, int64_t fileSize) {
    Prop *hvcc = hf.mainHvcC();
    Prop *colr = hf.primaryColr();

    metaSection(out, "文件与编码");

    metaKv(out, "分辨率", fmtStr("%d × %d（%.1f MP）", hf.width, hf.height,
                                static_cast<double>(hf.width) * hf.height / 1e6));
    if (fileSize > 0) {
        metaKv(out, "文件大小", fileSize > (1 << 20)
                                ? fmtStr("%.1f MB", fileSize / 1048576.0)
                                : fmtStr("%.0f KB", fileSize / 1024.0));
    }
    if (hf.grid) {
        int tw = 0, th = 0;
        if (!hf.tiles.empty()) {
            if (Item *t0 = hf.findItem(hf.tiles[0])) {
                if (Prop *is = hf.findProp(*t0, FOURCC('i', 's', 'p', 'e'))) {
                    tw = is->w;
                    th = is->h;
                }
            }
        }
        metaKv(out, "拼接结构", fmtStr("grid %d 列 × %d 行，图块 %d×%d 共 %zu 块",
                                      hf.cols, hf.rows, tw, th, hf.tiles.size()));
    }

    if (hvcc != nullptr) {
        const char *profileName = "HEVC";
        switch (hvcc->profile) {
            case 1: profileName = "HEVC Main"; break;
            case 2: profileName = "HEVC Main 10"; break;
            case 3: profileName = "HEVC Main Still Picture"; break;
            case 4: profileName = "HEVC Main 4:2:2 10"; break;
            default: break;
        }
        std::string codec = profileName;
        if (hvcc->level > 0) {
            codec += fmtStr(" · Level %.1f", hvcc->level / 30.0);
        }
        codec += hvcc->tier == 1 ? " · High Tier" : " · Main Tier";
        metaKv(out, "视频编码", codec);

        const char *chroma = hvcc->chroma == 1 ? "4:2:0" : (hvcc->chroma == 2 ? "4:2:2"
                                                             : (hvcc->chroma == 3 ? "4:4:4" : "未知"));
        metaKv(out, "色度抽样", chroma);
        metaKv(out, "位深", fmtStr("%d bit（亮度 %d / 色度 %d）", hvcc->bitLuma,
                                  hvcc->bitLuma, hvcc->bitChroma));
    }

    if (colr != nullptr) {
        const char *prim = colr->primaries == 9 ? "BT.2020" : (colr->primaries == 1 ? "BT.709" : "其他");
        const char *trc = colr->transfer == 18 ? "HLG（ARIB STD-B67）"
                          : (colr->transfer == 16 ? "PQ（SMPTE ST 2084）"
                          : (colr->transfer == 1 ? "BT.709" : "sRGB"));
        const char *mat = colr->matrix == 9 ? "BT.2020 非恒定亮度"
                          : (colr->matrix == 1 ? "BT.709" : "其他");
        metaKv(out, "色彩原色", prim);
        metaKv(out, "传递函数", trc);
        metaKv(out, "矩阵系数", mat);
        metaKv(out, "量化范围", colr->fullRange == 1 ? "全范围（0-1023）" : "有限范围（64-940）");
        if (colr->transfer == 18) metaKv(out, "参考峰值", "1000 nit（HLG 标称）");
        if (colr->transfer == 16) metaKv(out, "参考峰值", "10000 nit（PQ 标称）");
    }

    metaKv(out, "容器", fmtStr("ISO-BMFF / HEIF，%zu 个 item", hf.items.size()));
    if (hf.previewW > 0) {
        metaKv(out, "内嵌预览", fmtStr("%d × %d", hf.previewW, hf.previewH));
    }
}

} // namespace

// ---------------------------------------------------------------------- JNI

extern "C" {

// 调试用：强制指定软解线程数（0 = 自动按核数）
JNIEXPORT void JNICALL
Java_com_heifviewer_HeifNative_setDecodeThreads(JNIEnv *, jclass, jint n) {
    g_decThreads = n > 0 ? n : 0;
}


// 硬件解码探针用：把 hvcC 的原始字节交出去（MediaCodec 的 csd-0 就吃这个）
JNIEXPORT jbyteArray JNICALL
Java_com_heifviewer_HeifNative_hvccBytes(JNIEnv *env, jclass, jint fd) {    g_error.clear();
    HeifFile hf;
    if (!hf.load(fd)) return nullptr;
    Prop *h = hf.mainHvcC();
    if (h == nullptr || h->data.empty()) {
        setError("没有 hvcC");
        return nullptr;
    }
    jbyteArray out = env->NewByteArray(static_cast<jsize>(h->data.size()));
    if (out != nullptr) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(h->data.size()),
                                reinterpret_cast<const jbyte *>(h->data.data()));
    }
    return out;
}

// 硬件解码探针用：返回 [宽度, 高度, 列数, 行数, 图块宽, 图块高, 图块数]
JNIEXPORT jintArray JNICALL
Java_com_heifviewer_HeifNative_gridInfo(JNIEnv *env, jclass, jint fd) {
    g_error.clear();
    HeifFile hf;
    if (!hf.load(fd)) return nullptr;
    Layout lay = layoutOf(hf);
    jint v[7];
    v[0] = lay.width;
    v[1] = lay.height;
    v[2] = lay.cols;
    v[3] = static_cast<jint>(lay.ids.empty() ? 0 : (lay.ids.size() + lay.cols - 1) / lay.cols);
    v[4] = lay.tileW;
    v[5] = lay.tileH;
    v[6] = static_cast<jint>(lay.ids.size());
    jintArray out = env->NewIntArray(7);
    if (out != nullptr) env->SetIntArrayRegion(out, 0, 7, v);
    return out;
}

// 硬件解码探针用：第 idx 块图块的原始 HEVC 码流
JNIEXPORT jbyteArray JNICALL
Java_com_heifviewer_HeifNative_tileBytes(JNIEnv *env, jclass, jint fd, jint idx) {
    g_error.clear();
    HeifFile hf;
    if (!hf.load(fd)) return nullptr;
    if (hf.tiles.empty()) {
        setError("没有图块");
        return nullptr;
    }
    if (idx < 0 || static_cast<size_t>(idx) >= hf.tiles.size()) {
        setError("图块序号越界");
        return nullptr;
    }
    Item *it = hf.findItem(hf.tiles[static_cast<size_t>(idx)]);
    if (it == nullptr) {
        setError("找不到图块");
        return nullptr;
    }
    std::vector<uint8_t> data;
    if (!hf.readItem(*it, data)) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(data.size()));
    if (out != nullptr) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(data.size()),
                                reinterpret_cast<const jbyte *>(data.data()));
    }
    return out;
}

// 返回 [width, height, pixFmt, profile, colorspace, colorTrc, colorRange, bitDepth]
JNIEXPORT jintArray JNICALL
Java_com_heifviewer_HeifNative_probe(JNIEnv *env, jclass, jint fd) {
    g_error.clear();
    HeifFile hf;
    if (!hf.load(fd)) return nullptr;

    Prop *colr = hf.primaryColr();
    const AVPixelFormat fmt = hf.guessPixFmt();

    jint values[12];
    values[0] = hf.width;
    values[1] = hf.height;
    values[2] = static_cast<jint>(fmt);
    values[3] = 0;
    values[4] = colr != nullptr ? colr->matrix : 0;
    values[5] = colr != nullptr ? colr->transfer : 0;
    values[6] = colr != nullptr ? colr->fullRange : -1;
    values[7] = 10;
    values[8] = 0;   // irot 角度（逆时针 90° 的倍数）
    values[9] = 0;   // irot 镜像
    if (Prop *r = hf.primaryIrot()) {
        values[8] = r->rot;
        values[9] = r->mirror;
    }

    for (const auto &p : hf.props) {
        if (p.type == FOURCC('h', 'v', 'c', 'C')) {
            values[3] = p.profile;
            values[7] = p.bitLuma;
            break;
        }
    }
    if (Prop *h = hf.mainHvcC()) {
        values[3] = h->profile;
        values[7] = h->bitLuma;
    }

    values[10] = hf.previewW;   // 内嵌缩略图尺寸（0 表示没有）
    values[11] = hf.previewH;

    jintArray out = env->NewIntArray(12);
    if (out != nullptr) env->SetIntArrayRegion(out, 0, 12, values);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_heifviewer_HeifNative_pixFmtName(JNIEnv *env, jclass, jint fmt) {
    const char *name = av_get_pix_fmt_name(static_cast<AVPixelFormat>(fmt));
    return env->NewStringUTF(name != nullptr ? name : "unknown");
}

// 公共实现：把主图（或预览 item）解到 bitmap。hdr=true 时目标是 RGBA_F16。
jint decodeTo(JNIEnv *env, jint fd, jobject bitmap, bool hdr, float hdrPeak, bool fgamutOut) {
    g_error.clear();

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_getInfo 失败");
        return -1;
    }
    if (hdr && info.format != ANDROID_BITMAP_FORMAT_RGBA_F16) {
        setError("HDR 输出需要 RGBA_F16 的 Bitmap");
        return -1;
    }
    if (!hdr && info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        setError("目标 Bitmap 必须是 ARGB_8888");
        return -1;
    }

    HeifFile hf;
    if (!hf.load(fd)) return -2;

    const ColorCfg cc = colorOf(hf);
    const Layout lay = layoutOf(hf);

    RenderTarget rt;
    rt.width = static_cast<int>(info.width);
    rt.height = static_cast<int>(info.height);
    rt.hdrOut = hdr;
    rt.fgamutOut = hdr && fgamutOut;
    // 峰值来自 Java 侧读到的屏幕 HDR 余量（Display.getHdrCapabilities），
    // 兜底用 HLG 的标称峰值 4.93（=1000nit / 203nit）
    rt.peak = hdr ? (hdrPeak > 1.05f ? hdrPeak : 4.6f) : 1.0f;

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_lockPixels 失败");
        return -3;
    }
    rt.base = static_cast<uint8_t *>(pixels);
    rt.stride = static_cast<int>(info.stride);

    const auto t0 = std::chrono::steady_clock::now();
    const bool ok = decodeImage(hf, lay, cc, rt);
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - t0).count();
    LOGI("full %dx%d hdr=%d src=%dx%d tiles=%zu cost=%lldms%s",
         rt.width, rt.height, static_cast<int>(rt.hdrOut), lay.width, lay.height,
         lay.ids.size(), static_cast<long long>(ms), ok ? "" : " FAILED");
    AndroidBitmap_unlockPixels(env, bitmap);
    return ok ? 0 : -4;
}

// 高清层图块缓存的落盘目录。传空串就关掉缓存（调试用）。
// 每次设置顺手做一次超限清理，避免用户从没关过 App 时目录一直涨。
JNIEXPORT void JNICALL
Java_com_heifviewer_HeifNative_setTileCacheDir(JNIEnv *env, jclass, jstring dir) {
    std::string d;
    if (dir != nullptr) {
        const char *s = env->GetStringUTFChars(dir, nullptr);
        if (s != nullptr) {
            d = s;
            env->ReleaseStringUTFChars(dir, s);
        }
    }
    setCacheDir(d);
    if (!d.empty()) cacheTrim(d);
    LOGI("图块缓存目录=%s", d.c_str());
}

// 解码并画进 bitmap（必须是 ARGB_8888）。返回 0 成功。
JNIEXPORT jint JNICALL
Java_com_heifviewer_HeifNative_decodeToBitmap(JNIEnv *env, jclass, jint fd, jobject bitmap) {
    return decodeTo(env, fd, bitmap, false, 1.0f, false);
}

// peak：HDR 输出的峰值，单位是"多少个 203nit 参考白"（1.0 = SDR 白）
JNIEXPORT jint JNICALL
Java_com_heifviewer_HeifNative_decodeToBitmapHdr(JNIEnv *env, jclass, jint fd, jobject bitmap,
                                                 jfloat peak, jboolean fgamut) {
    return decodeTo(env, fd, bitmap, true, peak, fgamut == JNI_TRUE);
}

// 局部解码：只解 (srcX,srcY,srcW,srcH) 这一块原图，按 1:1 写进 bitmap。
// 放大看细节走这条，不必为了让 1:1 清楚去解出整张 61MP。
JNIEXPORT jint JNICALL
Java_com_heifviewer_HeifNative_decodeRegion(JNIEnv *env, jclass, jint fd, jobject bitmap,
                                            jint srcX, jint srcY, jint srcW, jint srcH,
                                            jboolean hdr, jfloat peak, jobject onTile,
                                            jint workers, jboolean fgamut) {
    g_error.clear();

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_getInfo 失败");
        return -1;
    }
    if (hdr && info.format != ANDROID_BITMAP_FORMAT_RGBA_F16) {
        setError("HDR 输出需要 RGBA_F16 的 Bitmap");
        return -1;
    }
    if (!hdr && info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        setError("目标 Bitmap 必须是 ARGB_8888");
        return -1;
    }

    HeifFile hf;
    if (!hf.load(fd)) return -2;

    const ColorCfg cc = colorOf(hf);
    const Layout lay = layoutOf(hf);

    RenderTarget rt;
    rt.width = static_cast<int>(info.width);
    rt.height = static_cast<int>(info.height);
    rt.hdrOut = hdr;
    rt.fgamutOut = hdr && fgamut == JNI_TRUE;
    rt.peak = hdr ? (peak > 1.05f ? peak : 4.6f) : 1.0f;

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_lockPixels 失败");
        return -3;
    }
    rt.base = static_cast<uint8_t *>(pixels);
    rt.stride = static_cast<int>(info.stride);

    jobject cb = nullptr;
    jobject cbGlobal = nullptr;
    jmethodID cbMid = nullptr;
    jclass cbCls = nullptr;
    if (onTile != nullptr) {
        cbCls = env->GetObjectClass(onTile);
        cbMid = cbCls != nullptr ? env->GetMethodID(cbCls, "run", "()V") : nullptr;
        if (cbMid != nullptr) {
            // 回调会在解码线程里被调用，而本地引用只属于当前线程 —— 必须升级成全局引用
            cbGlobal = env->NewGlobalRef(onTile);
            cb = cbGlobal != nullptr ? cbGlobal : onTile;
        }
    }

    JavaVM *vm = nullptr;
    env->GetJavaVM(&vm);
    const int nw = workers > 0 ? static_cast<int>(workers) : g_tileWorkers;
    const bool ok = decodeRegion(hf, lay, cc, rt, srcX, srcY, srcW, srcH, env, cb, cbMid, vm, nw);
    AndroidBitmap_unlockPixels(env, bitmap);
    if (cbGlobal != nullptr) env->DeleteGlobalRef(cbGlobal);
    if (cbCls != nullptr) env->DeleteLocalRef(cbCls);
    return ok ? 0 : -4;
}

// 先解内嵌缩略图（一般 1620×1080），出一张低清让用户不用等
JNIEXPORT jint JNICALL
Java_com_heifviewer_HeifNative_decodePreview(JNIEnv *env, jclass, jint fd, jobject bitmap) {
    g_error.clear();

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_getInfo 失败");
        return -1;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        setError("目标 Bitmap 必须是 ARGB_8888");
        return -1;
    }

    HeifFile hf;
    if (!hf.load(fd)) return -2;
    if (hf.previewId == 0 || hf.previewW <= 0 || hf.previewH <= 0) {
        setError("文件里没有内嵌缩略图");
        return -5;
    }

    Layout lay;
    lay.ids.assign(1, hf.previewId);
    lay.cols = 1;
    lay.tileW = hf.previewW;
    lay.tileH = hf.previewH;
    lay.width = hf.previewW;
    lay.height = hf.previewH;

    // 缩略图沿用主图的色彩参数（同一场景、同一条传递函数）
    ColorCfg cc = colorOf(hf);

    RenderTarget rt;
    rt.width = static_cast<int>(info.width);
    rt.height = static_cast<int>(info.height);
    rt.hdrOut = false;
    rt.peak = 1.0f;
    rt.cache = false;   // 内嵌预览不是主图图块，绝不能读写主图的图块缓存

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_lockPixels 失败");
        return -3;
    }
    rt.base = static_cast<uint8_t *>(pixels);
    rt.stride = static_cast<int>(info.stride);

    const bool ok = decodeImage(hf, lay, cc, rt);
    AndroidBitmap_unlockPixels(env, bitmap);
    return ok ? 0 : -4;
}

// 缩略图的 HDR 版本：和正式 HDR 输出走同一条曲线，换来"先低清后全尺寸"时不跳亮度
JNIEXPORT jint JNICALL
Java_com_heifviewer_HeifNative_decodePreviewHdr(JNIEnv *env, jclass, jint fd, jobject bitmap,
                                                jfloat peak, jboolean fgamut) {
    g_error.clear();

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_getInfo 失败");
        return -1;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_F16) {
        setError("HDR 预览需要 RGBA_F16 的 Bitmap");
        return -1;
    }

    HeifFile hf;
    if (!hf.load(fd)) return -2;
    if (hf.previewId == 0 || hf.previewW <= 0 || hf.previewH <= 0) {
        setError("文件里没有内嵌缩略图");
        return -5;
    }

    Layout lay;
    lay.ids.assign(1, hf.previewId);
    lay.cols = 1;
    lay.tileW = hf.previewW;
    lay.tileH = hf.previewH;
    lay.width = hf.previewW;
    lay.height = hf.previewH;

    ColorCfg cc = colorOf(hf);

    RenderTarget rt;
    rt.width = static_cast<int>(info.width);
    rt.height = static_cast<int>(info.height);
    rt.hdrOut = true;
    rt.fgamutOut = fgamut == JNI_TRUE;
    rt.peak = peak > 1.05f ? peak : 4.6f;
    rt.cache = false;   // 内嵌预览不碰主图图块缓存

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        setError("AndroidBitmap_lockPixels 失败");
        return -3;
    }
    rt.base = static_cast<uint8_t *>(pixels);
    rt.stride = static_cast<int>(info.stride);

    const bool ok = decodeImage(hf, lay, cc, rt);
    AndroidBitmap_unlockPixels(env, bitmap);
    return ok ? 0 : -4;
}

// 专业元数据：每行 "S|分组标题" 或 "K|键|值"
JNIEXPORT jobjectArray JNICALL
Java_com_heifviewer_HeifNative_metadata(JNIEnv *env, jclass, jint fd) {
    g_error.clear();

    HeifFile hf;
    if (!hf.load(fd)) return nullptr;

    std::vector<MetaLine> lines;

    ExifData ex;
    if (hf.exifId != 0) {
        if (Item *e = hf.findItem(hf.exifId)) {
            std::vector<uint8_t> raw;
            if (hf.readItem(*e, raw)) {
                if (!parseExifBlob(raw, ex)) LOGI("EXIF 解析失败，跳过");
            }
        }
    }

    int irot = 0;
    if (Prop *r = hf.primaryIrot()) irot = r->rot;

    appendCameraSection(lines, ex, irot);
    appendFormatSection(lines, hf, hf.size);

    jclass strCls = env->FindClass("java/lang/String");
    if (strCls == nullptr) return nullptr;
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(lines.size()), strCls, nullptr);
    if (arr == nullptr) return nullptr;

    for (size_t i = 0; i < lines.size(); i++) {
        std::string s;
        s += lines[i].kind;
        s += '|';
        s += lines[i].a;
        if (lines[i].kind == 'K') {
            s += '|';
            s += lines[i].b;
        }
        jstring js = env->NewStringUTF(s.c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_heifviewer_HeifNative_lastError(JNIEnv *env, jclass) {
    return env->NewStringUTF(g_error.c_str());
}

} // extern "C"
