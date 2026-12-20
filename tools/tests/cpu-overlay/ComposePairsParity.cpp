// Host exact-grid parity fixture, built with the same JNI headers as OverlayTableTest.
#include "../../../app/src/main/cpp/camera/CpuMosaicCompositor.cpp"

#include <cassert>
#include <climits>
#include <cstdio>
#include <random>

namespace {
struct Frame {
    std::vector<uint8_t> y, u, v;
    int w, h, pix, rowY, rowC, format;

    Frame(int width, int height, int type, int pad, std::mt19937& rng)
        : w(width), h(height), pix(type == 2 ? 1 : type == 3 ? 3 : 2),
          rowY(width + pad), rowC(width / 2 * pix + pad), format(type) {
        y.resize((size_t) (height - 1) * rowY + width);
        u.resize((size_t) (height / 2 - 1) * rowC + (width / 2 - 1) * pix + (type < 2 ? 2 : 1));
        if (type >= 2) v.resize(u.size());
        for (auto* plane : {&y, &u, &v}) {
            for (auto& sample : *plane) sample = (uint8_t) rng();
        }
    }

    odcpu::Planes planes() {
        uint8_t* up = u.data() + (format == 1);
        uint8_t* vp = format < 2 ? u.data() + (format == 0) : v.data();
        return {y.data(), up, vp, y.size(), u.size() - (format == 1), format < 2 ? u.size() - (format == 0) : v.size(),
                rowY, rowC, pix};
    }

    bool operator==(const Frame& other) const { return y == other.y && u == other.u && v == other.v; }
};

void reference(const odcpu::Planes& s, const odcpu::Planes& d, int w, int h,
               const int xs[4], int skipY, int skipC) {
    for (int q = 0; q < 4; ++q) {
        const int ox = q % 2 * w, oy = q / 2 * h;
        for (int y = 0; y < h; ++y) {
            if (oy + y < skipY) continue;
            const uint8_t* src = s.y + (size_t) y * s.rowY + xs[q];
            uint8_t* dst = d.y + (size_t) (oy + y) * d.rowY + ox;
            std::copy_n(src, w, dst);
        }
        for (int y = 0; y < h / 2; ++y) {
            if (oy / 2 + y < skipC) continue;
            for (int x = 0; x < w / 2; ++x) {
                const size_t a = (size_t) y * s.rowUV + (size_t) (xs[q] / 2 + x) * s.pixUV;
                const size_t b = (size_t) (oy / 2 + y) * d.rowUV + (size_t) (ox / 2 + x) * d.pixUV;
                d.u[b] = s.u[a];
                d.v[b] = s.v[a];
            }
        }
    }
}

// Every stripe height writes the reference bytes: all 24 tile orders (joined or not), tight and
// padded strides, every chroma layout pair and skip cuts across stripe boundaries.
int verifyStripeHeights(std::mt19937& rng) {
    int cases = 0;
    // {w, h, spare columns}. 34 rows: two 16-row stripes and a two-row tail.
    const int sizes[][3] = {{18, 34, 2}, {48, 6, 0}};
    for (const auto& size : sizes) {
        const int w = size[0], h = size[1], sw = 4 * w + 2 * size[2], dw = 2 * w + size[2];
        const int stripes[] = {INT_MIN, 0, 1, 2, 3, 16, h, INT_MAX};  // Below 1 runs as 1.
        const int skips[][2] = {{0, 0}, {-2, -1}, {1, 0}, {0, 1}, {3, 2}, {15, 9}, {17, 7},
                               {h + 15, h / 2 + 9}, {h + 17, h / 2 + 7}, {2 * h - 1, h - 2},
                               {2 * h - 2, h - 1}, {2 * h, h}};
        for (int pads = 0; pads < 4; ++pads) {
            for (int src = 0; src < 4; ++src) {
                for (int dst = 0; dst < 4; ++dst) {
                    Frame input(sw, h, src, pads & 1 ? 3 : 0, rng);
                    const Frame initial(dw, 2 * h, dst, pads & 2 ? 5 : 0, rng);
                    int order[] = {0, 1, 2, 3};
                    do {
                        const int xs[4] = {order[0] * w, order[1] * w, order[2] * w, order[3] * w};
                        for (const auto& cut : skips) {
                            Frame expected = initial;
                            reference(input.planes(), expected.planes(), w, h, xs, cut[0], cut[1]);
                            for (int rows : stripes) {
                                Frame actual = initial;
                                assert(odcpu::composeGridStriped(input.planes(), sw, h,
                                        actual.planes(), dw, 2 * h, xs, w, h, cut[0], cut[1],
                                        rows) == 0);
                                assert(actual == expected);
                                ++cases;
                            }
                        }
                    } while (std::next_permutation(order, order + 4));
                }
            }
        }
    }
    return cases;
}

void verifyMultiStripeAliasOrder(std::mt19937& rng) {
    constexpr int w = 16, h = 34;
    const int xs[4] = {0, w, 2 * w, 3 * w};
    Frame input(4 * w, h, 2, 3, rng), expected(2 * w, 2 * h, 2, 3, rng);
    std::fill(input.y.begin(), input.y.end(), 0x31);
    std::fill(expected.y.begin(), expected.y.end(), 0xe7);
    const Frame initial = expected;
    auto s = input.planes();
    auto d = expected.planes();
    // First chroma row reads luma row 16. The original tile order has already
    // written that row, but the first stripe alone would still see 0xe7.
    // The individual copies stay disjoint: only the source U and destination Y planes alias.
    s.u = d.y + 16 * d.rowY;
    reference(s, d, w, h, xs, 0, 0);
    assert(expected.u[0] == 0x31);
    for (int rows : {1, 2, 16, h}) {
        Frame actual = initial;
        d = actual.planes();
        s.u = d.y + 16 * d.rowY;
        assert(odcpu::composeGridStriped(s, 4 * w, h, d, 2 * w, 2 * h, xs, w, h, 0, 0, rows) == 0);
        assert(actual == expected);
    }
}
}

