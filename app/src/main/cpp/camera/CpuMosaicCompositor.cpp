// CPU recording engine: builds the recording grid straight into the encoder's
// YUV input (no GPU) and blends the telemetry overlay. composeGrid is the 1:1
// copy fast path; remapGrid reproduces every legacy shader layout.
#include <jni.h>
#include <math.h>
#include <new>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <time.h>
#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <mutex>
#include <memory>
#include <thread>
#include <vector>
#if defined(__ANDROID__) || defined(__linux__)
#include <sched.h>
#include <stdio.h>
#endif
#ifdef OD_OBSERVE_CPU_MOSAIC
#include <inttypes.h>
#if defined(__ANDROID__)
#include <android/log.h>
#else
#include <stdio.h>
#endif
#endif
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define OD_CPU_MOSAIC_NEON 1
#endif
#if defined(__aarch64__) && defined(OD_CPU_MOSAIC_NEON) && !defined(OD_REMAP_SCALAR)
#define OD_REMAP_NEON 1
#endif

namespace odcpu {

struct Planes {
    uint8_t* y;
    uint8_t* u;
    uint8_t* v;
    size_t capY;
    size_t capU;
    size_t capV;
    int rowY;
    int rowUV;
    int pixUV;
};

enum Chroma { kNv12 = 0, kNv21 = 1, kStrided = 2 };

static const int32_t kOverlayMagic = 0x4F564C31;  // "OVL1"

static int64_t nowNs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static Chroma chromaOf(const uint8_t* u, const uint8_t* v, int pix) {
    if (pix == 2 && v == u + 1) return kNv12;
    if (pix == 2 && u == v + 1) return kNv21;
    return kStrided;
}

#ifdef OD_OBSERVE_CPU_MOSAIC
// Opt-in route observation only. Totals belong to one caller thread and route.
enum class MosaicRoute { Joined, Separate, AliasFallback, RemapGrid, RemapDashcam, Count };

static const char* observedChroma(const Planes& p) {
    const Chroma c = chromaOf(p.u, p.v, p.pixUV);
    if (c == kNv12) return "nv12";
    if (c == kNv21) return "nv21";
    return p.pixUV == 1 ? "planar" : "strided";
}

static void observeMosaic(MosaicRoute route, const Planes& s, int sw, int sh,
                          const Planes& d, int dw, int dh, int skipY, int skipC,
                          unsigned joinedY, unsigned joinedC, bool windshield = false) {
    struct Totals {
        uint64_t frames, routes[(int) MosaicRoute::Count], joinedY, joinedC, skippedY, skippedC;
    };
    static thread_local Totals total{};
    ++total.frames;
    const uint64_t routeFrames = ++total.routes[(int) route];
    total.joinedY += joinedY;
    total.joinedC += joinedC;
    total.skippedY += (unsigned) skipY;
    total.skippedC += (unsigned) skipC;
    if (routeFrames != 1 && total.frames % 512 != 0) return;

    const char* names[] = {"exact_join_branch", "exact_separate", "exact_alias_fallback",
                           "remap_grid", "remap_dashcam"};
    char line[768];
    snprintf(line, sizeof(line), "current_route=%s current_src=%dx%d/%s/%d/%d/%d"
             " current_dst=%dx%d/%s/%d/%d/%d current_skip=%d/%d current_windshield=%d"
             " total_frames=%" PRIu64 " exact_join_frames=%" PRIu64 " exact_separate_frames=%" PRIu64
             " exact_alias_frames=%" PRIu64 " remap_grid_frames=%" PRIu64 " remap_dashcam_frames=%" PRIu64
             " joined_y_bands=%" PRIu64 " joined_c_bands=%" PRIu64
             " skipped_y_rows=%" PRIu64 " skipped_c_rows=%" PRIu64,
             names[(int) route], sw, sh, observedChroma(s), s.rowY, s.rowUV, s.pixUV,
             dw, dh, observedChroma(d), d.rowY, d.rowUV, d.pixUV, skipY, skipC, (int) windshield,
             total.frames, total.routes[(int) MosaicRoute::Joined], total.routes[(int) MosaicRoute::Separate],
             total.routes[(int) MosaicRoute::AliasFallback], total.routes[(int) MosaicRoute::RemapGrid],
             total.routes[(int) MosaicRoute::RemapDashcam], total.joinedY, total.joinedC,
             total.skippedY, total.skippedC);
#if defined(__ANDROID__)
    __android_log_write(ANDROID_LOG_INFO, "CpuMosaicRoute", line);
#else
    fprintf(stderr, "CpuMosaicRoute %s\n", line);
#endif
}
#endif

// True when `rows` rows of `samples` samples (pixel stride `pix`) fit in `cap` bytes.
// Interleaved chroma reads both bytes of a pair through min(u, v); the second
// byte is the other plane's sample, which that plane's own fits() check covers.
static bool fits(size_t cap, int rows, int row, int samples, int pix) {
    if (rows <= 0 || samples <= 0) return true;
    if (row <= 0 || pix <= 0) return false;
    uint64_t need = (uint64_t) (rows - 1) * (uint64_t) row
            + (uint64_t) (samples - 1) * (uint64_t) pix + 1u;
    return need <= (uint64_t) cap;
}

static void swapPairs(uint8_t* d, const uint8_t* s, int n) {
    int i = 0;
#ifdef OD_CPU_MOSAIC_NEON
    for (; i <= n - 16; i += 16) vst1q_u8(d + i, vrev16q_u8(vld1q_u8(s + i)));
#endif
    for (; i + 1 < n; i += 2) {
        uint8_t a = s[i];
        d[i] = s[i + 1];
        d[i + 1] = a;
    }
}

// A pair of planar rows can be copied in bulk. For mixed planar/interleaved
// layouts, use structured NEON loads/stores to convert 16 chroma samples at
// once, preserving the U/V order and leaving row padding untouched.
static void copyChromaRow(const uint8_t* su, const uint8_t* sv, int sPix, Chroma sc,
                          uint8_t* du, uint8_t* dv, int dPix, Chroma dc, int n) {
    if (sPix == 1 && dPix == 1) {
        memcpy(du, su, (size_t) n);
        memcpy(dv, sv, (size_t) n);
        return;
    }
    int i = 0;
#ifdef OD_CPU_MOSAIC_NEON
    if (sPix == 1 && dc != kStrided) {
        uint8_t* dst = dc == kNv12 ? du : dv;
        for (; i + 16 <= n; i += 16) {
            uint8x16x2_t pair;
            pair.val[0] = vld1q_u8((dc == kNv12 ? su : sv) + i);
            pair.val[1] = vld1q_u8((dc == kNv12 ? sv : su) + i);
            vst2q_u8(dst + (size_t) i * 2, pair);
        }
    } else if (sc != kStrided && dPix == 1) {
        const uint8_t* src = sc == kNv12 ? su : sv;
        for (; i + 16 <= n; i += 16) {
            const uint8x16x2_t pair = vld2q_u8(src + (size_t) i * 2);
            vst1q_u8(du + i, pair.val[sc == kNv12 ? 0 : 1]);
            vst1q_u8(dv + i, pair.val[sc == kNv12 ? 1 : 0]);
        }
    }
#endif
    for (; i < n; i++) {
        du[(size_t) i * dPix] = su[(size_t) i * sPix];
        dv[(size_t) i * dPix] = sv[(size_t) i * sPix];
    }
}

// Address ranges may share a backing allocation, even when individual row copies do not.
static bool rangesOverlap(const uint8_t* a, size_t aSize, const uint8_t* b, size_t bSize) {
    const uintptr_t x = (uintptr_t) a, y = (uintptr_t) b;
    return x <= y ? y - x < aSize : x - y < bSize;
}

static bool disjointFrameBuffers(const Planes& src, const Planes& dst, Chroma dstChroma) {
    const uint8_t* in[] = {src.y, src.u, src.v};
    const uint8_t* out[] = {dst.y, dst.u, dst.v};
    const size_t inSize[] = {src.capY, src.capU, src.capV};
    const size_t outSize[] = {dst.capY, dst.capU, dst.capV};
    for (int i = 0; i < 3; ++i) {
        for (int j = 0; j < 3; ++j) {
            if (rangesOverlap(in[i], inSize[i], out[j], outSize[j])) return false;
        }
    }
    return !rangesOverlap(dst.y, dst.capY, dst.u, dst.capU)
            && !rangesOverlap(dst.y, dst.capY, dst.v, dst.capV)
            && (dstChroma != kStrided || !rangesOverlap(dst.u, dst.capU, dst.v, dst.capV));
}

// Specialize the separate-tile loop so layouts with no adjacent pair keep their inner loops.
template <bool joinAdjacent>
static void copyGridRows(const Planes& s, const Planes& d, Chroma dc,
                         const int srcX[4], int camW, int camH, int skipY, int skipC) {
    const Chroma sc = chromaOf(s.u, s.v, s.pixUV);
    const bool interleaved = sc != kStrided && dc != kStrided;
    const uint8_t* sBase = sc == kNv21 ? s.v : s.u;
    uint8_t* dBase = dc == kNv21 ? d.v : d.u;
    const int halfH = camH / 2;

    for (int q = 0; q < 4; ++q) {
        const int ox = (q & 1) * camW;
        const int oy = (q >> 1) * camH;
        const int sx = srcX[q];
        const bool pair = joinAdjacent && !(q & 1) && srcX[q + 1] == sx + camW;
        const int copyW = pair ? camW * 2 : camW;
        for (int r = std::max(0, skipY - oy); r < camH; r++) {
            memcpy(d.y + (size_t) (oy + r) * d.rowY + ox, s.y + (size_t) r * s.rowY + sx,
                   (size_t) copyW);
        }
        for (int r = std::max(0, skipC - oy / 2); r < halfH; r++) {
            const size_t sRow = (size_t) r * s.rowUV;
            const size_t dRow = (size_t) (oy / 2 + r) * d.rowUV;
            if (interleaved) {
                const uint8_t* src = sBase + sRow + sx;
                uint8_t* dst = dBase + dRow + ox;
                if (sc == dc) memcpy(dst, src, (size_t) copyW);
                else swapPairs(dst, src, copyW);
            } else {
                const uint8_t* su = s.u + sRow + (size_t) (sx / 2) * s.pixUV;
                const uint8_t* sv = s.v + sRow + (size_t) (sx / 2) * s.pixUV;
                uint8_t* du = d.u + dRow + (size_t) (ox / 2) * d.pixUV;
                uint8_t* dv = d.v + dRow + (size_t) (ox / 2) * d.pixUV;
                copyChromaRow(su, sv, s.pixUV, sc, du, dv, d.pixUV, dc, copyW / 2);
            }
        }
        if (pair) ++q;
    }
}

// Quadrants: 0=TL, 1=TR, 2=BL, 3=BR; srcX[q] is the tile's left column in the strip.
// skipY / skipC: leading destination luma / chroma rows not written, because the
// overlay blend overwrites them whole (overlayCoveredTop).
int composeGrid(const Planes& s, int srcW, int srcH, const Planes& d, int dstW, int dstH,
                const int srcX[4], int camW, int camH, int skipY = 0, int skipC = 0) {
    if (camW <= 0 || camH <= 0 || (camW & 1) || (camH & 1)) return -10;
    if (camW > dstW / 2 || camH > dstH / 2 || srcH < camH || srcW < camW) return -11;
    for (int q = 0; q < 4; q++) {
        if (srcX[q] < 0 || (srcX[q] & 1) || srcX[q] > srcW - camW) return -12;
    }
    if (!s.y || !s.u || !s.v || !d.y || !d.u || !d.v) return -13;
    if (s.rowY < srcW || d.rowY < 2 * camW) return -14;
    if (s.rowUV <= 0 || d.rowUV <= 0 || s.pixUV <= 0 || d.pixUV <= 0
            || srcW / 2 > s.rowUV / s.pixUV || camW > d.rowUV / d.pixUV) return -15;
    if (!fits(s.capY, camH, s.rowY, srcW, 1)) return -20;
    if (!fits(s.capU, camH / 2, s.rowUV, srcW / 2, s.pixUV)
            || !fits(s.capV, camH / 2, s.rowUV, srcW / 2, s.pixUV)) return -21;
    if (!fits(d.capY, 2 * camH, d.rowY, 2 * camW, 1)) return -22;
    if (!fits(d.capU, camH, d.rowUV, camW, d.pixUV)
            || !fits(d.capV, camH, d.rowUV, camW, d.pixUV)) return -23;

    skipY = std::max(skipY, 0);
    skipC = std::max(skipC, 0);
    const Chroma dc = chromaOf(d.u, d.v, d.pixUV);
    // Join only left-to-right neighbors on the same row, with no plane aliasing.
    const bool adjacent = srcX[1] == srcX[0] + camW || srcX[3] == srcX[2] + camW;
    const bool joined = adjacent && disjointFrameBuffers(s, d, dc);
    if (joined) {
        copyGridRows<true>(s, d, dc, srcX, camW, camH, skipY, skipC);
    } else {
        copyGridRows<false>(s, d, dc, srcX, camW, camH, skipY, skipC);
    }
#ifdef OD_OBSERVE_CPU_MOSAIC
    const bool top = joined && srcX[1] == srcX[0] + camW;
    const bool bottom = joined && srcX[3] == srcX[2] + camW;
    const unsigned joinedY = (top && skipY < camH) + (bottom && skipY < 2 * camH);
    const unsigned joinedC = (top && skipC < camH / 2) + (bottom && skipC < camH);
    const MosaicRoute route = joined ? MosaicRoute::Joined :
            adjacent ? MosaicRoute::AliasFallback : MosaicRoute::Separate;
    observeMosaic(route, s, srcW, srcH, d, dstW, dstH, std::min(skipY, 2 * camH),
                  std::min(skipC, camH), joinedY, joinedC);
#endif
    return 0;
}

// Table layout: int32 header[4] {magic, w, h, ready}, int32 spansY[h][2],
// int32 spansC[h/2][2], uint16 tabY[h][w][2] {a*Y*256, 256-a*256},
// uint16 tabC[h/2][w/2][3] {a*U*256, a*V*256, 256-a*256},
// then the baked opaque rows: uint8 bakedY[h][w], uint8 bakedC[h/2][w/2][2] {U, V},
// uint8 opaqueY[h], uint8 opaqueC[h/2] (1: that row's span blends to its baked bytes).
size_t overlayBytes(int w, int h) {
    if (w <= 0 || h <= 0 || (w & 1) || (h & 1) || w > 8192 || h > 2048) return 0;
    const size_t wc = (size_t) w / 2, hc = (size_t) h / 2;
    return 16 + (size_t) h * 8 + hc * 8 + (size_t) w * h * 4 + wc * hc * 6
            + (size_t) w * h + wc * hc * 2 + (size_t) h + hc;
}

// Pointers into a table laid out as above.
struct OverlayBaked {
    uint8_t* y;
    uint8_t* c;
    uint8_t* opaqueY;
    uint8_t* opaqueC;
};

static OverlayBaked overlayBaked(uint8_t* table, int w, int h) {
    const size_t wc = (size_t) w / 2, hc = (size_t) h / 2;
    uint8_t* y = table + 16 + (size_t) h * 8 + hc * 8 + (size_t) w * h * 4 + wc * hc * 6;
    uint8_t* c = y + (size_t) w * h;
    uint8_t* opaqueY = c + wc * hc * 2;
    return {y, c, opaqueY, opaqueY + h};
}

static inline uint16_t clampU16(double v) {
    long r = lround(v);
    if (r < 0) return 0;
    if (r > 65535) return 65535;
    return (uint16_t) r;
}

// rgba: premultiplied RGBA8 (Android ARGB_8888 memory order), drawn over the
// top w x h of the frame with bilinear scaling, like the GL overlay pass.
// Colour math is BT.601 limited range, the encoder's RGB->YUV conversion.
//
// The row, column and run helpers below are deliberately not inlined: a full
// build (prepareOverlay) and a partial one (updateOverlay) run the same compiled
// code on the same inputs, so they write the same bits under any float flags.

// Horizontal bilinear mapping of one output column; identical for every row.
struct OverlayColumn {
    int x0, x1;
    double wx;
};

// Vertical bilinear mapping of one output row.
struct OverlayRow {
    const uint8_t* r0;
    const uint8_t* r1;
    double wy;
    int y0, y1;
};

// Bilinear weights on four identical texels return that texel exactly
// (p + 0 * w == p, fused or not), so a uniform footprint depends only on its
// colour. Opaque strips are mostly one colour: reuse the last uniform result.
struct OverlayMemo {
    uint32_t pix = 0;
    bool valid = false;
    uint16_t y = 0, inv = 256;
    float a = 0.f, u = 0.f, v = 0.f;
};

// Preserve the original double expression and clamping (no accumulated step).
__attribute__((noinline))
static void overlayColumns(OverlayColumn* columns, int bw, int w) {
    for (int x = 0; x < w; x++) {
        double fx = ((double) x + 0.5) * bw / w - 0.5;
        if (fx < 0) fx = 0;
        if (fx > bw - 1) fx = bw - 1;
        const int x0 = (int) fx;
        columns[x] = {x0, x0 + 1 < bw ? x0 + 1 : x0, fx - x0};
    }
}

__attribute__((noinline))
static OverlayRow overlayRow(const uint8_t* rgba, int rowBytes, int bh, int h, int y) {
    double fy = ((double) y + 0.5) * bh / h - 0.5;
    if (fy < 0) fy = 0;
    if (fy > bh - 1) fy = bh - 1;
    const int y0 = (int) fy;
    const int y1 = y0 + 1 < bh ? y0 + 1 : y0;
    return {rgba + (size_t) y0 * rowBytes, rgba + (size_t) y1 * rowBytes, fy - y0, y0, y1};
}

// Luma entries, and each pixel's alpha and alpha-weighted U/V, for columns
// [xa, xb) of one output row.
__attribute__((noinline))
static void overlayLumaRun(const OverlayRow& row, const OverlayColumn* columns, int xa, int xb,
                           uint16_t* ty, float* rowA, float* rowU, float* rowV,
                           OverlayMemo& sharedMemo) {
    const uint8_t* r0 = row.r0;
    const uint8_t* r1 = row.r1;
    const double wy = row.wy;
    OverlayMemo memo = sharedMemo;
    for (int x = xa; x < xb; x++) {
        const OverlayColumn& column = columns[x];
        const int x0 = column.x0;
        const int x1 = column.x1;
        const double wx = column.wx;
        const uint8_t* p00 = r0 + (size_t) x0 * 4;
        const uint8_t* p01 = r0 + (size_t) x1 * 4;
        const uint8_t* p10 = r1 + (size_t) x0 * 4;
        const uint8_t* p11 = r1 + (size_t) x1 * 4;
        if ((p00[3] | p01[3] | p10[3] | p11[3]) == 0) {
            // Premultiplied: zero alpha means zero colour too.
            ty[x * 2] = 0;
            ty[x * 2 + 1] = 256;
            rowA[x] = rowU[x] = rowV[x] = 0.0f;
            continue;
        }
        uint32_t q00, q01, q10, q11;
        memcpy(&q00, p00, 4);
        memcpy(&q01, p01, 4);
        memcpy(&q10, p10, 4);
        memcpy(&q11, p11, 4);
        const bool uniform = q00 == q01 && q00 == q10 && q00 == q11;
        if (uniform && memo.valid && q00 == memo.pix) {
            ty[x * 2] = memo.y;
            ty[x * 2 + 1] = memo.inv;
            rowA[x] = memo.a;
            rowU[x] = memo.u;
            rowV[x] = memo.v;
            continue;
        }
        double c[4];
        for (int ch = 0; ch < 4; ch++) {
            const double top = p00[ch] + (p01[ch] - p00[ch]) * wx;
            const double bot = p10[ch] + (p11[ch] - p10[ch]) * wx;
            c[ch] = top + (bot - top) * wy;
        }
        const double a = c[3] / 255.0;
        const double yv = 16.0 + (65.481 * c[0] + 128.553 * c[1] + 24.966 * c[2]) / 255.0;
        const double uv = 128.0 + (-37.797 * c[0] - 74.203 * c[1] + 112.0 * c[2]) / 255.0;
        const double vv = 128.0 + (112.0 * c[0] - 93.786 * c[1] - 18.214 * c[2]) / 255.0;
        const long a256 = lround(a * 256.0);
        ty[x * 2] = a256 > 0 ? clampU16(a * yv * 256.0) : 0;
        ty[x * 2 + 1] = (uint16_t) (256 - (a256 < 0 ? 0 : a256 > 256 ? 256 : a256));
        rowA[x] = (float) a;
        rowU[x] = (float) (a * uv);
        rowV[x] = (float) (a * vv);
        if (uniform) {
            memo.pix = q00;
            memo.valid = true;
            memo.y = ty[x * 2];
            memo.inv = ty[x * 2 + 1];
            memo.a = rowA[x];
            memo.u = rowU[x];
            memo.v = rowV[x];
        }
    }
    sharedMemo = memo;
}

// Chroma entries for cells [xca, xcb) from the two luma rows computed above.
__attribute__((noinline))
static void overlayChromaRun(float* const rowA[2], float* const rowU[2], float* const rowV[2],
                             int xca, int xcb, uint16_t* tc) {
    for (int xc = xca; xc < xcb; xc++) {
        const int x = xc * 2;
        const double a = ((double) rowA[0][x] + rowA[0][x + 1] + rowA[1][x] + rowA[1][x + 1]) * 0.25;
        // Zero (or rounded-to-zero) alpha is an identity blend. Do not
        // load/average the two chroma channels when their weights are unused.
        const long a256 = a == 0.0 ? 0 : lround(a * 256.0);
        if (a256 <= 0) {
            tc[xc * 3] = tc[xc * 3 + 1] = 0;
            tc[xc * 3 + 2] = 256;
            continue;
        }
        const double pu = ((double) rowU[0][x] + rowU[0][x + 1] + rowU[1][x] + rowU[1][x + 1]) * 0.25;
        const double pv = ((double) rowV[0][x] + rowV[0][x + 1] + rowV[1][x] + rowV[1][x + 1]) * 0.25;
        tc[xc * 3] = clampU16(pu * 256.0);
        tc[xc * 3 + 1] = clampU16(pv * 256.0);
        tc[xc * 3 + 2] = (uint16_t) (256 - (a256 > 256 ? 256 : a256));
    }
}

// [first, last + 1) of the entries that blend something (inverse alpha below 256), or {0, 0}.
static void overlaySpan(const uint16_t* inv, int n, int step, int32_t* span) {
    int first = 0;
    while (first < n && inv[(size_t) first * step] == 256) first++;
    if (first == n) {
        span[0] = span[1] = 0;
        return;
    }
    int last = n - 1;
    while (inv[(size_t) last * step] == 256) last--;
    span[0] = first;
    span[1] = last + 1;
}

static inline uint8_t mix(uint32_t premul, uint32_t inv, uint32_t dst) {
    uint32_t v = (premul + inv * dst + 128u) >> 8;
    return (uint8_t) (v > 255u ? 255u : v);
}

// A row whose whole span has inverse alpha 0 blends to mix(premul, 0, any) = the
// same bytes over every frame: store them so blendOverlay copies the row instead.
// t holds n entries of `step` uint16, each {premul[0..ch), inv}. The whole baked
// row is written (zero where unused) so a partial rebuild matches a full one.
static void overlayBake(const uint16_t* t, int n, int step, int ch, const int32_t* span,
                        uint8_t* baked, uint8_t* opaque) {
    const int x0 = span[0], x1 = span[1];
    bool all = x1 > x0;
    for (int x = x0; all && x < x1; x++) all = t[(size_t) x * step + ch] == 0;
    *opaque = all ? 1 : 0;
    memset(baked, 0, (size_t) n * ch);
    if (!all) return;
    for (int x = x0; x < x1; x++) {
        for (int c = 0; c < ch; c++) baked[(size_t) x * ch + c] = mix(t[(size_t) x * step + c], 0, 0);
    }
}

bool prepareOverlay(const uint8_t* rgba, size_t rgbaCap, int bw, int bh, int rowBytes,
                    uint8_t* out, size_t outCap, int w, int h) {
    const size_t need = overlayBytes(w, h);
    if (!rgba || !out || need == 0 || need > outCap) return false;
    if (bw <= 0 || bh <= 0 || rowBytes < bw * 4) return false;
    if ((uint64_t) (bh - 1) * (uint64_t) rowBytes + (uint64_t) bw * 4u > (uint64_t) rgbaCap) return false;
    if (((uintptr_t) out & 3u) != 0) return false;

    int32_t* hdr = (int32_t*) out;
    hdr[0] = kOverlayMagic;
    hdr[1] = w;
    hdr[2] = h;
    hdr[3] = 0;
    int32_t* spansY = hdr + 4;
    int32_t* spansC = spansY + (size_t) h * 2;
    uint16_t* tabY = (uint16_t*) (spansC + (size_t) (h / 2) * 2);
    uint16_t* tabC = tabY + (size_t) w * h * 2;
    const int wc = w / 2;

    // Per pixel of the current row pair: alpha and alpha-weighted U/V.
    float* scratch = new (std::nothrow) float[(size_t) w * 6];
    if (!scratch) return false;
    float* rowA[2] = {scratch, scratch + w};
    float* rowU[2] = {scratch + 2 * (size_t) w, scratch + 3 * (size_t) w};
    float* rowV[2] = {scratch + 4 * (size_t) w, scratch + 5 * (size_t) w};

    OverlayColumn* columns = new (std::nothrow) OverlayColumn[w];
    if (!columns) {
        delete[] scratch;
        return false;
    }
    overlayColumns(columns, bw, w);
    const OverlayBaked baked = overlayBaked(out, w, h);

    OverlayMemo memo;
    for (int yc = 0; yc < h / 2; yc++) {
        for (int k = 0; k < 2; k++) {
            const int y = yc * 2 + k;
            const OverlayRow row = overlayRow(rgba, rowBytes, bh, h, y);
            uint16_t* ty = tabY + (size_t) y * w * 2;
            overlayLumaRun(row, columns, 0, w, ty, rowA[k], rowU[k], rowV[k], memo);
            overlaySpan(ty + 1, w, 2, spansY + (size_t) y * 2);
            overlayBake(ty, w, 2, 1, spansY + (size_t) y * 2, baked.y + (size_t) y * w, baked.opaqueY + y);
        }
        uint16_t* tc = tabC + (size_t) yc * wc * 3;
        overlayChromaRun(rowA, rowU, rowV, 0, wc, tc);
        overlaySpan(tc + 2, wc, 3, spansC + (size_t) yc * 2);
        overlayBake(tc, wc, 3, 2, spansC + (size_t) yc * 2, baked.c + (size_t) yc * w, baked.opaqueC + yc);
    }
    delete[] columns;
    delete[] scratch;
    hdr[3] = 1;
    return true;
}

// Sets every texel's alpha to 255: premultiplied RGB at full alpha is the overlay
// drawn over black (the opaque recording strip).
bool forceOpaque(uint8_t* rgba, size_t rgbaCap, int bw, int bh, int rowBytes) {
    if (!rgba || bw <= 0 || bh <= 0 || rowBytes < bw * 4) return false;
    if ((uint64_t) (bh - 1) * (uint64_t) rowBytes + (uint64_t) bw * 4u > (uint64_t) rgbaCap) return false;
    for (int y = 0; y < bh; y++) {
        uint8_t* alpha = rgba + (size_t) y * rowBytes + 3;
        for (int x = 0; x < bw; x++) alpha[(size_t) x * 4] = 0xFF;
    }
    return true;
}

// out holds the table prepareOverlay built from prev. Rewrites only the cells whose
// source texels differ in rgba, leaving exactly the table prepareOverlay(rgba) writes.
// Returns the chroma cells recomputed (0: same bitmap), or -1 when it cannot run and
// the caller must rebuild with prepareOverlay; out is untouched in that case.
int updateOverlay(const uint8_t* prev, size_t prevCap, const uint8_t* rgba, size_t rgbaCap,
                  int bw, int bh, int rowBytes, uint8_t* out, size_t outCap, int w, int h) {
    const size_t need = overlayBytes(w, h);
    if (!prev || !rgba || !out || need == 0 || need > outCap) return -1;
    if (bw <= 0 || bh <= 0 || rowBytes < bw * 4) return -1;
    const uint64_t bitmapBytes = (uint64_t) (bh - 1) * (uint64_t) rowBytes + (uint64_t) bw * 4u;
    if (bitmapBytes > (uint64_t) rgbaCap || bitmapBytes > (uint64_t) prevCap) return -1;
    if (((uintptr_t) out & 3u) != 0) return -1;
    int32_t* hdr = (int32_t*) out;
    if (hdr[0] != kOverlayMagic || hdr[1] != w || hdr[2] != h || hdr[3] != 1) return -1;

    // Changed source rows, and changed columns in tiles of 8 texels (text edits are
    // narrow). Their product over-covers the changed texels, which is always safe.
    constexpr int kTile = 8;
    const int tiles = (bw + kTile - 1) / kTile;
    const int wc = w / 2, hc = h / 2;
    // rowsBefore[r] / tilesBefore[t]: changed rows below r / changed tiles below t.
    int32_t* counts = new (std::nothrow) int32_t[(size_t) bh + tiles + 2];
    if (!counts) return -1;
    int32_t* rowsBefore = counts;
    int32_t* tilesBefore = counts + bh + 1;
    uint8_t* tileChanged = new (std::nothrow) uint8_t[(size_t) tiles + wc];
    if (!tileChanged) {
        delete[] counts;
        return -1;
    }
    uint8_t* cellChanged = tileChanged + tiles;
    memset(tileChanged, 0, (size_t) tiles);
    rowsBefore[0] = 0;
    for (int r = 0; r < bh; r++) {
        const uint8_t* was = prev + (size_t) r * rowBytes;
        const uint8_t* now = rgba + (size_t) r * rowBytes;
        const bool changed = memcmp(was, now, (size_t) bw * 4) != 0;
        rowsBefore[r + 1] = rowsBefore[r] + (changed ? 1 : 0);
        if (!changed) continue;
        for (int t = 0; t < tiles; t++) {
            if (tileChanged[t]) continue;
            const int x = t * kTile;
            const int n = bw - x < kTile ? bw - x : kTile;
            if (memcmp(was + (size_t) x * 4, now + (size_t) x * 4, (size_t) n * 4) != 0) tileChanged[t] = 1;
        }
    }
    if (rowsBefore[bh] == 0) {
        delete[] tileChanged;
        delete[] counts;
        return 0;
    }
    tilesBefore[0] = 0;
    for (int t = 0; t < tiles; t++) tilesBefore[t + 1] = tilesBefore[t] + tileChanged[t];

    float* scratch = new (std::nothrow) float[(size_t) w * 6];
    OverlayColumn* columns = new (std::nothrow) OverlayColumn[w];
    if (!scratch || !columns) {
        delete[] columns;
        delete[] scratch;
        delete[] tileChanged;
        delete[] counts;
        return -1;
    }
    float* rowA[2] = {scratch, scratch + w};
    float* rowU[2] = {scratch + 2 * (size_t) w, scratch + 3 * (size_t) w};
    float* rowV[2] = {scratch + 4 * (size_t) w, scratch + 5 * (size_t) w};
    overlayColumns(columns, bw, w);

    // A chroma cell covers luma columns 2xc and 2xc + 1; x0 never decreases with x,
    // so their texels lie in [columns[2xc].x0, columns[2xc + 1].x1].
    for (int xc = 0; xc < wc; xc++) {
        const int ta = columns[xc * 2].x0 / kTile;
        const int tb = columns[xc * 2 + 1].x1 / kTile;
        cellChanged[xc] = tilesBefore[tb + 1] - tilesBefore[ta] > 0;
    }

    int32_t* spansY = hdr + 4;
    int32_t* spansC = spansY + (size_t) h * 2;
    uint16_t* tabY = (uint16_t*) (spansC + (size_t) hc * 2);
    uint16_t* tabC = tabY + (size_t) w * h * 2;
    const OverlayBaked baked = overlayBaked(out, w, h);
    OverlayMemo memo;
    int cells = 0;
    for (int yc = 0; yc < hc; yc++) {
        const OverlayRow rows[2] = {overlayRow(rgba, rowBytes, bh, h, yc * 2),
                                    overlayRow(rgba, rowBytes, bh, h, yc * 2 + 1)};
        // Same argument vertically: the cell's texels lie in rows [rows[0].y0, rows[1].y1].
        if (rowsBefore[rows[1].y1 + 1] - rowsBefore[rows[0].y0] == 0) continue;
        uint16_t* tc = tabC + (size_t) yc * wc * 3;
        bool touched = false;
        for (int xc = 0; xc < wc;) {
            if (!cellChanged[xc]) {
                xc++;
                continue;
            }
            int xe = xc + 1;
            while (xe < wc && cellChanged[xe]) xe++;
            for (int k = 0; k < 2; k++) {
                overlayLumaRun(rows[k], columns, xc * 2, xe * 2,
                               tabY + (size_t) (yc * 2 + k) * w * 2, rowA[k], rowU[k], rowV[k], memo);
            }
            overlayChromaRun(rowA, rowU, rowV, xc, xe, tc);
            cells += xe - xc;
            touched = true;
            xc = xe;
        }
        if (!touched) continue;
        for (int k = 0; k < 2; k++) {
            const int y = yc * 2 + k;
            uint16_t* ty = tabY + (size_t) y * w * 2;
            overlaySpan(ty + 1, w, 2, spansY + (size_t) y * 2);
            overlayBake(ty, w, 2, 1, spansY + (size_t) y * 2, baked.y + (size_t) y * w, baked.opaqueY + y);
        }
        overlaySpan(tc + 2, wc, 3, spansC + (size_t) yc * 2);
        overlayBake(tc, wc, 3, 2, spansC + (size_t) yc * 2, baked.c + (size_t) yc * w, baked.opaqueC + yc);
    }
    delete[] columns;
    delete[] scratch;
    delete[] tileChanged;
    delete[] counts;
    return cells;
}

#ifdef OD_CPU_MOSAIC_NEON
// Match mix() exactly, including rounding and saturation. Widen before
// adding: arbitrary 16-bit table weights can produce a sum above 65535.
static inline uint8x8_t mix8(uint16x8_t premul, uint16x8_t inv, uint8x8_t dst) {
    const uint16x8_t pixels = vmovl_u8(dst);
    const uint32x4_t lo = vmlal_u16(vmovl_u16(vget_low_u16(premul)),
                                    vget_low_u16(inv), vget_low_u16(pixels));
    const uint32x4_t hi = vmlal_u16(vmovl_u16(vget_high_u16(premul)),
                                    vget_high_u16(inv), vget_high_u16(pixels));
    return vqmovn_u16(vcombine_u16(vqrshrn_n_u32(lo, 8), vqrshrn_n_u32(hi, 8)));
}
#endif

// Blend n luma pixels; t and row point at the span start. Out of line and
// pointer-stepped so the baked-row branch in blendOverlay cannot change this loop.
__attribute__((noinline))
static void mixRowY(const uint16_t* t, uint8_t* row, int n) {
#ifdef OD_CPU_MOSAIC_NEON
    for (; n >= 8; n -= 8, t += 16, row += 8) {
        const uint16x8x2_t weights = vld2q_u16(t);
        vst1_u8(row, mix8(weights.val[0], weights.val[1], vld1_u8(row)));
    }
#endif
    for (; n > 0; n--, t += 2, row++) *row = mix(t[0], t[1], *row);
}

// Chroma counterpart of mixRowY: n {U, V} samples, ur/vr at the span start,
// dc = chromaOf(ur, vr, pixUV).
__attribute__((noinline))
static void mixRowC(const uint16_t* t, uint8_t* ur, uint8_t* vr, int pixUV, Chroma dc, int n) {
#ifdef OD_CPU_MOSAIC_NEON
    if (pixUV == 1) {
        for (; n >= 8; n -= 8, t += 24, ur += 8, vr += 8) {
            const uint16x8x3_t weights = vld3q_u16(t);
            vst1_u8(ur, mix8(weights.val[0], weights.val[2], vld1_u8(ur)));
            vst1_u8(vr, mix8(weights.val[1], weights.val[2], vld1_u8(vr)));
        }
    } else if (dc != kStrided) {
        uint8_t* dst = dc == kNv12 ? ur : vr;
        const int uIndex = dc == kNv12 ? 0 : 1;
        const int vIndex = 1 - uIndex;
        const int blocks = n / 8;
        for (int i = 0; i < blocks; i++, t += 24, dst += 16) {
            const uint16x8x3_t weights = vld3q_u16(t);
            uint8x8x2_t pair = vld2_u8(dst);
            pair.val[uIndex] = mix8(weights.val[0], weights.val[2], pair.val[uIndex]);
            pair.val[vIndex] = mix8(weights.val[1], weights.val[2], pair.val[vIndex]);
            vst2_u8(dst, pair);
        }
        n -= blocks * 8;
        ur += (size_t) blocks * 16;
        vr += (size_t) blocks * 16;
    }
#else
    (void) dc;
#endif
    for (; n > 0; n--, t += 3, ur += pixUV, vr += pixUV) {
        *ur = mix(t[0], t[2], *ur);
        *vr = mix(t[1], t[2], *vr);
    }
}

// blendOverlay's checks: 0 = it will blend, 1 = no overlay table yet, negative = rejected.
static int overlayCheck(const uint8_t* table, size_t tableCap, const Planes& d, int dstW, int dstH) {
    if (!table || tableCap < 16 || ((uintptr_t) table & 3u) != 0) return -30;
    const int32_t* hdr = (const int32_t*) table;
    if (hdr[0] != kOverlayMagic) return -31;
    if (hdr[3] != 1) return 1;
    const int w = hdr[1], h = hdr[2];
    const size_t need = overlayBytes(w, h);
    if (need == 0 || need > tableCap) return -32;
    if (w > dstW || h > dstH) return -33;
    if (!d.y || !d.u || !d.v) return -34;
    if (!fits(d.capY, h, d.rowY, w, 1)) return -35;
    if (!fits(d.capU, h / 2, d.rowUV, w / 2, d.pixUV)
            || !fits(d.capV, h / 2, d.rowUV, w / 2, d.pixUV)) return -36;
    return 0;
}

// Leading rows that blendOverlay(table, d) will overwrite whole over columns
// [0, coverW): baked opaque rows whose span starts at 0 and reaches coverW.
// 0 when the table will not blend.
void overlayCoveredTop(const uint8_t* table, size_t tableCap, const Planes& d, int dstW, int dstH,
                       int coverW, int* rowsY, int* rowsC) {
    *rowsY = 0;
    *rowsC = 0;
    if (coverW <= 0 || (coverW & 1) || overlayCheck(table, tableCap, d, dstW, dstH) != 0) return;
    const int32_t* hdr = (const int32_t*) table;
    const int w = hdr[1], h = hdr[2];
    if (w < coverW) return;
    const int32_t* spansY = hdr + 4;
    const int32_t* spansC = spansY + (size_t) h * 2;
    const OverlayBaked baked = overlayBaked(const_cast<uint8_t*>(table), w, h);
    int y = 0;
    while (y < h && baked.opaqueY[y] && spansY[y * 2] <= 0 && spansY[y * 2 + 1] >= coverW) y++;
    int yc = 0;
    while (yc < h / 2 && baked.opaqueC[yc] && spansC[yc * 2] <= 0
            && spansC[yc * 2 + 1] >= coverW / 2) yc++;
    *rowsY = y;
    *rowsC = yc;
}

// 0 = blended, 1 = no overlay table yet, negative = rejected.
int blendOverlay(const uint8_t* table, size_t tableCap, const Planes& d, int dstW, int dstH) {
    const int check = overlayCheck(table, tableCap, d, dstW, dstH);
    if (check != 0) return check;
    const int32_t* hdr = (const int32_t*) table;
    const int w = hdr[1], h = hdr[2];
    const int32_t* spansY = hdr + 4;
    const int32_t* spansC = spansY + (size_t) h * 2;
    const uint16_t* tabY = (const uint16_t*) (spansC + (size_t) (h / 2) * 2);
    const uint16_t* tabC = tabY + (size_t) w * h * 2;
    const int wc = w / 2;
    const OverlayBaked baked = overlayBaked(const_cast<uint8_t*>(table), w, h);
    for (int y = 0; y < h; y++) {
        int x0 = spansY[y * 2], x1 = spansY[y * 2 + 1];
        x0 = std::max(0, std::min(x0, w));
        x1 = std::max(0, std::min(x1, w));
        uint8_t* row = d.y + (size_t) y * d.rowY;
        if (x1 <= x0) continue;
        if (!baked.opaqueY[y]) mixRowY(tabY + (size_t) y * w * 2 + (size_t) x0 * 2, row + x0, x1 - x0);
        else memcpy(row + x0, baked.y + (size_t) y * w + x0, (size_t) (x1 - x0));
    }
    const Chroma dc = chromaOf(d.u, d.v, d.pixUV);
    for (int yc = 0; yc < h / 2; yc++) {
        int x0 = spansC[yc * 2], x1 = spansC[yc * 2 + 1];
        x0 = std::max(0, std::min(x0, wc));
        x1 = std::max(0, std::min(x1, wc));
        uint8_t* ur = d.u + (size_t) yc * d.rowUV;
        uint8_t* vr = d.v + (size_t) yc * d.rowUV;
        const int n = x1 - x0;
        if (n <= 0) continue;
        if (!baked.opaqueC[yc]) {
            mixRowC(tabC + ((size_t) yc * wc + x0) * 3, ur + (size_t) x0 * d.pixUV,
                    vr + (size_t) x0 * d.pixUV, d.pixUV, dc, n);
            continue;
        }
        // Baked chroma is NV12-ordered {U, V} pairs.
        const uint8_t* src = baked.c + (size_t) yc * w + (size_t) x0 * 2;
        if (dc == kNv12) memcpy(ur + (size_t) x0 * 2, src, (size_t) n * 2);
        else if (dc == kNv21) swapPairs(vr + (size_t) x0 * 2, src, n * 2);
        else copyChromaRow(src, src + 1, 2, kNv12, ur + (size_t) x0 * d.pixUV,
                           vr + (size_t) x0 * d.pixUV, d.pixUV, dc, n);
    }
    return 0;
}


// ---------------------------------------------------------------------------
// General remap: a transliteration of GpuMosaicRecorder's fragment shader for
// the 4-camera strip (2x2 grid and dashcam layout, lens-correction dewarp,
// windshield top band), sampled like GL_LINEAR + CLAMP_TO_EDGE.
// ---------------------------------------------------------------------------

struct RemapSpec {
    int outW;
    int outH;
    int layout;          // 0 = 2x2 grid, 1 = dashcam
    float off[4];        // strip x of {front, right, rear, left}, normalized
    float k1;
    float k2;
    float aspect;        // tile height / width
    int windshield;      // dashcam top band from the windshield frame
    float cropY;         // windshield vertical crop
    float split;         // dashcam top band height (0.70)
};

static const int kMaxRow = 4096;

// With lens correction disabled, X depends only on the column and Y only
// on the row. Keep the original float operation order and 8.8 rounding.
static bool isIdentityRemap(const RemapSpec& p) {
    // Outside plausible camera aspect ratios retain the original math.
    return p.k1 == 0.f && p.k2 == 0.f && p.aspect >= 0.0625f && p.aspect <= 16.f;
}

static void identityX(int n, float tx0, float dtx, float uScale, int32_t* lu) {
    for (int i = 0; i < n; i++) {
        const float ax = (tx0 + (float) i * dtx) * 2.f - 1.f;
        const float ux = fminf(fmaxf(ax * 0.5f + 0.5f, 0.f), 1.f);
        lu[i] = (int32_t) floorf((ux * uScale - 0.5f) * 256.f + 0.5f);
    }
}

static void identityY(int n, float ty, float aspect, float vSize, int32_t* lv) {
    const float ay = (ty * 2.f - 1.f) * aspect;
    const float yScale = 1.f / aspect;
    const float uy = fminf(fmaxf(ay * yScale * 0.5f + 0.5f, 0.f), 1.f);
    const float vt = fminf(fmaxf(uy * vSize - 0.5f, 0.f), vSize - 1.f);
    std::fill_n(lv, n, (int32_t) (vt * 256.f + 0.5f));
}

// Tile coords tx = tx0 + i * dtx at fixed ty -> rectifyTile() of the shader ->
// 8.8 fixed texel coords: lu is tile-local (add the strip offset), lv is
// clamped to the source height. k1 = k2 = 0 is the identity.
static void rectifyRow(const RemapSpec& p, int n, float tx0, float dtx, float ty,
                       float uScale, float vSize, int32_t* __restrict lu,
                       int32_t* __restrict lv) {
    if (isIdentityRemap(p)) {
        identityX(n, tx0, dtx, uScale, lu);
        identityY(n, ty, p.aspect, vSize, lv);
        return;
    }
    const float ay = (ty * 2.f - 1.f) * p.aspect;
    const float ay2 = ay * ay;
    const float a2 = p.aspect * p.aspect;
    const float zoom = 1.f + p.k1 * a2 + p.k2 * a2 * a2;
    const float yScale = zoom / p.aspect;
    const float vMax = vSize - 1.f;
    const float k1 = p.k1, k2 = p.k2;
    for (int i = 0; i < n; i++) {
        const float ax = (tx0 + (float) i * dtx) * 2.f - 1.f;
        const float r2 = ax * ax + ay2;
        const float inv = 1.f / (1.f + k1 * r2 + k2 * r2 * r2);
        const float ux = fminf(fmaxf(ax * inv * zoom * 0.5f + 0.5f, 0.f), 1.f);
        const float uy = fminf(fmaxf(ay * inv * yScale * 0.5f + 0.5f, 0.f), 1.f);
        lu[i] = (int32_t) floorf((ux * uScale - 0.5f) * 256.f + 0.5f);
        const float vt = fminf(fmaxf(uy * vSize - 0.5f, 0.f), vMax);
        lv[i] = (int32_t) (vt * 256.f + 0.5f);
    }
}

static inline int clampFx(int v, int maxFx) { return v < 0 ? 0 : (v > maxFx ? maxFx : v); }

// GL_LINEAR on one plane at 8.8 fixed texel coords (already clamped).
static inline uint8_t sample1(const uint8_t* base, size_t row, int pix, int uf, int vf,
                              int w, int h) {
    const int x0 = uf >> 8, y0 = vf >> 8, fx = uf & 255, fy = vf & 255;
    const int x1 = x0 + 1 < w ? x0 + 1 : x0;
    const int y1 = y0 + 1 < h ? y0 + 1 : y0;
    const uint8_t* r0 = base + (size_t) y0 * row;
    const uint8_t* r1 = base + (size_t) y1 * row;
    const int a = r0[(size_t) x0 * pix], b = r0[(size_t) x1 * pix];
    const int c = r1[(size_t) x0 * pix], d = r1[(size_t) x1 * pix];
    const int top = a * 256 + (b - a) * fx;
    const int bot = c * 256 + (d - c) * fx;
    return (uint8_t) ((top * 256 + (bot - top) * fy + 32768) >> 16);
}

struct RemapSource {
    Planes pl;
    int w;
    int h;
};

static inline uint16_t load16(const uint8_t* p) {
    uint16_t v;
    memcpy(&v, p, 2);
    return v;
}

static inline uint32_t load32(const uint8_t* p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return v;
}

static inline int lerp2(int a, int b, int c, int d, int fx, int fy) {
    const int top = a * 256 + (b - a) * fx;
    const int bot = c * 256 + (d - c) * fx;
    return (top * 256 + (bot - top) * fy + 32768) >> 16;
}

// Separable maps have one vertical coordinate for the whole row. Keep the
// same single-rounding bilinear math, but hoist the source row addresses.
struct FixedSampleRow {
    const uint8_t* a;
    const uint8_t* b;
    int width;
    int pix;
    int fy;

