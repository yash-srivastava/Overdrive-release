// Host-side parity fixture. Compile the actual production translation unit
// via this include, using the JDK JNI headers and -pthread (see PR test steps).
#include "../../../app/src/main/cpp/camera/CpuMosaicCompositor.cpp"

#include <algorithm>
#include <cassert>
#include <cstdio>
#include <random>

namespace odcpu {
// Original scalar table builder, kept here as the pre-optimization reference.
static bool referenceOverlay(const uint8_t* rgba, size_t rgbaCap, int bw, int bh, int rowBytes,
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

    for (int yc = 0; yc < h / 2; yc++) {
        for (int k = 0; k < 2; k++) {
            const int y = yc * 2 + k;
            double fy = ((double) y + 0.5) * bh / h - 0.5;
            if (fy < 0) fy = 0;
            if (fy > bh - 1) fy = bh - 1;
            const int y0 = (int) fy;
            const int y1 = y0 + 1 < bh ? y0 + 1 : y0;
            const double wy = fy - y0;
            const uint8_t* r0 = rgba + (size_t) y0 * rowBytes;
            const uint8_t* r1 = rgba + (size_t) y1 * rowBytes;
            int first = -1, last = -1;
            uint16_t* ty = tabY + (size_t) y * w * 2;
            for (int x = 0; x < w; x++) {
                double fx = ((double) x + 0.5) * bw / w - 0.5;
                if (fx < 0) fx = 0;
                if (fx > bw - 1) fx = bw - 1;
                const int x0 = (int) fx;
                const int x1 = x0 + 1 < bw ? x0 + 1 : x0;
                const double wx = fx - x0;
                const uint8_t* p00 = r0 + (size_t) x0 * 4;
                const uint8_t* p01 = r0 + (size_t) x1 * 4;
                const uint8_t* p10 = r1 + (size_t) x0 * 4;
                const uint8_t* p11 = r1 + (size_t) x1 * 4;
                if ((p00[3] | p01[3] | p10[3] | p11[3]) == 0) {
                    // Premultiplied: zero alpha means zero colour too.
                    ty[x * 2] = 0;
                    ty[x * 2 + 1] = 256;
                    rowA[k][x] = rowU[k][x] = rowV[k][x] = 0.0f;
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
                if (a256 > 0) {
                    if (first < 0) first = x;
                    last = x;
                }
                rowA[k][x] = (float) a;
                rowU[k][x] = (float) (a * uv);
                rowV[k][x] = (float) (a * vv);
            }
            spansY[y * 2] = first < 0 ? 0 : first;
            spansY[y * 2 + 1] = first < 0 ? 0 : last + 1;
        }
        int first = -1, last = -1;
        uint16_t* tc = tabC + (size_t) yc * wc * 3;
        for (int xc = 0; xc < wc; xc++) {
            const int x = xc * 2;
            const double a = ((double) rowA[0][x] + rowA[0][x + 1] + rowA[1][x] + rowA[1][x + 1]) * 0.25;
            const double pu = ((double) rowU[0][x] + rowU[0][x + 1] + rowU[1][x] + rowU[1][x + 1]) * 0.25;
            const double pv = ((double) rowV[0][x] + rowV[0][x + 1] + rowV[1][x] + rowV[1][x + 1]) * 0.25;
            const long a256 = lround(a * 256.0);
            tc[xc * 3] = a256 > 0 ? clampU16(pu * 256.0) : 0;
            tc[xc * 3 + 1] = a256 > 0 ? clampU16(pv * 256.0) : 0;
            tc[xc * 3 + 2] = (uint16_t) (256 - (a256 < 0 ? 0 : a256 > 256 ? 256 : a256));
            if (a256 > 0) {
                if (first < 0) first = xc;
                last = xc;
            }
        }
        spansC[yc * 2] = first < 0 ? 0 : first;
        spansC[yc * 2 + 1] = first < 0 ? 0 : last + 1;
    }
    delete[] scratch;
    hdr[3] = 1;
    return true;
}

// The table bytes the reference builder writes (everything before the baked rows).
static size_t legacyBytes(int w, int h) {
    return 16 + (size_t) h * 8 + (size_t) (h / 2) * 8 + (size_t) w * h * 4 + (size_t) (w / 2) * (h / 2) * 6;
}

// blendOverlay before baked rows: mixes every span entry into the frame.
static void referenceBlend(const uint8_t* table, const Planes& d) {
    const int32_t* hdr = (const int32_t*) table;
    const int w = hdr[1], h = hdr[2], wc = w / 2;
    const int32_t* spansY = hdr + 4;
    const int32_t* spansC = spansY + (size_t) h * 2;
    const uint16_t* tabY = (const uint16_t*) (spansC + (size_t) (h / 2) * 2);
    const uint16_t* tabC = tabY + (size_t) w * h * 2;
    for (int y = 0; y < h; y++) {
        const uint16_t* t = tabY + (size_t) y * w * 2;
        uint8_t* row = d.y + (size_t) y * d.rowY;
        for (int x = spansY[y * 2]; x < spansY[y * 2 + 1]; x++) row[x] = mix(t[x * 2], t[x * 2 + 1], row[x]);
    }
    for (int yc = 0; yc < h / 2; yc++) {
        const uint16_t* t = tabC + (size_t) yc * wc * 3;
        uint8_t* ur = d.u + (size_t) yc * d.rowUV;
        uint8_t* vr = d.v + (size_t) yc * d.rowUV;
        for (int xc = spansC[yc * 2]; xc < spansC[yc * 2 + 1]; xc++) {
            const size_t o = (size_t) xc * d.pixUV;
            ur[o] = mix(t[xc * 3], t[xc * 3 + 2], ur[o]);
            vr[o] = mix(t[xc * 3 + 1], t[xc * 3 + 2], vr[o]);
        }
    }
}

}  // namespace odcpu

// blendOverlay (baked opaque rows) writes the same frame as the reference blend,
// for NV12, NV21, planar and strided chroma. Returns the number of baked rows.
static int checkBlend(const uint8_t* table, size_t bytes, uint32_t seed) {
    const int32_t* hdr = (const int32_t*) table;
    const int w = hdr[1], h = hdr[2];
    const int dw = w + 6, dh = h + 4;
    std::mt19937 rng(seed);
    for (int layout = 0; layout < 4; ++layout) {
        const int pix = layout < 2 ? 2 : layout == 2 ? 1 : 3;
        const int rowUV = layout < 2 ? dw : (dw / 2) * pix;
        std::vector<uint8_t> y((size_t) dw * dh), c((size_t) rowUV * (dh / 2) * (layout == 2 ? 2 : 1));
        for (auto& b : y) b = (uint8_t) rng();
        for (auto& b : c) b = (uint8_t) rng();
        auto want = std::make_pair(y, c);
        auto planes = [&](std::vector<uint8_t>& py, std::vector<uint8_t>& pc) {
            uint8_t* u = pc.data() + (layout == 1 ? 1 : 0);
            uint8_t* v = layout == 2 ? pc.data() + pc.size() / 2 : pc.data() + (layout == 1 ? 0 : 1);
            const size_t cap = layout == 2 ? pc.size() / 2 : pc.size() - 1;
            return odcpu::Planes{py.data(), u, v, py.size(), cap, cap, dw, rowUV, pix};
        };
        odcpu::referenceBlend(table, planes(want.first, want.second));
        assert(odcpu::blendOverlay(table, bytes, planes(y, c), dw, dh) == 0);
        assert(y == want.first && c == want.second);
    }
    const auto baked = odcpu::overlayBaked(const_cast<uint8_t*>(table), w, h);
    int rows = 0;
    for (int i = 0; i < h; ++i) rows += baked.opaqueY[i];
    for (int i = 0; i < h / 2; ++i) rows += baked.opaqueC[i];
    return rows;
}

// composeGrid skipping the rows overlayCoveredTop reports, then blendOverlay, writes the
// same frame as the full compose then blendOverlay, with the skipped rows scrambled
// first. Returns the covered luma and chroma rows of the last layout.
static std::pair<int, int> checkComposeSkip(const uint8_t* table, size_t bytes, uint32_t seed,
                                            bool halfHeightTiles) {
    const int32_t* hdr = (const int32_t*) table;
    const int w = hdr[1], h = hdr[2];
    const int camW = (w / 2) & ~1;
    const int camH = std::max(2, (halfHeightTiles ? h / 2 : h) & ~1);
    if (camW < 2) return {-1, -1};
    const int srcW = 4 * camW + 2, dw = w + 6, dh = std::max(2 * camH, h) + 4;
    const int srcX[4] = {0, camW, 2 * camW, 3 * camW};
    std::mt19937 rng(seed);
    std::vector<uint8_t> sy((size_t) srcW * camH), sc((size_t) srcW * (camH / 2));
    for (auto& b : sy) b = (uint8_t) rng();
    for (auto& b : sc) b = (uint8_t) rng();
    // NV21 camera strip.
    const odcpu::Planes src{sy.data(), sc.data() + 1, sc.data(), sy.size(), sc.size() - 1,
                            sc.size(), srcW, srcW, 2};
    std::pair<int, int> covered{0, 0};
    for (int layout = 0; layout < 4; ++layout) {
        const int pix = layout < 2 ? 2 : layout == 2 ? 1 : 3;
        const int rowUV = layout < 2 ? dw : (dw / 2) * pix;
        std::vector<uint8_t> y((size_t) dw * dh), c((size_t) rowUV * (dh / 2) * (layout == 2 ? 2 : 1));
        for (auto& b : y) b = (uint8_t) rng();
        for (auto& b : c) b = (uint8_t) rng();
        auto planes = [&](std::vector<uint8_t>& py, std::vector<uint8_t>& pc) {
            uint8_t* u = pc.data() + (layout == 1 ? 1 : 0);
            uint8_t* v = layout == 2 ? pc.data() + pc.size() / 2 : pc.data() + (layout == 1 ? 0 : 1);
            const size_t cap = layout == 2 ? pc.size() / 2 : pc.size() - 1;
            return odcpu::Planes{py.data(), u, v, py.size(), cap, cap, dw, rowUV, pix};
        };
        auto wantY = y, wantC = c;
        const odcpu::Planes want = planes(wantY, wantC);
        assert(odcpu::composeGrid(src, srcW, camH, want, dw, dh, srcX, camW, camH) == 0);
        assert(odcpu::blendOverlay(table, bytes, want, dw, dh) == 0);

        const odcpu::Planes got = planes(y, c);
        int rowsY = -1, rowsC = -1;
        odcpu::overlayCoveredTop(table, bytes, got, dw, dh, 2 * camW, &rowsY, &rowsC);
        assert(rowsY >= 0 && rowsY <= h && rowsC >= 0 && rowsC <= h / 2);
        for (int r = 0; r < rowsY; ++r) for (int x = 0; x < 2 * camW; ++x) got.y[(size_t) r * dw + x] ^= 0x5a;
        for (int r = 0; r < rowsC; ++r) for (int x = 0; x < camW; ++x) {
            got.u[(size_t) r * rowUV + (size_t) x * pix] ^= 0x3c;
            got.v[(size_t) r * rowUV + (size_t) x * pix] ^= 0x69;
        }
        assert(odcpu::composeGrid(src, srcW, camH, got, dw, dh, srcX, camW, camH, rowsY, rowsC) == 0);
        assert(odcpu::blendOverlay(table, bytes, got, dw, dh) == 0);
        assert(y == wantY && c == wantC);
        covered = {rowsY, rowsC};
    }
    // A table that is not ready, a band narrower than the grid, or one the blend
    // would reject covers nothing.
    std::vector<uint8_t> copy(table, table + bytes);
    std::vector<uint8_t> py((size_t) dw * dh), pc((size_t) dw * (dh / 2));
    const odcpu::Planes p{py.data(), pc.data(), pc.data() + 1, py.size(), pc.size() - 1,
                          pc.size() - 1, dw, dw, 2};
    int ry = -1, rc = -1;
    reinterpret_cast<int32_t*>(copy.data())[3] = 0;
    odcpu::overlayCoveredTop(copy.data(), bytes, p, dw, dh, 2 * camW, &ry, &rc);
    assert(ry == 0 && rc == 0);
    odcpu::overlayCoveredTop(table, bytes, p, dw, dh, w + 2, &ry, &rc);
    assert(ry == 0 && rc == 0);
    odcpu::overlayCoveredTop(table, bytes, p, w - 1, dh, 2 * camW, &ry, &rc);
    assert(ry == 0 && rc == 0);
    return covered;
}

static void check(int bw, int bh, int w, int h, int pad, int mode) {
    const int stride = bw * 4 + pad;
    std::vector<uint8_t> rgba((bh - 1) * stride + bw * 4, 0xa5);
    std::mt19937 rng(197);
    for (int y = 0; y < bh; ++y) {
        for (int x = 0; x < bw; ++x) {
            uint8_t* p = rgba.data() + y * stride + x * 4;
            // All transparent, all opaque, sparse, random, and near-zero alpha.
            int a = mode == 0 ? 0 : mode == 1 ? 255 : mode == 2
                    ? (x >= bw / 3 && x <= bw / 2 && y >= bh / 3 ? 127 : 0)
                    : mode == 3 ? (int) (rng() % 256) : (int) (rng() % 3);
            for (int c = 0; c < 3; ++c) p[c] = (uint8_t) (rng() % (a + 1));
            p[3] = (uint8_t) a;
            if (mode == 6 && y < bh / 2) {
                // Opaque strip rows above mixed ones.
                p[3] = 255;
            } else if (mode == 5 || mode == 6) {
                // Recording strip: opaque black, uniform panels (one nearly
                // transparent), sparse opaque text. Exercises uniform reuse.
                const uint8_t black[4] = {0, 0, 0, 255}, panel[4] = {40, 40, 40, 160},
                              faint[4] = {1, 0, 0, 1};
                const uint8_t* fill = x >= bw / 4 && x < bw / 2 ? panel
                        : x >= bw / 2 && x < 3 * bw / 4 && y < bh / 2 ? faint : black;
                memcpy(p, fill, 4);
                if (rng() % 10 == 0) {
                    p[3] = 255;
                    for (int c = 0; c < 3; ++c) p[c] = (uint8_t) rng();
                }
            }
        }
    }
    const size_t bytes = odcpu::overlayBytes(w, h);
    assert(bytes != 0);
    // Aligned table, plus guard words to detect writes beyond the declared size.
    std::vector<uint32_t> expected((bytes + 3) / 4 + 2, 0xa5a5a5a5u);
    std::vector<uint32_t> actual = expected;
    const auto original = rgba;
    assert(odcpu::referenceOverlay(rgba.data(), rgba.size(), bw, bh, stride,
            reinterpret_cast<uint8_t*>(expected.data() + 1), bytes, w, h));
    assert(odcpu::prepareOverlay(rgba.data(), rgba.size(), bw, bh, stride,
            reinterpret_cast<uint8_t*>(actual.data() + 1), bytes, w, h));
    const auto* raw = reinterpret_cast<const uint8_t*>(actual.data() + 1);
    assert(memcmp(raw, expected.data() + 1, odcpu::legacyBytes(w, h)) == 0);
    assert(actual.front() == 0xa5a5a5a5u && actual.back() == 0xa5a5a5a5u);
    for (size_t i = bytes; i < ((bytes + 3) / 4) * 4; ++i) assert(raw[i] == 0xa5);
    assert(rgba == original);
    const int baked = checkBlend(raw, bytes, 300 + mode);
    if (mode == 0 || mode == 3) assert(baked == 0);
    if (mode == 1) assert(baked == h + h / 2);
    if (mode == 6 && h >= 8) assert(baked > 0 && baked < h + h / 2);
    for (bool half : {false, true}) {
        const auto covered = checkComposeSkip(raw, bytes, 500 + mode, half);
        if (covered.first < 0) continue;
        if (mode == 0 || mode == 3) assert(covered.first == 0 && covered.second == 0);
        if (mode == 1) assert(covered.first == h && covered.second == h / 2);
        if (mode == 6 && h >= 8) assert(covered.first > 0 && covered.first < h);
    }
}

// Partial rebuilds must leave exactly the table a full build writes, whatever changed.
// opaque: the recording strip, alpha forced to 255 before every build.
static void checkUpdate(int bw, int bh, int w, int h, int pad, uint32_t seed, bool opaque) {
    const int stride = bw * 4 + pad;
    std::mt19937 rng(seed);
    std::vector<uint8_t> prev((bh - 1) * stride + bw * 4, 0xa5);
    for (int y = 0; y < bh; ++y) {
        for (int x = 0; x < bw; ++x) {
            uint8_t* p = prev.data() + y * stride + x * 4;
            // Opaque black strip with a translucent panel and sparse text.
            const uint8_t black[4] = {0, 0, 0, 255}, panel[4] = {40, 40, 40, 160};
            memcpy(p, x >= bw / 4 && x < bw / 2 ? panel : black, 4);
            if (rng() % 10 == 0) for (int c = 0; c < 4; ++c) p[c] = (uint8_t) rng();
        }
    }
    const size_t bytes = odcpu::overlayBytes(w, h);
    assert(bytes != 0);
    std::vector<uint32_t> table((bytes + 3) / 4 + 2, 0xa5a5a5a5u);
    uint8_t* out = reinterpret_cast<uint8_t*>(table.data() + 1);
    // A table that was never built is refused and left alone.
    assert(odcpu::updateOverlay(prev.data(), prev.size(), prev.data(), prev.size(),
            bw, bh, stride, out, bytes, w, h) == -1);
    assert(table == std::vector<uint32_t>((bytes + 3) / 4 + 2, 0xa5a5a5a5u));
    if (opaque) assert(odcpu::forceOpaque(prev.data(), prev.size(), bw, bh, stride));
    assert(odcpu::prepareOverlay(prev.data(), prev.size(), bw, bh, stride, out, bytes, w, h));

    for (int step = 0; step < 30; ++step) {
        std::vector<uint8_t> cur = prev;
        // Row padding is not part of the bitmap: it may differ freely.
        for (int y = 0; y + 1 < bh; ++y) for (int i = 0; i < pad; ++i) cur[y * stride + bw * 4 + i] = (uint8_t) rng();
        const int kind = step % 6;
        const int x0 = rng() % bw, y0 = rng() % bh;
        const int x1 = std::min(bw, x0 + 1 + (int) (rng() % 40)), y1 = std::min(bh, y0 + 1 + (int) (rng() % 40));
        if (kind == 1) {          // one texel
            cur[y0 * stride + x0 * 4 + rng() % 4] ^= 0x40;
        } else if (kind == 2) {   // a text-like rectangle
            for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x)
                if (rng() % 3 == 0) for (int c = 0; c < 4; ++c) cur[y * stride + x * 4 + c] = (uint8_t) rng();
        } else if (kind == 3) {   // a rectangle going fully transparent
            for (int y = y0; y < y1; ++y) memset(cur.data() + y * stride + x0 * 4, 0, (x1 - x0) * 4);
        } else if (kind == 4) {   // corners and the last column
            cur[0] ^= 0x11;
            cur[(bh - 1) * stride + (bw - 1) * 4 + 3] ^= 0x7f;
            for (int y = 0; y < bh; y += 2) cur[y * stride + (bw - 1) * 4 + 1] ^= 0x33;
        } else if (kind == 5) {   // everything
            for (int y = 0; y < bh; ++y) for (int x = 0; x < bw * 4; ++x) cur[y * stride + x] = (uint8_t) rng();
        }
        // Opaque strip: semi-transparent texels only between two opaque builds.
        if (opaque && step % 5 != 4) assert(odcpu::forceOpaque(cur.data(), cur.size(), bw, bh, stride));
        std::vector<uint32_t> full((bytes + 3) / 4 + 2, 0xa5a5a5a5u);
        assert(odcpu::prepareOverlay(cur.data(), cur.size(), bw, bh, stride,
                reinterpret_cast<uint8_t*>(full.data() + 1), bytes, w, h));
        const int cells = odcpu::updateOverlay(prev.data(), prev.size(), cur.data(), cur.size(),
                bw, bh, stride, out, bytes, w, h);
        assert(cells >= 0);
        if (kind == 0) assert(cells == 0);
        if (kind == 5) assert(cells == (w / 2) * (h / 2));
        assert(table == full);
        checkBlend(out, bytes, seed + step);
        checkComposeSkip(out, bytes, seed + step, step % 2 == 0);
        prev = cur;
    }
    // Another geometry than the table's is refused.
    assert(odcpu::updateOverlay(prev.data(), prev.size(), prev.data(), prev.size(),
            bw, bh, stride, out, bytes, w, h + 2) == -1);