int main() {
    std::mt19937 rng(173);
    int cases = 0;
    for (int src = 0; src < 4; ++src) {
        for (int dst = 0; dst < 4; ++dst) {
            for (int i = 0; i < 80; ++i) {
                const int w = 2 * (1 + rng() % 80), h = 2 * (1 + rng() % 30);
                const int sw = w * 4 + 8, dw = w * 2 + 6;
                const int skipY = (int) (rng() % (2 * h + 4)) - 2;
                const int skipC = (int) (rng() % (h + 4)) - 2;
                Frame initial(sw, h, src, rng() % 33, rng);
                Frame actual(dw, h * 2, dst, rng() % 25, rng);
                Frame expected = actual;
                int xs[] = {2, 2 + w, 2 + w * 2, 2 + w * 3};
                if (i % 3 == 0) std::shuffle(xs, xs + 4, rng);
                if (i % 3 == 1) std::swap(xs[0], xs[1]);
                reference(initial.planes(), expected.planes(), w, h, xs, skipY, skipC);
                assert(odcpu::composeGrid(initial.planes(), sw, h, actual.planes(), dw, h * 2,
                        xs, w, h, skipY, skipC) == 0);
                assert(actual == expected);
                ++cases;
            }
        }
    }

    // Individual copies are disjoint, but merging the adjacent bottom tiles
    // would overlap the source and destination on both rows. Preserve copy order.
    constexpr int w = 16, h = 2;
    const int xs[] = {w * 3, w * 2, 0, w};
    Frame initial(w * 4, h, 0, 0, rng), yExpected(w * 2, h * 2, 0, 0, rng);
    const Frame yBefore = yExpected;
    Frame yActual = yBefore;
    std::vector<uint8_t> before(w * 13 + 8), expect, got;
    for (auto& value : before) value = (uint8_t) rng();
    expect = before;
    auto s = initial.planes();
    auto d = yExpected.planes();
    s.y = expect.data() + w * 3;
    d.y = expect.data();
    reference(s, d, w, h, xs, 0, 0);
    for (int rows : {1, 2, 16}) {
        got = before;
        yActual = yBefore;
        s.y = got.data() + w * 3;
        d = yActual.planes();
        d.y = got.data();
        assert(odcpu::composeGridStriped(s, w * 4, h, d, w * 2, h * 2, xs, w, h, 0, 0, rows) == 0);
        assert(got == expect && yActual.u == yExpected.u);
    }

    // Malformed dimensions and stride multiplication fail before writing.
    const auto pristine = got;
    assert(odcpu::composeGrid(s, INT_MAX, INT_MAX, d, INT_MAX, INT_MAX, xs,
                            INT_MAX - 1, INT_MAX - 1) == -11);
    int invalid[] = {INT_MAX - 1, w * 2, 0, w};
    assert(odcpu::composeGrid(s, w * 4, h, d, w * 2, h * 2, invalid, w, h) == -12);
    s.pixUV = INT_MAX;
    assert(odcpu::composeGrid(s, w * 4, h, d, w * 2, h * 2, xs, w, h) == -15);
    assert(pristine == got);
    const int stripeCases = verifyStripeHeights(rng);
    verifyMultiStripeAliasOrder(rng);
    std::printf("%d byte-exact padded/stride/routing cases, %d stripe-height cases, alias order and overflow cases passed\n",
                cases, stripeCases);
}