    FixedSampleRow(const uint8_t* base, size_t stride, int w, int h, int pixel, int vf)
        : a(base + (size_t) (vf >> 8) * stride),
          b((vf >> 8) < h - 1 ? a + stride : a), width(w), pix(pixel), fy(vf & 255) {}

    uint8_t sample(int uf) const {
        const int x = uf >> 8, fx = uf & 255;
        const size_t i = (size_t) x * pix;
        const size_t j = x < width - 1 ? i + pix : i;
        return (uint8_t) lerp2(a[i], a[j], b[i], b[j], fx, fy);
    }
};

// FixedY reads only lv[0]; the general sampler reads one coordinate per pixel.
// __restrict: byte stores could otherwise alias the coordinate rows and force reloads.
template<bool FixedY = false>
static void gatherY(const RemapSource& sr, int n, const int32_t* __restrict lu,
                    const int32_t* __restrict lv, int offFx, uint8_t* __restrict out) {
    const int w = sr.w, h = sr.h;
    const int uMax = (w - 1) * 256;
    const uint8_t* base = sr.pl.y;
    const size_t row = (size_t) sr.pl.rowY;
    int i = 0;
#ifdef OD_REMAP_NEON
    // 8 pixels on one source row within a 16-byte window: two loads + table
    // lookups; the blend is the same integer math as lerp2(), so bit-identical.
    const int32x4_t vOff = vdupq_n_s32(offFx), vZero = vdupq_n_s32(0), vMax = vdupq_n_s32(uMax);
    const int32x4_t v255 = vdupq_n_s32(255);
    const uint16x8_t v256 = vdupq_n_u16(256);
    const uint32x4_t vRound = vdupq_n_u32(32768);
    for (; i + 8 <= n; i += 8) {
        const int32x4_t u0 = vminq_s32(vmaxq_s32(vaddq_s32(vld1q_s32(lu + i), vOff), vZero), vMax);
        const int32x4_t u1 = vminq_s32(vmaxq_s32(vaddq_s32(vld1q_s32(lu + i + 4), vOff), vZero), vMax);
        const int32x4_t v0 = FixedY ? vdupq_n_s32(lv[0]) : vld1q_s32(lv + i);
        const int32x4_t v1 = FixedY ? v0 : vld1q_s32(lv + i + 4);
        const int32x4_t ya = vshrq_n_s32(v0, 8), yb = vshrq_n_s32(v1, 8);
        const int yMin = FixedY ? lv[0] >> 8 : vminvq_s32(vminq_s32(ya, yb));
        const int yMax = FixedY ? yMin : vmaxvq_s32(vmaxq_s32(ya, yb));
        const int32x4_t xa = vshrq_n_s32(u0, 8), xb = vshrq_n_s32(u1, 8);
        const int xMin = vminvq_s32(vminq_s32(xa, xb));
        const int xMax = vmaxvq_s32(vmaxq_s32(xa, xb));
        // Up to two source rows: lanes on yMin + 1 take the next row pair.
        if (yMax - yMin > 1 || yMax >= h - 1 || xMax - xMin > 14 || xMin + 16 > w) {
            for (int k = i; k < i + 8; k++) {
                out[k] = sample1(base, row, 1, clampFx(lu[k] + offFx, uMax), lv[FixedY ? 0 : k], w, h);
            }
            continue;
        }
        const uint8_t* r0 = base + (size_t) yMin * row + xMin;
        const uint8_t* r2 = !FixedY && yMin + 2 <= h - 1 ? r0 + 2 * row : r0 + row;  // unused if one row
        const uint8x16_t row0 = vld1q_u8(r0), row1 = vld1q_u8(r0 + row), row2 = vld1q_u8(r2);
        const int32x4_t xm = vdupq_n_s32(xMin);
        const uint16x8_t idx16 = vcombine_u16(vmovn_u32(vreinterpretq_u32_s32(vsubq_s32(xa, xm))),
                                              vmovn_u32(vreinterpretq_u32_s32(vsubq_s32(xb, xm))));
        const uint8x8_t ia = vmovn_u16(idx16), ib = vadd_u8(ia, vdup_n_u8(1));
        const int32x4_t yN = vdupq_n_s32(yMin + 1);
        const uint8x8_t next = FixedY ? vdup_n_u8(0) :
                vmovn_u16(vcombine_u16(vmovn_u32(vceqq_s32(ya, yN)), vmovn_u32(vceqq_s32(yb, yN))));
        const uint8x8_t a0 = vqtbl1_u8(row0, ia), b0 = vqtbl1_u8(row0, ib);
        const uint8x8_t a1 = vqtbl1_u8(row1, ia), b1 = vqtbl1_u8(row1, ib);
        const uint8x8_t a2 = vqtbl1_u8(row2, ia), b2 = vqtbl1_u8(row2, ib);
        const uint16x8_t a = vmovl_u8(vbsl_u8(next, a1, a0)), b = vmovl_u8(vbsl_u8(next, b1, b0));
        const uint16x8_t c = vmovl_u8(vbsl_u8(next, a2, a1)), d = vmovl_u8(vbsl_u8(next, b2, b1));
        const uint16x8_t fx = vcombine_u16(vmovn_u32(vreinterpretq_u32_s32(vandq_s32(u0, v255))),
                                           vmovn_u32(vreinterpretq_u32_s32(vandq_s32(u1, v255))));
        const uint16x8_t fy = vcombine_u16(vmovn_u32(vreinterpretq_u32_s32(vandq_s32(v0, v255))),
                                           vmovn_u32(vreinterpretq_u32_s32(vandq_s32(v1, v255))));
        const uint16x8_t ifx = vsubq_u16(v256, fx), ify = vsubq_u16(v256, fy);
        const uint16x8_t top = vmlaq_u16(vmulq_u16(a, ifx), b, fx);
        const uint16x8_t bot = vmlaq_u16(vmulq_u16(c, ifx), d, fx);
        uint32x4_t lo = vmlal_u16(vmull_u16(vget_low_u16(top), vget_low_u16(ify)), vget_low_u16(bot), vget_low_u16(fy));
        uint32x4_t hi = vmlal_high_u16(vmull_high_u16(top, ify), bot, fy);
        lo = vaddq_u32(lo, vRound);
        hi = vaddq_u32(hi, vRound);
        vst1_u8(out + i, vmovn_u16(vcombine_u16(vshrn_n_u32(lo, 16), vshrn_n_u32(hi, 16))));
    }
#endif
    if (FixedY) {
        const FixedSampleRow fixed(base, row, w, h, 1, lv[0]);
        for (; i < n; i++) out[i] = fixed.sample(clampFx(lu[i] + offFx, uMax));
        return;
    }
    for (; i < n; i++) {
        const int uf = clampFx(lu[i] + offFx, uMax);
        const int vf = lv[i];
        const int x0 = uf >> 8, y0 = vf >> 8;
        if (x0 < w - 1 && y0 < h - 1) {
            // Both neighbours of each row in one little-endian 16-bit load.
            const uint8_t* r0 = base + (size_t) y0 * row + x0;
            const uint32_t t = load16(r0), b = load16(r0 + row);
            out[i] = (uint8_t) lerp2((int) (t & 255), (int) (t >> 8), (int) (b & 255), (int) (b >> 8),
                                     uf & 255, vf & 255);
        } else {
            out[i] = sample1(base, row, 1, uf, vf, w, h);
        }
    }
}

template<bool FixedY = false>
static void gatherUV(const RemapSource& sr, int n, const int32_t* __restrict lu,
                     const int32_t* __restrict lv, int offFx, uint8_t* __restrict ou,
                     uint8_t* __restrict ov, int dPix) {
    const int cw = sr.w / 2, ch = sr.h / 2;
    const int uMax = (cw - 1) * 256;
    const size_t row = (size_t) sr.pl.rowUV;
    const int pix = sr.pl.pixUV;
    const Chroma order = chromaOf(sr.pl.u, sr.pl.v, pix);
    if (order == kStrided) {
        if (FixedY) {
            const FixedSampleRow u(sr.pl.u, row, cw, ch, pix, lv[0]);
            const FixedSampleRow v(sr.pl.v, row, cw, ch, pix, lv[0]);
            for (int i = 0; i < n; i++) {
                const int uf = clampFx(lu[i] + offFx, uMax);
                ou[(size_t) i * dPix] = u.sample(uf);
                ov[(size_t) i * dPix] = v.sample(uf);
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            const int uf = clampFx(lu[i] + offFx, uMax);
            ou[(size_t) i * dPix] = sample1(sr.pl.u, row, pix, uf, lv[i], cw, ch);
            ov[(size_t) i * dPix] = sample1(sr.pl.v, row, pix, uf, lv[i], cw, ch);
        }
        return;
    }
    // Interleaved chroma: one 32-bit load per row covers both samples' U and V.
    const uint8_t* base = order == kNv12 ? sr.pl.u : sr.pl.v;
    const int uShift = order == kNv12 ? 0 : 8;  // byte of U inside each pair
    const int vShift = 8 - uShift;
    int i = 0;
#ifdef OD_REMAP_NEON
    const int32x4_t vOff = vdupq_n_s32(offFx), vZero = vdupq_n_s32(0), vMax = vdupq_n_s32(uMax);
    const int32x4_t v255 = vdupq_n_s32(255);
    const uint16x8_t v256 = vdupq_n_u16(256);
    const uint32x4_t vRound = vdupq_n_u32(32768);
    const uint8_t uByte = (uint8_t) (uShift / 8), vByte = (uint8_t) (vShift / 8);
    const bool dstNv12 = dPix == 2 && ov == ou + 1;
    const bool dstNv21 = dPix == 2 && ou == ov + 1;
    const bool dstPlanar = dPix == 1;
    for (; i + 8 <= n; i += 8) {
        const int32x4_t u0 = vminq_s32(vmaxq_s32(vaddq_s32(vld1q_s32(lu + i), vOff), vZero), vMax);
        const int32x4_t u1 = vminq_s32(vmaxq_s32(vaddq_s32(vld1q_s32(lu + i + 4), vOff), vZero), vMax);
        const int32x4_t v0 = FixedY ? vdupq_n_s32(lv[0]) : vld1q_s32(lv + i);
        const int32x4_t v1 = FixedY ? v0 : vld1q_s32(lv + i + 4);
        const int32x4_t ya = vshrq_n_s32(v0, 8), yb = vshrq_n_s32(v1, 8);
        const int yMin = FixedY ? lv[0] >> 8 : vminvq_s32(vminq_s32(ya, yb));
        const int yMax = FixedY ? yMin : vmaxvq_s32(vmaxq_s32(ya, yb));
        const int32x4_t xa = vshrq_n_s32(u0, 8), xb = vshrq_n_s32(u1, 8);
        const int xMin = vminvq_s32(vminq_s32(xa, xb));
        const int xMax = vmaxvq_s32(vmaxq_s32(xa, xb));
        if (yMax - yMin > 1 || yMax >= ch - 1 || xMax - xMin > 14
                || xMin + 16 > cw || !(dstNv12 || dstNv21 || dstPlanar)) {
            for (int k = i; k < i + 8; k++) {
                const int uf = clampFx(lu[k] + offFx, uMax);
                ou[(size_t) k * dPix] = sample1(sr.pl.u, row, pix, uf, lv[FixedY ? 0 : k], cw, ch);
                ov[(size_t) k * dPix] = sample1(sr.pl.v, row, pix, uf, lv[FixedY ? 0 : k], cw, ch);
            }
            continue;
        }
        // 16 interleaved samples = 32 bytes per row.
        const uint8_t* r0 = base + (size_t) yMin * row + (size_t) xMin * 2;
        const uint8_t* r2 = !FixedY && yMin + 2 <= ch - 1 ? r0 + 2 * row : r0 + row;
        uint8x16x2_t t0, t1, t2;
        t0.val[0] = vld1q_u8(r0);
        t0.val[1] = vld1q_u8(r0 + 16);
        t1.val[0] = vld1q_u8(r0 + row);
        t1.val[1] = vld1q_u8(r0 + row + 16);
        t2.val[0] = vld1q_u8(r2);
        t2.val[1] = vld1q_u8(r2 + 16);
        const int32x4_t yN = vdupq_n_s32(yMin + 1);
        const uint8x8_t next = FixedY ? vdup_n_u8(0) :
                vmovn_u16(vcombine_u16(vmovn_u32(vceqq_s32(ya, yN)), vmovn_u32(vceqq_s32(yb, yN))));
        const int32x4_t xm = vdupq_n_s32(xMin);
        const uint16x8_t idx16 = vcombine_u16(vmovn_u32(vreinterpretq_u32_s32(vsubq_s32(xa, xm))),
                                              vmovn_u32(vreinterpretq_u32_s32(vsubq_s32(xb, xm))));
        const uint8x8_t pairA = vshl_n_u8(vmovn_u16(idx16), 1);   // byte of sample x0
        const uint8x8_t pairB = vadd_u8(pairA, vdup_n_u8(2));     // byte of sample x0 + 1
        const uint16x8_t fx = vcombine_u16(vmovn_u32(vreinterpretq_u32_s32(vandq_s32(u0, v255))),
                                           vmovn_u32(vreinterpretq_u32_s32(vandq_s32(u1, v255))));
        const uint16x8_t fy = vcombine_u16(vmovn_u32(vreinterpretq_u32_s32(vandq_s32(v0, v255))),
                                           vmovn_u32(vreinterpretq_u32_s32(vandq_s32(v1, v255))));
        const uint16x8_t ifx = vsubq_u16(v256, fx), ify = vsubq_u16(v256, fy);
        uint8x8_t res[2];
        for (int plane = 0; plane < 2; plane++) {
            const uint8x8_t off8 = vdup_n_u8(plane == 0 ? uByte : vByte);
            const uint8x8_t ia = vadd_u8(pairA, off8), ib = vadd_u8(pairB, off8);
            const uint8x8_t a0 = vqtbl2_u8(t0, ia), b0 = vqtbl2_u8(t0, ib);
            const uint8x8_t a1 = vqtbl2_u8(t1, ia), b1 = vqtbl2_u8(t1, ib);
            const uint8x8_t a2 = vqtbl2_u8(t2, ia), b2 = vqtbl2_u8(t2, ib);
            const uint16x8_t a = vmovl_u8(vbsl_u8(next, a1, a0)), b = vmovl_u8(vbsl_u8(next, b1, b0));
            const uint16x8_t c = vmovl_u8(vbsl_u8(next, a2, a1)), d = vmovl_u8(vbsl_u8(next, b2, b1));
            const uint16x8_t top = vmlaq_u16(vmulq_u16(a, ifx), b, fx);
            const uint16x8_t bot = vmlaq_u16(vmulq_u16(c, ifx), d, fx);
            uint32x4_t lo = vmlal_u16(vmull_u16(vget_low_u16(top), vget_low_u16(ify)), vget_low_u16(bot), vget_low_u16(fy));
            uint32x4_t hi = vmlal_high_u16(vmull_high_u16(top, ify), bot, fy);
            lo = vaddq_u32(lo, vRound);
            hi = vaddq_u32(hi, vRound);
            res[plane] = vmovn_u16(vcombine_u16(vshrn_n_u32(lo, 16), vshrn_n_u32(hi, 16)));
        }
        if (dstPlanar) {
            vst1_u8(ou + i, res[0]);
            vst1_u8(ov + i, res[1]);
        } else {
            uint8x8x2_t pair;
            pair.val[0] = dstNv12 ? res[0] : res[1];
            pair.val[1] = dstNv12 ? res[1] : res[0];
            vst2_u8((dstNv12 ? ou : ov) + (size_t) i * 2, pair);
        }
    }
#endif
    if (FixedY) {
        const FixedSampleRow u(sr.pl.u, row, cw, ch, pix, lv[0]);
        const FixedSampleRow v(sr.pl.v, row, cw, ch, pix, lv[0]);
        for (; i < n; i++) {
            const int uf = clampFx(lu[i] + offFx, uMax);
            ou[(size_t) i * dPix] = u.sample(uf);
            ov[(size_t) i * dPix] = v.sample(uf);
        }
        return;
    }
    for (; i < n; i++) {
        const int uf = clampFx(lu[i] + offFx, uMax);
        const int vf = lv[i];
        const int x0 = uf >> 8, y0 = vf >> 8;
        if (x0 < cw - 1 && y0 < ch - 1) {
            const uint8_t* r0 = base + (size_t) y0 * row + (size_t) x0 * 2;
            const uint32_t t = load32(r0), b = load32(r0 + row);
            const int fx = uf & 255, fy = vf & 255;
            ou[(size_t) i * dPix] = (uint8_t) lerp2((int) ((t >> uShift) & 255), (int) ((t >> (16 + uShift)) & 255),
                                                    (int) ((b >> uShift) & 255), (int) ((b >> (16 + uShift)) & 255), fx, fy);
            ov[(size_t) i * dPix] = (uint8_t) lerp2((int) ((t >> vShift) & 255), (int) ((t >> (16 + vShift)) & 255),
                                                    (int) ((b >> vShift) & 255), (int) ((b >> (16 + vShift)) & 255), fx, fy);
        } else {
            ou[(size_t) i * dPix] = sample1(sr.pl.u, row, pix, uf, vf, cw, ch);
            ov[(size_t) i * dPix] = sample1(sr.pl.v, row, pix, uf, vf, cw, ch);
        }
    }
}

// A separable remap uses the same horizontal coordinates on every row. Plan
// eight gathers at a time, once per column segment rather than per scanline.
struct FixedXBlock {
    int start;
    uint8_t left[8], right[8];
    uint16_t fx[8];
};

static void planFixedX(const int32_t* u, int n, int off, int width, FixedXBlock* blocks) {
    for (int i = 0; i + 8 <= n; i += 8) {
        FixedXBlock& block = blocks[i / 8];
        block.start = -1;
        if (width < 16) continue;
        int x[8], next[8], first = width - 16, last = 0;
        for (int k = 0; k < 8; ++k) {
            const int uf = clampFx(u[i + k] + off, (width - 1) * 256);
            x[k] = uf >> 8;
            next[k] = std::min(x[k] + 1, width - 1);
            first = std::min(first, x[k]);
            last = std::max(last, next[k]);
            block.fx[k] = (uint16_t) (uf & 255);
        }
        if (last - first >= 16) continue;
        block.start = first;
        for (int k = 0; k < 8; ++k) {
            block.left[k] = (uint8_t) (x[k] - first);
            block.right[k] = (uint8_t) (next[k] - first);
        }
    }
}

#ifdef OD_REMAP_NEON
static uint8x8_t blendFixed8(const FixedXBlock& block, uint8x16_t a, uint8x16_t b, int fy) {
    const uint8x8_t left = vld1_u8(block.left), right = vld1_u8(block.right);
    const uint16x8_t fx = vld1q_u16(block.fx);
    const uint16x8_t ifx = vsubq_u16(vdupq_n_u16(256), fx);
    const uint16x8_t top = vmlaq_u16(vmulq_u16(vmovl_u8(vqtbl1_u8(a, left)), ifx),
                                    vmovl_u8(vqtbl1_u8(a, right)), fx);
    if (fy == 0) return vrshrn_n_u16(top, 8);
    const uint16x8_t bot = vmlaq_u16(vmulq_u16(vmovl_u8(vqtbl1_u8(b, left)), ifx),
                                    vmovl_u8(vqtbl1_u8(b, right)), fx);
    const uint16x8_t wy = vdupq_n_u16((uint16_t) fy), iy = vdupq_n_u16((uint16_t) (256 - fy));
    const uint32x4_t lo = vmlal_u16(vmull_u16(vget_low_u16(top), vget_low_u16(iy)),
                                   vget_low_u16(bot), vget_low_u16(wy));
    const uint32x4_t hi = vmlal_high_u16(vmull_high_u16(top, iy), bot, wy);
    return vmovn_u16(vcombine_u16(vrshrn_n_u32(lo, 16), vrshrn_n_u32(hi, 16)));
}
#endif

static void gatherFixedPlane(const FixedSampleRow& row, int n, const int32_t* u, int off,
                             const FixedXBlock* blocks, uint8_t* out) {
    const int maxFx = (row.width - 1) * 256;
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        const FixedXBlock& block = blocks[i / 8];
        if (block.start < 0) {
            for (int k = 0; k < 8; ++k) out[i + k] = row.sample(clampFx(u[i + k] + off, maxFx));
            continue;
        }
        const uint8_t* a = row.a + block.start;
        const uint8_t* b = row.b + block.start;
#ifdef OD_REMAP_NEON
        const uint8x16_t av = vld1q_u8(a);
        const int fy = row.a == row.b ? 0 : row.fy;
        const uint8x16_t bv = fy == 0 ? av : vld1q_u8(b);
        vst1_u8(out + i, blendFixed8(block, av, bv, fy));
#else
        for (int k = 0; k < 8; ++k) {
            const int l = block.left[k], r = block.right[k];
            out[i + k] = (uint8_t) lerp2(a[l], a[r], b[l], b[r], block.fx[k], row.fy);
        }
#endif
    }
    for (; i < n; ++i) out[i] = row.sample(clampFx(u[i] + off, maxFx));
}

static void gatherFixedY(const RemapSource& sr, int n, const int32_t* u, int vf, int off,
                         const FixedXBlock* blocks, uint8_t* out) {
    const FixedSampleRow row(sr.pl.y, sr.pl.rowY, sr.w, sr.h, 1, vf);
    gatherFixedPlane(row, n, u, off, blocks, out);
}

static void gatherFixedUV(const RemapSource& sr, int n, const int32_t* u, int vf, int off,
                          const FixedXBlock* blocks, uint8_t* ou, uint8_t* ov, int dPix) {
    const Planes& s = sr.pl;
    const int cw = sr.w / 2, ch = sr.h / 2;
    if (s.pixUV == 1 && dPix == 1) {
        gatherFixedPlane(FixedSampleRow(s.u, s.rowUV, cw, ch, 1, vf), n, u, off, blocks, ou);
        gatherFixedPlane(FixedSampleRow(s.v, s.rowUV, cw, ch, 1, vf), n, u, off, blocks, ov);
        return;
    }
    const Chroma sc = chromaOf(s.u, s.v, s.pixUV), dc = chromaOf(ou, ov, dPix);
    if (sc == kStrided || (dc == kStrided && dPix != 1)) {
        gatherUV<true>(sr, n, u, &vf, off, ou, ov, dPix);
        return;
    }
    const FixedSampleRow ur(s.u, s.rowUV, cw, ch, s.pixUV, vf);
    const FixedSampleRow vr(s.v, s.rowUV, cw, ch, s.pixUV, vf);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        const FixedXBlock& block = blocks[i / 8];
        if (block.start < 0) {
            gatherUV<true>(sr, 8, u + i, &vf, off, ou + (size_t) i * dPix,
                           ov + (size_t) i * dPix, dPix);
            continue;
        }
        const size_t start = (size_t) block.start * 2;
#ifdef OD_REMAP_NEON
        const FixedSampleRow& base = sc == kNv12 ? ur : vr;
        const uint8x16x2_t a = vld2q_u8(base.a + start);
        const int fy = base.a == base.b ? 0 : base.fy;
        const uint8x16x2_t b = fy == 0 ? a : vld2q_u8(base.b + start);
        const int ui = sc == kNv12 ? 0 : 1;
        const uint8x8_t ru = blendFixed8(block, a.val[ui], b.val[ui], fy);
        const uint8x8_t rv = blendFixed8(block, a.val[1 - ui], b.val[1 - ui], fy);
        if (dPix == 1) {
            vst1_u8(ou + i, ru);
            vst1_u8(ov + i, rv);
        } else {
            uint8x8x2_t pair;
            pair.val[0] = dc == kNv12 ? ru : rv;
            pair.val[1] = dc == kNv12 ? rv : ru;
            vst2_u8((dc == kNv12 ? ou : ov) + (size_t) i * 2, pair);
        }
#else
        for (int k = 0; k < 8; ++k) {
            const size_t l = start + block.left[k] * 2, r = start + block.right[k] * 2;
            const size_t dst = (size_t) (i + k) * dPix;
            ou[dst] = (uint8_t) lerp2(ur.a[l], ur.a[r], ur.b[l], ur.b[r], block.fx[k], ur.fy);
            ov[dst] = (uint8_t) lerp2(vr.a[l], vr.a[r], vr.b[l], vr.b[r], block.fx[k], vr.fy);
        }
#endif
    }
    if (i < n) gatherUV<true>(sr, n - i, u + i, &vf, off,
                              ou + (size_t) i * dPix, ov + (size_t) i * dPix, dPix);
}