    // forceOpaque is the recorder's makeOpaque loop.
    std::vector<uint8_t> forced = prev, expected = prev;
    for (int y = 0; y < bh; ++y) for (int x = 0; x < bw; ++x) expected[y * stride + x * 4 + 3] = 0xFF;
    assert(odcpu::forceOpaque(forced.data(), forced.size(), bw, bh, stride));
    assert(forced == expected);
}

int main() {
    for (int mode = 0; mode < 7; ++mode) {
        for (int pad : {0, 7}) {
            check(1, 1, 2, 2, pad, mode);
            check(2, 2, 32, 16, pad, mode);
            check(7, 5, 14, 10, pad, mode);
            check(15, 11, 8, 6, pad, mode);
            check(23, 9, 18, 14, pad, mode);
            check(1280, 80, 2560, 160, pad, mode);
        }
    }
    int updates = 0;
    for (bool opaque : {false, true}) for (int pad : {0, 7}) {
        checkUpdate(1, 1, 2, 2, pad, 11, opaque);
        checkUpdate(2, 2, 32, 16, pad, 12, opaque);
        checkUpdate(7, 5, 14, 10, pad, 13, opaque);
        checkUpdate(15, 11, 8, 6, pad, 14, opaque);
        checkUpdate(23, 9, 18, 14, pad, 15, opaque);
        checkUpdate(1280, 80, 2560, 160, pad, 16, opaque);
        updates += 6;
    }
    std::printf("Overlay table parity passed (84 cases, %d update sequences)\n", updates);
}
