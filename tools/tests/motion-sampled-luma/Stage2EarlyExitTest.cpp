// Host parity test; use the same JNI/log header setup as Stage2Benchmark.
#include "motion_pipeline_v2.cpp"

#include <array>
#include <cstdlib>
#include <iostream>
#include <random>

namespace {
using Luma = std::array<uint8_t, V2_SAMPLED_SIZE>;
using Rgb = std::array<uint8_t, V2_SAMPLED_SIZE * 3>;
using Blocks = std::array<bool, V2_TOTAL_BLOCKS>;

// Exhaustive traversal: deliberately count every qualifying pixel and edge.
// Share the pixel-level predicates to isolate the block termination change.
int exhaustive(const Rgb& a, const Rgb& b, const Luma& al, const Luma& bl,
               const QuadrantState& q, const PipelineConfigV2& c,
               Blocks& active, int& suppressed) {
    motion_luma::RatioGate ratio{};
    ratio.prepare(c.lumaRatioThreshold);
    float tolerance = c.chromaRatioTolerance, fraction = c.shadowPixelFraction;
    if (c.shadowFilterMode == 1) { tolerance *= 1.5f; fraction = .7f; }
    if (c.shadowFilterMode == 3) { tolerance *= .7f; fraction = .3f; }
    int total = 0;
    suppressed = 0;
    active.fill(false);
    for (int by = 0; by < V2_GRID_ROWS; ++by) {
        for (int bx = 0; bx < V2_GRID_COLS; ++bx) {
            const int block = by * V2_GRID_COLS + bx;
            if (q.hasCustomRoi && !q.blockRoiMask[block]) continue;
            const int endY = std::min((by + 1) * V2_BLOCK_SIZE, V2_QUADRANT_HEIGHT) / 4;
            const int startY = by * V2_BLOCK_SIZE / 4;
            int changed = 0, shadows = 0, luma = 0, edges = 0;
            for (int y = startY; y < endY; ++y) {
                for (int x = bx * 8; x < (bx + 1) * 8; ++x) {
                    const int i = y * V2_SAMPLED_WIDTH + x;
                    if (std::abs(al[i] - bl[i]) <= c.shadowThreshold ||
                            !ratio.passes(al[i], bl[i])) continue;
                    ++changed;
                    const int j = i * 3;
                    if (c.shadowFilterMode > 0 && isShadowPixel(a[j], a[j+1], a[j+2],
                            b[j], b[j+1], b[j+2], tolerance)) {
                        ++shadows;
                        continue;
                    }
                    ++luma;
                    auto gradientDiff = [&](int neighbor) {
                        return std::abs(std::abs(al[i] - al[neighbor]) -
                                        std::abs(bl[i] - bl[neighbor]));
                    };
                    const int h = x + 1 < V2_SAMPLED_WIDTH ? gradientDiff(i + 1) : 0;
                    const int v = y + 1 < V2_QUADRANT_HEIGHT / 4 ?
                            gradientDiff(i + V2_SAMPLED_WIDTH) : 0;
                    edges += std::max(h, v) >= c.edgeDiffThreshold;
                }
            }
            if (c.shadowFilterMode > 0 && changed > 0 && edges < 2 &&
                    static_cast<float>(shadows) / changed >= fraction) {
                ++suppressed;
                continue;
            }
            const int samples = (endY - startY) * 8;
            int64_t scaled = static_cast<int64_t>(c.densityThreshold) * samples;
            if (scaled > 0) scaled += 63;
            const int density = static_cast<int>(scaled / 64);
            active[block] = luma >= density && edges >= 2;
            total += active[block];
        }
    }
    return total;
}

void lumaOf(const Rgb& rgb, Luma& luma) {
    for (int i = 0; i < V2_SAMPLED_SIZE; ++i) {
        luma[i] = (rgb[3*i] + 2*rgb[3*i+1] + rgb[3*i+2]) >> 2;
    }
}
} // namespace

int main() {
    static QuadrantState q{};
    Rgb a{}, b{};
    Luma al{}, bl{};
    std::mt19937 rng(814);
    bool sawActive = false, sawSuppressed = false, sawPartial = false;
    constexpr int trials = 3600;
    for (int trial = 0; trial < trials; ++trial) {
        const int scene = trial % 6;
        for (int i = 0; i < V2_SAMPLED_SIZE; ++i) {
            const int x = i % V2_SAMPLED_WIDTH, y = i / V2_SAMPLED_WIDTH;
            for (int ch = 0; ch < 3; ++ch) {
                const int j = i * 3 + ch;
                b[j] = rng() % 256;
                switch (scene) {
                    case 0: a[j] = b[j]; break;
                    case 1: a[j] = i % 13 == 0 ? rng() % 256 : b[j]; break;
                    case 2: a[j] = rng() % 256; break;
                    case 3: a[j] = b[j] / 2; break;
                    case 4: a[j] = (b[j] + 255) / 2; break;
                    default: // Dense change in the bottom-right partial block.
                        a[j] = (x >= V2_SAMPLED_WIDTH - 8 && y >= V2_QUADRANT_HEIGHT / 4 - 4)
                                ? rng() % 256 : b[j];
                        break;
                }
            }
        }
        lumaOf(a, al);
        lumaOf(b, bl);
        PipelineConfigV2 c{};
        const int densities[] = {-1, 0, 1, 2, 9, 12, 31, 32, 33, 63, 64, 65};
        const int thresholds[] = {-1, 0, 5, 12, 24, 127, 255};
        c.densityThreshold = densities[rng() % 12];
        c.shadowThreshold = thresholds[rng() % 7];
        c.edgeDiffThreshold = thresholds[rng() % 7];
        c.lumaRatioThreshold = 1.05f + (rng() % 15) / 20.f;
        c.shadowFilterMode = (trial / 6) % 4;
        c.chromaRatioTolerance = .1f;
        c.shadowPixelFraction = .5f;
        q.hasCustomRoi = trial % 3 == 0;
        for (bool& enabled : q.blockRoiMask) enabled = rng() % 3 != 0;
        Blocks expected{}, actual{};
        int expectedSuppressed, actualSuppressed;
        const int expectedCount = exhaustive(a, b, al, bl, q, c, expected, expectedSuppressed);
        const int actualCount = stage2_blockAnalysis(a.data(), b.data(), al.data(), bl.data(),
                &q, &c, actual.data(), &actualSuppressed);
        if (actualCount != expectedCount || actualSuppressed != expectedSuppressed || actual != expected) {
            std::cerr << "Stage 2 mismatch at trial " << trial << '\n';
            return EXIT_FAILURE;
        }
        if (stage2_blockAnalysis(a.data(), b.data(), al.data(), bl.data(), &q, &c,
                actual.data(), nullptr) != expectedCount || actual != expected) return EXIT_FAILURE;
        sawActive |= actualCount > 0;
        sawSuppressed |= actualSuppressed > 0;
        sawPartial |= actual.back();
    }
    if (!sawActive || !sawSuppressed || !sawPartial) return EXIT_FAILURE;
    std::cout << trials << " exhaustive block-mask and shadow-count comparisons passed\n";
}