// Only bypass the general sampler when every horizontal coordinate is an
// in-bounds integer texel in a contiguous run. Check once per column plan,
// not once per output row; rounding and nonstandard offsets retain the fallback.
static int contiguousStart(const int32_t* u, int n, int off, int width) {
    if (n <= 0 || n > width) return -1;
    const int64_t first = (int64_t) u[0] + off;
    if (first < 0 || (first & 255) || first / 256 > width - n) return -1;
    for (int i = 1; i < n; i++) {
        if ((int64_t) u[i] + off != first + (int64_t) i * 256) return -1;
    }
    return (int) (first / 256);
}

static inline uint8_t verticalSample(uint8_t a, uint8_t b, int fy) {
    return (uint8_t) ((a * (256 - fy) + b * fy + 128) >> 8);
}

// With fx=0, lerp2 reduces exactly to one rounded vertical blend. No gather,
// coordinate loads or per-pixel address calculations are needed for packed rows.
static void verticalBytes(const uint8_t* a, const uint8_t* b, uint8_t* out,
                          int n, int fy, bool swap = false) {
    if (fy == 0 || a == b) {
        if (swap) swapPairs(out, a, n);
        else memcpy(out, a, (size_t) n);
        return;
    }
    int i = 0;
#ifdef OD_CPU_MOSAIC_NEON
    for (; i + 8 <= n; i += 8) {
        const uint16x8_t av = vmovl_u8(vld1_u8(a + i));
        const uint16x8_t bv = vmovl_u8(vld1_u8(b + i));
        const uint16x8_t sum = vmlaq_n_u16(vmulq_n_u16(av, (uint16_t) (256 - fy)),
                                           bv, (uint16_t) fy);
        const uint8x8_t blended = vrshrn_n_u16(sum, 8);
        vst1_u8(out + i, swap ? vrev16_u8(blended) : blended);
    }
#endif
    for (; i < n; i++) {
        const int j = swap ? (i ^ 1) : i;  // swap is only used for complete UV pairs
        out[i] = verticalSample(a[j], b[j], fy);
    }
}

static void verticalY(const RemapSource& sr, int x, int n, int vf, uint8_t* out) {
    const int y = vf >> 8;
    const uint8_t* a = sr.pl.y + (size_t) y * sr.pl.rowY + x;
    const uint8_t* b = y < sr.h - 1 ? a + sr.pl.rowY : a;
    verticalBytes(a, b, out, n, vf & 255);
}

static void verticalUV(const RemapSource& sr, int x, int n, int vf,
                       uint8_t* ou, uint8_t* ov, int dPix) {
    const Planes& s = sr.pl;
    const int y = vf >> 8, fy = vf & 255;
    const size_t start = (size_t) y * s.rowUV + (size_t) x * s.pixUV;
    const size_t next = y < sr.h / 2 - 1 ? (size_t) s.rowUV : 0;
    const uint8_t* au = s.u + start;
    const uint8_t* av = s.v + start;
    const Chroma sc = chromaOf(au, av, s.pixUV);
    const Chroma dc = chromaOf(ou, ov, dPix);
    if (sc != kStrided && dc != kStrided) {
        const uint8_t* a = sc == kNv12 ? au : av;
        verticalBytes(a, a + next, dc == kNv12 ? ou : ov, n * 2, fy, sc != dc);
    } else if (s.pixUV == 1 && dPix == 1) {
        verticalBytes(au, au + next, ou, n, fy);
        verticalBytes(av, av + next, ov, n, fy);
    } else if (fy == 0 || next == 0) {
        copyChromaRow(au, av, s.pixUV, sc, ou, ov, dPix, dc, n);
    } else {
        // Mixed or unusual strides: blend only actual U/V samples, not padding.
        for (int i = 0; i < n; i++) {
            const size_t si = (size_t) i * s.pixUV, di = (size_t) i * dPix;
            ou[di] = verticalSample(au[si], au[next + si], fy);
            ov[di] = verticalSample(av[si], av[next + si], fy);
        }
    }
}

// Linear (windshield) coords: u = (x0 + i) * du + u0 texels, fixed v.
static void linearX(int n, float u0, float du, int uSize, int32_t* lu) {
    const float uMax = (float) (uSize - 1);
    for (int i = 0; i < n; i++) {
        const float u = fminf(fmaxf(u0 + (float) i * du, 0.f), uMax);
        lu[i] = (int32_t) (u * 256.f + 0.5f);
    }
}

static void linearY(int n, float vTex, int vSize, int32_t* lv) {
    float vt = fminf(fmaxf(vTex, 0.f), (float) (vSize - 1));
    std::fill_n(lv, n, (int32_t) (vt * 256.f + 0.5f));
}

static inline int offsetFx(float off, int size) {
    return (int) floorf(off * (float) size * 256.f + 0.5f);
}

// The same tile geometry is used by all four cameras. Cache only coordinates,
// never camera or encoder buffers; the caller owns the plan until the pool joins.
struct GridRemapPlan {
    int outW = 0, outH = 0, sw = 0, sh = 0;
    float k1 = 0, k2 = 0, aspect = 0;
    bool identity = false, needsFill = false;
    int32_t columns[2][kMaxRow / 2];
    int offsets[2][4], starts[2][4];
    FixedXBlock blocks[2][4][kMaxRow / 16];
    std::unique_ptr<int32_t[]> map;

    void clear() {
        map.reset();
        needsFill = false;
        outW = 0;
    }

    void prepare(const RemapSpec& p, const RemapSource& sr) {
        const bool same = outW == p.outW && outH == p.outH && sw == sr.w && sh == sr.h
                && k1 == p.k1 && k2 == p.k2 && aspect == p.aspect;
        const int tw = p.outW / 2, th = p.outH / 2;
        if (!same) {
            clear();
            outW = p.outW; outH = p.outH; sw = sr.w; sh = sr.h;
            k1 = p.k1; k2 = p.k2; aspect = p.aspect;
            identity = isIdentityRemap(p);
            if (identity) {
                identityX(tw, 0.5f / (float) tw, 1.f / (float) tw,
                          0.25f * (float) sw, columns[0]);
                identityX(tw / 2, 1.f / (float) tw, 2.f / (float) tw,
                          0.25f * (float) (sw / 2), columns[1]);
            } else {
                // One tile (luma + chroma) suffices. Use the same 16 MiB
                // ceiling as the mutually exclusive dashcam cache. If the map
                // does not fit or allocation fails, rectify rows as before.
                constexpr size_t budget = 16 * 1024 * 1024;
                const uint64_t samples = (uint64_t) tw * th + (uint64_t) (tw / 2) * (th / 2);
                if (samples <= budget / (2 * sizeof(int32_t))) {
                    map.reset(new (std::nothrow) int32_t[(size_t) samples * 2]);
                }
                needsFill = map != nullptr;
            }
        }
        // Camera routing can change without changing tile geometry. Rebuild only
        // the affected horizontal plans; nonlinear maps use tile-local offsets.
        for (int div : {1, 2}) {
            const int plane = div - 1, n = tw / div, width = sw / div;
            for (int q = 0; q < 4; ++q) {
                const int off = offsetFx(p.off[q], width);
                if (same && offsets[plane][q] == off) continue;
                offsets[plane][q] = off;
                starts[plane][q] = identity ? contiguousStart(columns[plane], n, off, width) : -1;
                if (identity && starts[plane][q] < 0) {
                    planFixedX(columns[plane], n, off, width, blocks[plane][q]);
                }
            }
        }
    }

    // On a cold frame each band writes only its own rows; warm frames read them.
    int32_t* row(int div, int y) const {
        if (!map) return nullptr;
        const size_t tw = outW / 2, th = outH / 2;
        const size_t first = div == 1 ? 0 : tw * th * 2;
        return map.get() + first + (size_t) y * (tw / div) * 2;
    }
};

// 2x2 grid: one coordinate row per tile row serves all four quadrants.
static void gridRows(const RemapSpec& p, const RemapSource& sr, const Planes& d,
                     const GridRemapPlan& plan, int ty0, int ty1) {
    const int tw = p.outW / 2, th = p.outH / 2;
    int32_t lu[kMaxRow / 2], lv[kMaxRow / 2];
    for (int y = ty0; y < ty1; y++) {
        const float ty = ((float) y + 0.5f) / (float) th;
        int32_t* cached = plan.row(1, y);
        const int32_t* u = cached ? cached : lu;
        const int32_t* v = cached ? cached + tw : lv;
        if (plan.identity) {
            u = plan.columns[0];
            identityY(1, ty, p.aspect, (float) sr.h, lv);
        } else if (!cached || plan.needsFill) {
            rectifyRow(p, tw, 0.5f / (float) tw, 1.f / (float) tw, ty,
                       0.25f * (float) sr.w, (float) sr.h,
                       cached ? cached : lu, cached ? cached + tw : lv);
        }
        for (int q = 0; q < 4; q++) {
            uint8_t* out = d.y + (size_t) (y + (q >> 1) * th) * d.rowY + (size_t) (q & 1) * tw;
            const int start = plan.starts[0][q], off = plan.offsets[0][q];
            if (start >= 0) verticalY(sr, start, tw, v[0], out);
            else if (plan.identity) gatherFixedY(sr, tw, u, v[0], off, plan.blocks[0][q], out);
            else gatherY(sr, tw, u, v, off, out);
        }
        if (y & 1) continue;
        const int yc = y / 2;
        const int tcw = tw / 2, tch = th / 2;
        const float cty = (float) (2 * yc + 1) / (float) th;
        cached = plan.row(2, yc);
        u = cached ? cached : lu;
        v = cached ? cached + tcw : lv;
        if (plan.identity) {
            u = plan.columns[1];
            identityY(1, cty, p.aspect, (float) (sr.h / 2), lv);
        } else if (!cached || plan.needsFill) {
            rectifyRow(p, tcw, 1.f / (float) tw, 2.f / (float) tw, cty,
                       0.25f * (float) (sr.w / 2), (float) (sr.h / 2),
                       cached ? cached : lu, cached ? cached + tcw : lv);
        }
        for (int q = 0; q < 4; q++) {
            const size_t rowOff = (size_t) (yc + (q >> 1) * tch) * d.rowUV;
            const size_t colOff = (size_t) ((q & 1) * tcw) * d.pixUV;
            uint8_t* ou = d.u + rowOff + colOff;
            uint8_t* ov = d.v + rowOff + colOff;
            const int start = plan.starts[1][q], off = plan.offsets[1][q];
            if (start >= 0) verticalUV(sr, start, tcw, v[0], ou, ov, d.pixUV);
            else if (plan.identity) gatherFixedUV(sr, tcw, u, v[0], off, plan.blocks[1][q], ou, ov, d.pixUV);
            else gatherUV(sr, tcw, u, v, off, ou, ov, d.pixUV);
        }
    }
}

// Bottom-band cell bounds: cell c covers samples [b[c], b[c + 1]), the cell
// being floor(3 * vx) with vx at each sample's centre (same test as the shader).
struct CellBounds {
    int luma[4];
    int chroma[4];
};

static void cellBounds(int outW, CellBounds* cb) {
    for (int plane = 0; plane < 2; plane++) {
        const int n = plane ? outW / 2 : outW;
        int* b = plane ? cb->chroma : cb->luma;
        int c = 0;
        b[0] = 0;
        for (int i = 0; i < n; i++) {
            const float vx = plane ? (float) (2 * i + 1) / (float) outW
                                   : ((float) i + 0.5f) / (float) outW;
            int cell = (int) floorf(vx * 3.f);
            if (cell > 2) cell = 2;
            while (c < cell) b[++c] = i;
        }
        while (c < 3) b[++c] = n;
    }
}

// Horizontal sampling is independent of row for an identity strip remap
// and for the linear windshield band. Build once per frame, shared read-only
// by all bands. Bottom columns are concatenated in their original cell order.
struct DashcamColumns {
    int32_t topY[kMaxRow], topC[kMaxRow / 2];
    int32_t bottomY[kMaxRow], bottomC[kMaxRow / 2];
    bool topReady, bottomReady;
    int topStart[2], bottomStart[2][3];  // luma/chroma, then cell
    FixedXBlock topBlocks[2][kMaxRow / 8], bottomBlocks[2][kMaxRow / 8];
};

static void dashcamColumns(const RemapSpec& p, const RemapSource* src,
                           const CellBounds& cb, DashcamColumns& cols) {
    cols.bottomReady = isIdentityRemap(p);
    cols.topReady = cols.bottomReady || p.windshield;
    for (int div : {1, 2}) {
        const int n = p.outW / div;
        const float vx0 = (0.5f * (float) div) / (float) p.outW;
        const float dvx = (float) div / (float) p.outW;
        const int sw = src[0].w / div;
        int32_t* top = div == 1 ? cols.topY : cols.topC;
        int32_t* bottom = div == 1 ? cols.bottomY : cols.bottomC;
        if (p.windshield) {
            const int ww = src[1].w / div;
            linearX(n, vx0 * (float) ww - 0.5f, dvx * (float) ww, ww, top);
        } else if (cols.topReady) {
            identityX(n, vx0, dvx, 0.25f * (float) sw, top);
        }
        const int plane = div - 1;
        const int topWidth = p.windshield ? src[1].w / div : sw;
        const int topOff = p.windshield ? 0 : offsetFx(p.off[0], sw);
        cols.topStart[plane] = cols.topReady
                ? contiguousStart(top, n, topOff, topWidth) : -1;
        if (cols.topReady && cols.topStart[plane] < 0) {
            planFixedX(top, n, topOff, topWidth, cols.topBlocks[plane]);
        }
        std::fill_n(cols.bottomStart[plane], 3, -1);
        if (!cols.bottomReady) continue;
        const int* bounds = div == 1 ? cb.luma : cb.chroma;
        for (int c = 0; c < 3; c++) {
            const int a = bounds[c], b = bounds[c + 1];
            if (b <= a) continue;
            const float tx0 = (vx0 + (float) a * dvx) * 3.f - (float) c;
            identityX(b - a, tx0, dvx * 3.f, 0.25f * (float) sw, bottom + a);
            cols.bottomStart[plane][c] = contiguousStart(bottom + a, b - a,
                    offsetFx(p.off[3 - c], sw), sw);
            if (cols.bottomStart[plane][c] < 0) {
                planFixedX(bottom + a, b - a, offsetFx(p.off[3 - c], sw), sw,
                           cols.bottomBlocks[plane] + a / 8);
            }
        }
    }
}

// The CPU recording lane owns a bounded, geometry-only cache. Keep the
// directly sampled int32 rows when they fit; otherwise pack exact 20-bit
// coordinates (16 low bits + one shared high-nibble byte per sample).
// For larger frames, try a lossless block predictor to retain every row within
// the same budget. A row that cannot be represented stays on the original path.
// No frame pointers or pixels are retained. The lane's exit frees the cache.
struct DashcamRemapCache {
    struct Plane {
        int first = 0, last = 0, width = 0;
        size_t offset = 0;  // elements in the selected storage format

        uint64_t samples() const { return (uint64_t) (last - first) * width; }
    };
    std::unique_ptr<int32_t[]> data;
    std::unique_ptr<uint16_t[]> packed;

    // Store the exact fixed-point coordinates as a linear predictor plus signed
    // byte residuals. Each block is independent, including at camera seams.
    static constexpr int kBlock = 32;
    struct Block {
        int32_t u0, v0, du, dv;
        int8_t u[kBlock], v[kBlock];
    };
    struct CompactPlane {
        size_t blocksPerRow = 0, offset = 0, flagOffset = 0;
    };
    std::unique_ptr<Block[]> compact;
    std::unique_ptr<uint8_t[]> validRows;
    CompactPlane compactPlanes[2];
    Plane planes[2];
    int outW = 0, outH = 0, sw = 0, sh = 0, windshield = 0;
    float k1 = 0, k2 = 0, aspect = 0, split = 0;
    bool needsFill = false;

    void clear() {
        data.reset();
        packed.reset();
        compact.reset();
        validRows.reset();
        outW = 0;
        needsFill = false;
    }

    bool matches(const RemapSpec& p, const RemapSource& sr) const {
        return outW == p.outW && outH == p.outH && sw == sr.w && sh == sr.h
                && windshield == p.windshield && k1 == p.k1 && k2 == p.k2
                && aspect == p.aspect && split == p.split;
    }

    static float rowV(const RemapSpec& p, int y, int div) {
        return div == 2 ? (float) (2 * y + 1) / (float) p.outH
                        : ((float) y + 0.5f) / (float) p.outH;
    }

    uint64_t samples() const { return planes[0].samples() + planes[1].samples(); }

    void prepare(const RemapSpec& p, const RemapSource& sr, bool allowCompact = true) {
        if (p.k1 == 0.f && p.k2 == 0.f) {
            clear();
            return;
        }
        if (matches(p, sr)) return;
        clear();  // release old storage before allocating its replacement
        outW = p.outW; outH = p.outH; sw = sr.w; sh = sr.h;
        windshield = p.windshield; k1 = p.k1; k2 = p.k2;
        aspect = p.aspect; split = p.split;

        int bottom[2];
        for (int div : {1, 2}) {
            Plane& plane = planes[div - 1];
            plane.last = p.outH / div;
            plane.width = p.outW / div;
            int lo = 0, hi = plane.last;
            while (lo < hi) {
                const int mid = lo + (hi - lo) / 2;
                if (rowV(p, mid, div) < p.split) lo = mid + 1;
                else hi = mid;
            }
            bottom[div - 1] = lo;
            plane.first = p.windshield ? lo : 0;
        }
        constexpr size_t budget = 16 * 1024 * 1024;
        // U is tile-local [-128, sw/4*256-128]; V is [0, (sh-1)*256].
        // The packed format biases U by 128 and preserves all fractional bits.
        // remapGrid already bounds sw <= 8192; keep a raw fallback for taller sources.
        if (samples() > budget / 8 && sr.h <= 4096 && sr.w <= 8192) {
            // Try the full compact map only where the existing packed map
            // would drop rows. Keep the small/fully packed paths unchanged.
            if (allowCompact && samples() > budget / 5 && prepareCompact(budget)) return;
            // Retain complete luma/chroma row pairs up to the budget, preferring
            // the three-camera bottom band. A windshield never needs a table.
            if (samples() > budget / 5) {
                const int pairs = (int) (budget / ((size_t) p.outW * 25 / 2));
                const int first = std::max(0, p.outH - pairs * 2);
                planes[0].first = std::max(planes[0].first, first);
                planes[1].first = std::max(planes[1].first, first / 2);
            }
            const uint64_t count = samples();
            if (count > 0 && count <= budget / 5) {
                planes[0].offset = 0;
                // Every row width is even, so the high bytes leave the next row aligned.
                planes[1].offset = (size_t) planes[0].samples() * 5 / 2;
                packed.reset(new (std::nothrow) uint16_t[(size_t) count * 5 / 2]);
                if (packed) {
                    needsFill = true;
                    return;
                }
            }
        }
        // Preserve the original raw path for small geometries and allocation fallback.
        planes[0].first = p.windshield ? bottom[0] : 0;
        planes[1].first = p.windshield ? bottom[1] : 0;
        if (samples() > budget / 8) {
            planes[0].first = bottom[0];
            planes[1].first = bottom[1];
        }
        const uint64_t count = samples();
        if (count == 0 || count > budget / 8) return;
        planes[0].offset = 0;
        planes[1].offset = (size_t) planes[0].samples() * 2;
        data.reset(new (std::nothrow) int32_t[(size_t) count * 2]);
        needsFill = data != nullptr;
    }

    bool prepareCompact(size_t budget) {
        size_t blocks = 0, rows = 0;
        for (int i = 0; i < 2; ++i) {
            const Plane& p = planes[i];
            CompactPlane& c = compactPlanes[i];
            // Splitting at two cell boundaries can add at most two blocks.
            c.blocksPerRow = (p.width + kBlock - 1) / kBlock + 2;
            c.offset = blocks;
            c.flagOffset = rows;
            const size_t height = p.last - p.first;
            if (height > (budget / sizeof(Block) - blocks) / c.blocksPerRow) return false;
            blocks += height * c.blocksPerRow;
            rows += height;
        }
        if (!blocks || rows > budget - blocks * sizeof(Block)) return false;
        compact.reset(new (std::nothrow) Block[blocks]);
        if (!compact) return false;
        validRows.reset(new (std::nothrow) uint8_t[rows]());
        if (!validRows) {
            compact.reset();
            return false;
        }
        needsFill = true;
        return true;
    }

    void finishFrame(const RemapSpec& p, const RemapSource& sr) {
        if (compact && needsFill) {
            // Very strong distortion can defeat the predictor. Keep the old
            // packed path if the compact map does not cover substantially
            // more samples; do not retry until the geometry changes.
            constexpr size_t budget = 16 * 1024 * 1024;
            const int pairs = (int) (budget / ((size_t) p.outW * 25 / 2));
            const int first = std::max(0, p.outH - pairs * 2);
            uint64_t validSamples = 0, packedSamples = 0;
            for (int i = 0; i < 2; ++i) {
                const Plane& plane = planes[i];
                const CompactPlane& c = compactPlanes[i];
                for (int y = plane.first; y < plane.last; ++y) {
                    if (validRows[c.flagOffset + y - plane.first]) validSamples += plane.width;
                }
                const int start = std::max(plane.first, first / (i + 1));
                packedSamples += (uint64_t) (plane.last - start) * plane.width;
            }
            if (validSamples * 4 < packedSamples * 5) {
                clear();
                prepare(p, sr, false);
                return; // fill the packed map on the next frame
            }
        }
        needsFill = false;
    }

    // Bounds also protect the integer predictor from unexpected coordinates.
    static bool encodeBlock(Block& b, int n, const int32_t* u, const int32_t* v) {
        const int last = n - 1;
        if (u[0] < -128 || u[0] > 524160 || u[last] < -128 || u[last] > 524160
                || v[0] < 0 || v[0] > 1048320 || v[last] < 0 || v[last] > 1048320) return false;
        b.u0 = u[0];
        b.v0 = v[0];
        b.du = last ? (u[last] - b.u0) / last : 0;
        b.dv = last ? (v[last] - b.v0) / last : 0;
        for (int i = 0; i < n; ++i) {
            const int64_t ru = (int64_t) u[i] - (b.u0 + i * b.du);
            const int64_t rv = (int64_t) v[i] - (b.v0 + i * b.dv);
            if (ru < -128 || ru > 127 || rv < -128 || rv > 127) return false;
            b.u[i] = (int8_t) ru;
            b.v[i] = (int8_t) rv;
        }
        return true;
    }

    static void decodeBlock(const Block& b, int n, int32_t* u, int32_t* v) {
        for (int i = 0; i < n; ++i) {
            u[i] = b.u0 + i * b.du + b.u[i];
            v[i] = b.v0 + i * b.dv + b.v[i];
        }
    }

    // Each worker owns a complete row. A validity byte is published only
    // after all blocks encode successfully; failed rows are recomputed.
    bool compactRow(int y, int div, const int* bounds, int segments,
                    int32_t* u, int32_t* v) const {
        const Plane& p = planes[div - 1];
        if (!compact || y < p.first || y >= p.last) return false;
        const CompactPlane& c = compactPlanes[div - 1];
        const size_t rowIndex = (size_t) (y - p.first);
        uint8_t& valid = validRows[c.flagOffset + rowIndex];
        if (!needsFill && !valid) return false;
        Block* block = compact.get() + c.offset + rowIndex * c.blocksPerRow;
        for (int segment = 0; segment < segments; ++segment) {
            for (int x = bounds[segment]; x < bounds[segment + 1]; x += kBlock, ++block) {
                const int n = std::min(kBlock, bounds[segment + 1] - x);
                if (needsFill) {
                    if (!encodeBlock(*block, n, u + x, v + x)) return false;
                } else {
                    decodeBlock(*block, n, u + x, v + x);
                }
            }
        }
        if (needsFill) valid = 1;
        return true;
    }

    int32_t* row(int y, int div) const {
        const Plane& plane = planes[div - 1];
        if (!data || y < plane.first || y >= plane.last) return nullptr;
        return data.get() + plane.offset + (size_t) (y - plane.first) * plane.width * 2;
    }

    uint16_t* packedRow(int y, int div) const {
        const Plane& plane = planes[div - 1];
        if (!packed || y < plane.first || y >= plane.last) return nullptr;
        return packed.get() + plane.offset + (size_t) (y - plane.first) * plane.width * 5 / 2;
    }

    static void packRow(uint16_t* __restrict dst, int n, const int32_t* __restrict u,
                        const int32_t* __restrict v) {
        uint8_t* high = reinterpret_cast<uint8_t*>(dst + 2 * n);
        for (int i = 0; i < n; ++i) {
            const uint32_t x = (uint32_t) (u[i] + 128), y = (uint32_t) v[i];
            dst[i] = (uint16_t) x;
            dst[n + i] = (uint16_t) y;
            high[i] = (uint8_t) ((x >> 16) | ((y >> 16) << 4));
        }
    }

    static void unpackRow(const uint16_t* __restrict src, int n, int32_t* __restrict u,
                          int32_t* __restrict v) {
        const uint8_t* high = reinterpret_cast<const uint8_t*>(src + 2 * n);
        for (int i = 0; i < n; ++i) {
            u[i] = (int32_t) (src[i] | ((high[i] & 15) << 16)) - 128;
            v[i] = src[n + i] | ((high[i] >> 4) << 16);
        }
    }
};

// Dashcam: 360 front (or windshield) on top, left / rear / right below.
static void dashcamRow(const RemapSpec& p, const RemapSource* src, const Planes& d,
                       const CellBounds& cb, const DashcamColumns& cols,
                       const DashcamRemapCache& cache, int y, bool chroma) {
    int32_t lu[kMaxRow], lv[kMaxRow];
    const int div = chroma ? 2 : 1;
    const int n = p.outW / div;
    int32_t* cached = cache.row(y, div);
    uint16_t* packed = cache.packedRow(y, div);
    int32_t* rowU = cached ? cached : lu;
    int32_t* rowV = cached ? cached + n : lv;
    const float vy = DashcamRemapCache::rowV(p, y, div);
    const int topBounds[2] = {0, n};
    const bool top = vy < p.split;
    const int* bounds = top ? topBounds : (chroma ? cb.chroma : cb.luma);
    const int segments = top ? 1 : 3;
    const bool warm = !cache.needsFill && ((cached || packed)
            || cache.compactRow(y, div, bounds, segments, lu, lv));
    if (packed && warm) cache.unpackRow(packed, n, lu, lv);
    // Output pixel i sits at vx = (i * div + 0.5 * div) / outW.
    const float vx0 = (0.5f * (float) div) / (float) p.outW;
    const float dvx = (float) div / (float) p.outW;
    uint8_t* oy = chroma ? nullptr : d.y + (size_t) y * d.rowY;
    uint8_t* ou = chroma ? d.u + (size_t) y * d.rowUV : nullptr;
    uint8_t* ov = chroma ? d.v + (size_t) y * d.rowUV : nullptr;
    const RemapSource& strip = src[0];
    const int sw = strip.w / div, sh = strip.h / div;
    if (vy < p.split) {
        const float ly = vy / p.split;
        if (p.windshield) {
            const RemapSource& ws = src[1];
            const int wh = ws.h / div;
            const float t = p.cropY + ly * (1.f - p.cropY * 2.f);
            const int start = cols.topStart[div - 1];
            linearY(1, t * (float) wh - 0.5f, wh, lv);
            const int32_t* u = chroma ? cols.topC : cols.topY;
            if (start >= 0) {
                if (chroma) verticalUV(ws, start, n, lv[0], ou, ov, d.pixUV);
                else verticalY(ws, start, n, lv[0], oy);
            } else if (chroma) gatherFixedUV(ws, n, u, lv[0], 0, cols.topBlocks[div - 1], ou, ov, d.pixUV);
            else gatherFixedY(ws, n, u, lv[0], 0, cols.topBlocks[div - 1], oy);
            return;
        }
        const int32_t* u = lu;
        const int32_t* v = lv;
        const int start = cols.topStart[div - 1];
        if (cols.topReady) {
            u = chroma ? cols.topC : cols.topY;
            identityY(1, ly, p.aspect, (float) sh, lv);
        } else {
            if (!warm) rectifyRow(p, n, vx0, dvx, ly, 0.25f * (float) sw,
                                  (float) sh, rowU, rowV);
            if (packed && !warm) cache.packRow(packed, n, rowU, rowV);
            if (cache.needsFill && cache.compact) cache.compactRow(y, div, bounds, segments, lu, lv);
            u = rowU;
            v = rowV;
        }
        const int off = offsetFx(p.off[0], sw);
        if (start >= 0) {
            if (chroma) verticalUV(strip, start, n, lv[0], ou, ov, d.pixUV);
            else verticalY(strip, start, n, lv[0], oy);
        } else if (cols.topReady) {
            if (chroma) gatherFixedUV(strip, n, u, lv[0], off, cols.topBlocks[div - 1], ou, ov, d.pixUV);
            else gatherFixedY(strip, n, u, lv[0], off, cols.topBlocks[div - 1], oy);
        } else if (chroma) gatherUV(strip, n, u, v, off, ou, ov, d.pixUV);
        else gatherY(strip, n, u, v, off, oy);
        return;
    }
    const float by = (vy - p.split) / (1.f - p.split);
    const float cellOff[3] = {p.off[3], p.off[2], p.off[1]};  // left, rear, right
    for (int c = 0; c < 3; c++) {
        const int a = bounds[c], b = bounds[c + 1];
        if (b <= a) continue;
        const float tx0 = (vx0 + (float) a * dvx) * 3.f - (float) c;
        const int32_t* u = lu;
        const int32_t* v = lv;
        const int start = cols.bottomStart[div - 1][c];
        if (cols.bottomReady) {
            u = (chroma ? cols.bottomC : cols.bottomY) + a;
            identityY(1, by, p.aspect, (float) sh, lv);
        } else {
            if (!warm) rectifyRow(p, b - a, tx0, dvx * 3.f, by,
                                  0.25f * (float) sw, (float) sh, rowU + a, rowV + a);
            u = rowU + a;
            v = rowV + a;
        }
        const int off = offsetFx(cellOff[c], sw);
        if (start >= 0) {
            if (chroma) verticalUV(strip, start, b - a, lv[0],
                    ou + (size_t) a * d.pixUV, ov + (size_t) a * d.pixUV, d.pixUV);
            else verticalY(strip, start, b - a, lv[0], oy + a);
        } else if (cols.bottomReady) {
            const FixedXBlock* blocks = cols.bottomBlocks[div - 1] + a / 8;
            if (chroma) gatherFixedUV(strip, b - a, u, lv[0], off, blocks,
                    ou + (size_t) a * d.pixUV, ov + (size_t) a * d.pixUV, d.pixUV);
            else gatherFixedY(strip, b - a, u, lv[0], off, blocks, oy + a);
        } else if (chroma) gatherUV(strip, b - a, u, v, off, ou + (size_t) a * d.pixUV, ov + (size_t) a * d.pixUV, d.pixUV);
        else gatherY(strip, b - a, u, v, off, oy + a);
    }
    if (packed && !warm) cache.packRow(packed, n, rowU, rowV);
    if (cache.needsFill && cache.compact) cache.compactRow(y, div, bounds, segments, lu, lv);
}

// Small persistent pool; the caller also works. Helpers prefer the slowest
// CPU cluster so the UI's big cores stay free.
class Pool {
public:
    static Pool& get() {
        static Pool* pool = new Pool();
        return *pool;
    }

    typedef void (*JobFn)(void* ctx, int job);

    // Runs fn(ctx, 0 .. jobs-1) across the helpers and the caller; returns when all are done.
    void run(int jobs, JobFn fn, void* ctx) {
        std::lock_guard<std::mutex> serial(runM_);  // one batch at a time
        {
            std::lock_guard<std::mutex> lock(m_);
            fn_ = fn;
            ctx_ = ctx;
            jobs_ = jobs;
            next_ = 0;
            remaining_ = jobs;
            gen_++;
        }
        cv_.notify_all();
        work();
        std::unique_lock<std::mutex> lock(m_);
        done_.wait(lock, [this] { return remaining_ == 0; });
        fn_ = nullptr;
        ctx_ = nullptr;
    }

private:
    Pool() {
        int helpers = (int) std::thread::hardware_concurrency() - 1;
        int little[64];
        int nLittle = slowCluster(little, 64);
        if (nLittle > 0) helpers = nLittle;
        if (helpers > 4) helpers = 4;
        if (helpers < 0) helpers = 0;
        for (int i = 0; i < helpers; i++) {
            threads_.emplace_back([this, little, nLittle] {
                pin(little, nLittle);
                loop();
            });
        }
    }

    static int slowCluster(int* cpus, int cap) {
#if defined(__ANDROID__) || defined(__linux__)
        long freq[64];
        int n = 0;
        for (int c = 0; c < 64 && c < cap; c++) {
            char path[96];
            snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", c);
            FILE* f = fopen(path, "r");
            if (!f) break;
            long v = 0;
            if (fscanf(f, "%ld", &v) != 1) v = 0;
            fclose(f);
            freq[n++] = v;
        }
        if (n < 2) return 0;
        long lo = freq[0], hi = freq[0];
        for (int i = 1; i < n; i++) {
            if (freq[i] < lo) lo = freq[i];
            if (freq[i] > hi) hi = freq[i];
        }
        if (lo <= 0 || lo == hi) return 0;
        int k = 0;
        for (int i = 0; i < n; i++) if (freq[i] == lo) cpus[k++] = i;
        return k;
#else
        (void) cpus;
        (void) cap;
        return 0;
#endif
    }

    static void pin(const int* cpus, int n) {
#if defined(__ANDROID__) || defined(__linux__)
        if (n <= 0) return;
        cpu_set_t set;
        CPU_ZERO(&set);
        for (int i = 0; i < n; i++) CPU_SET(cpus[i], &set);
        sched_setaffinity(0, sizeof(set), &set);  // best effort
#else
        (void) cpus;
        (void) n;
#endif
    }

    void loop() {
        uint64_t seen = 0;
        for (;;) {
            {
                std::unique_lock<std::mutex> lock(m_);
                cv_.wait(lock, [this, seen] { return gen_ != seen; });
                seen = gen_;
            }
            work();
        }
    }

    void work() {
        for (;;) {
            int job;
            JobFn fn;
            void* ctx;
            {
                std::lock_guard<std::mutex> lock(m_);
                if (!fn_ || next_ >= jobs_) return;
                job = next_++;
                fn = fn_;
                ctx = ctx_;
            }
            fn(ctx, job);
            std::lock_guard<std::mutex> lock(m_);
            if (--remaining_ == 0) done_.notify_all();
        }
    }

    std::mutex runM_;
    std::mutex m_;
    std::condition_variable cv_;
    std::condition_variable done_;
    JobFn fn_ = nullptr;
    void* ctx_ = nullptr;
    int jobs_ = 0;
    int next_ = 0;
    int remaining_ = 0;
    uint64_t gen_ = 0;
    std::vector<std::thread> threads_;
};

static bool planesFit(const Planes& pl, int w, int h) {
    if (!pl.y || !pl.u || !pl.v || w < 2 || h < 2 || (w & 1) || (h & 1)) return false;
    if (pl.rowY < w || pl.pixUV < 1 || pl.rowUV < (w / 2) * pl.pixUV) return false;
    return fits(pl.capY, h, pl.rowY, w, 1)
            && fits(pl.capU, h / 2, pl.rowUV, w / 2, pl.pixUV)
            && fits(pl.capV, h / 2, pl.rowUV, w / 2, pl.pixUV);
}

struct BandJob {
    const RemapSpec* p;
    const RemapSource* src;
    const Planes* d;
    int rows;
    int per;
    CellBounds cb;
    const DashcamColumns* columns;
    const DashcamRemapCache* cache;
    const GridRemapPlan* gridPlan;
};

static void gridBand(void* ctx, int b) {
    const BandJob& j = *(const BandJob*) ctx;
    const int y0 = b * j.per;
    const int y1 = y0 + j.per < j.rows ? y0 + j.per : j.rows;
    if (y0 < y1) gridRows(*j.p, j.src[0], *j.d, *j.gridPlan, y0, y1);
}

static void dashcamBand(void* ctx, int b) {
    const BandJob& j = *(const BandJob*) ctx;
    const int c0 = b * j.per;
    const int c1 = c0 + j.per < j.rows ? c0 + j.per : j.rows;
    for (int yc = c0; yc < c1; yc++) {
        dashcamRow(*j.p, j.src, *j.d, j.cb, *j.columns, *j.cache, yc * 2, false);
        dashcamRow(*j.p, j.src, *j.d, j.cb, *j.columns, *j.cache, yc * 2 + 1, false);
        dashcamRow(*j.p, j.src, *j.d, j.cb, *j.columns, *j.cache, yc, true);
    }
}

// 0 = done; negative = rejected (nothing written).
int remapGrid(const RemapSpec& p, const RemapSource& strip, const RemapSource* windshield,
              const Planes& d, int bands) {
    if (p.outW < 4 || p.outH < 4 || (p.outW & 3) || (p.outH & 3)) return -50;
    if (p.outW > kMaxRow || strip.w / 2 > kMaxRow) return -50;
    if (!(p.aspect > 0.f) || p.k1 < 0.f || p.k2 < 0.f) return -51;
    if (p.layout != 0 && p.layout != 1) return -52;
    if (!(p.split > 0.f && p.split < 1.f)) return -52;
    if (!planesFit(strip.pl, strip.w, strip.h)) return -53;
    if (p.layout == 1 && p.windshield
            && (!windshield || !planesFit(windshield->pl, windshield->w, windshield->h))) return -54;
    if (!planesFit(d, p.outW, p.outH)) return -55;
    RemapSource src[2] = {strip, strip};
    if (p.layout == 1 && p.windshield) src[1] = *windshield;
    if (bands < 1) bands = 1;
    thread_local DashcamRemapCache cache;
    thread_local GridRemapPlan gridPlan;
    BandJob job;
    job.p = &p;
    job.src = src;
    job.d = &d;
    if (p.layout == 0) {
        cache.clear();
        gridPlan.prepare(p, strip);
        job.gridPlan = &gridPlan;
        // Bands of tile rows, even-aligned so each owns its chroma rows.
        const int th = p.outH / 2;
        job.rows = th;
        job.per = (((th + bands - 1) / bands) + 1) & ~1;
        Pool::get().run(bands, gridBand, &job);
        gridPlan.needsFill = false;
    } else {
        gridPlan.clear();
        const int ch = p.outH / 2;
        job.rows = ch;
        job.per = (ch + bands - 1) / bands;  // chroma rows per band
        cellBounds(p.outW, &job.cb);
        // Worker bands borrow this bounded geometry scratch until Pool::run returns.
        thread_local DashcamColumns columns;
        dashcamColumns(p, src, job.cb, columns);
        job.columns = &columns;
        cache.prepare(p, strip);
        job.cache = &cache;
        Pool::get().run(bands, dashcamBand, &job);
        cache.finishFrame(p, strip);
    }
#ifdef OD_OBSERVE_CPU_MOSAIC
    observeMosaic(p.layout == 0 ? MosaicRoute::RemapGrid : MosaicRoute::RemapDashcam,
                  strip.pl, strip.w, strip.h, d, p.outW, p.outH, 0, 0, 0, 0,
                  p.layout == 1 && p.windshield);
#endif
    return 0;
}

}  // namespace odcpu

namespace {

bool planesFrom(JNIEnv* env, jobject y, jobject u, jobject v, jint rowY, jint rowUV, jint pixUV,
                odcpu::Planes* out) {
    if (!y || !u || !v) return false;
    out->y = (uint8_t*) env->GetDirectBufferAddress(y);
    out->u = (uint8_t*) env->GetDirectBufferAddress(u);
    out->v = (uint8_t*) env->GetDirectBufferAddress(v);
    const jlong cy = env->GetDirectBufferCapacity(y);
    const jlong cu = env->GetDirectBufferCapacity(u);
    const jlong cv = env->GetDirectBufferCapacity(v);
    if (!out->y || !out->u || !out->v || cy <= 0 || cu <= 0 || cv <= 0) return false;
    out->capY = (size_t) cy;
    out->capU = (size_t) cu;
    out->capV = (size_t) cv;
    out->rowY = rowY;
    out->rowUV = rowUV;
    out->pixUV = pixUV;
    return true;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_overdrive_app_surveillance_CpuMosaicCompositor_nativeVersion(JNIEnv*, jclass) {
    return 1;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_overdrive_app_surveillance_CpuMosaicCompositor_nativeCompose(
        JNIEnv* env, jclass,
        jobject sy, jobject su, jobject sv, jint sRowY, jint sRowUV, jint sPixUV,
        jint srcW, jint srcH,
        jobject dy, jobject du, jobject dv, jint dRowY, jint dRowUV, jint dPixUV,
        jint dstW, jint dstH,
        jint x0, jint x1, jint x2, jint x3, jint camW, jint camH, jobject overlay) {
    odcpu::Planes s, d;
    if (!planesFrom(env, sy, su, sv, sRowY, sRowUV, sPixUV, &s)) return -1;
    if (!planesFrom(env, dy, du, dv, dRowY, dRowUV, dPixUV, &d)) return -2;
    const int xs[4] = {x0, x1, x2, x3};
    const int64_t t0 = odcpu::nowNs();
    // Rows the overlay blend that follows will overwrite whole are not copied.
    int skipY = 0, skipC = 0;
    if (overlay) {
        const uint8_t* t = (const uint8_t*) env->GetDirectBufferAddress(overlay);
        const jlong cap = env->GetDirectBufferCapacity(overlay);
        if (t && cap > 0) {
            odcpu::overlayCoveredTop(t, (size_t) cap, d, dstW, dstH, 2 * camW, &skipY, &skipC);
        }
    }
    const int rc = odcpu::composeGrid(s, srcW, srcH, d, dstW, dstH, xs, camW, camH, skipY, skipC);
    if (rc != 0) return rc;
    return (jlong) (odcpu::nowNs() - t0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_overdrive_app_surveillance_CpuMosaicCompositor_nativeOverlayBytes(
        JNIEnv*, jclass, jint w, jint h) {
    return (jint) odcpu::overlayBytes(w, h);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_overdrive_app_surveillance_CpuMosaicCompositor_nativePrepareOverlay(
        JNIEnv* env, jclass, jobject rgba, jint bw, jint bh, jint rowBytes,
        jobject table, jint w, jint h) {
    if (!rgba || !table) return JNI_FALSE;
    const uint8_t* src = (const uint8_t*) env->GetDirectBufferAddress(rgba);
    uint8_t* out = (uint8_t*) env->GetDirectBufferAddress(table);
    const jlong srcCap = env->GetDirectBufferCapacity(rgba);
    const jlong outCap = env->GetDirectBufferCapacity(table);
    if (!src || !out || srcCap <= 0 || outCap <= 0) return JNI_FALSE;
    return odcpu::prepareOverlay(src, (size_t) srcCap, bw, bh, rowBytes, out, (size_t) outCap, w, h)
            ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_overdrive_app_surveillance_CpuMosaicCompositor_nativeUpdateOverlay(
        JNIEnv* env, jclass, jobject previous, jobject rgba, jint bw, jint bh, jint rowBytes,
        jboolean opaque, jobject table, jint w, jint h) {
    if (!previous || !rgba || !table) return -1;
    const uint8_t* was = (const uint8_t*) env->GetDirectBufferAddress(previous);
    uint8_t* now = (uint8_t*) env->GetDirectBufferAddress(rgba);
    uint8_t* out = (uint8_t*) env->GetDirectBufferAddress(table);
    const jlong wasCap = env->GetDirectBufferCapacity(previous);
    const jlong nowCap = env->GetDirectBufferCapacity(rgba);
    const jlong outCap = env->GetDirectBufferCapacity(table);
    if (!was || !now || !out || was == now || wasCap <= 0 || nowCap <= 0 || outCap <= 0) return -1;
    if (opaque == JNI_TRUE && !odcpu::forceOpaque(now, (size_t) nowCap, bw, bh, rowBytes)) return -1;
    return odcpu::updateOverlay(was, (size_t) wasCap, now, (size_t) nowCap, bw, bh, rowBytes,
                                out, (size_t) outCap, w, h);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_overdrive_app_surveillance_CpuMosaicCompositor_nativeBlendOverlay(
        JNIEnv* env, jclass, jobject table,
        jobject dy, jobject du, jobject dv, jint dRowY, jint dRowUV, jint dPixUV,
        jint dstW, jint dstH) {
    if (!table) return -40;
    const uint8_t* t = (const uint8_t*) env->GetDirectBufferAddress(table);
    const jlong cap = env->GetDirectBufferCapacity(table);
    if (!t || cap <= 0) return -41;
    odcpu::Planes d;
    if (!planesFrom(env, dy, du, dv, dRowY, dRowUV, dPixUV, &d)) return -42;
    return odcpu::blendOverlay(t, (size_t) cap, d, dstW, dstH);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_overdrive_app_surveillance_CpuMosaicCompositor_nativeRemap(
        JNIEnv* env, jclass,
        jobject sy, jobject su, jobject sv, jint sRowY, jint sRowUV, jint sPixUV,
        jint srcW, jint srcH,
        jobject wy, jobject wu, jobject wv, jint wRowY, jint wRowUV, jint wPixUV,
        jint wsW, jint wsH,
        jobject dy, jobject du, jobject dv, jint dRowY, jint dRowUV, jint dPixUV,
        jint dstW, jint dstH,
        jfloat offFront, jfloat offRight, jfloat offRear, jfloat offLeft,
        jfloat k1, jfloat k2, jfloat aspect, jint layout, jboolean windshield,
        jfloat cropY, jfloat split) {
    odcpu::RemapSource strip, ws;
    odcpu::Planes d;
    if (!planesFrom(env, sy, su, sv, sRowY, sRowUV, sPixUV, &strip.pl)) return -1;
    if (!planesFrom(env, dy, du, dv, dRowY, dRowUV, dPixUV, &d)) return -2;
    strip.w = srcW;
    strip.h = srcH;
    const bool useWs = windshield == JNI_TRUE && layout == 1;
    if (useWs) {
        if (!planesFrom(env, wy, wu, wv, wRowY, wRowUV, wPixUV, &ws.pl)) return -3;
        ws.w = wsW;
        ws.h = wsH;
    }
    odcpu::RemapSpec p;
    p.outW = dstW;
    p.outH = dstH;
    p.layout = layout;
    p.off[0] = offFront;
    p.off[1] = offRight;
    p.off[2] = offRear;
    p.off[3] = offLeft;
    p.k1 = k1;
    p.k2 = k2;
    p.aspect = aspect;
    p.windshield = useWs ? 1 : 0;
    p.cropY = cropY;
    p.split = split;
    const int64_t t0 = odcpu::nowNs();
    const int rc = odcpu::remapGrid(p, strip, useWs ? &ws : nullptr, d, 32);
    if (rc != 0) return rc;
    return (jlong) (odcpu::nowNs() - t0);
}
