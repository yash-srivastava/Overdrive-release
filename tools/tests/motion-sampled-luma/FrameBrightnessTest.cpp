// Host regression and optional --benchmark for the full native motion pipeline.
// Build against the baseline and candidate with the same compiler/options;
// compare the trace digests (not portable across compiler/ABI changes).
#include "motion_pipeline_v2.h"
#include <chrono>
#include <iostream>
#include <random>
#include <vector>

constexpr int W = V2_QUADRANT_WIDTH * 2, H = V2_QUADRANT_HEIGHT * 2;
using Frame = std::vector<uint8_t>;
static PipelineStateV2 state;

static PipelineConfigV2 config() {
    PipelineConfigV2 c{};
    c.brightnessShiftThreshold = .18f;
    c.brightnessSuppressionFrames = 5;
    c.shadowThreshold = 24;
    c.lumaRatioThreshold = 1.3f;
    c.edgeDiffThreshold = 12;
    c.densityThreshold = 10;
    c.confidenceIncrement = .4f;
    c.confidenceDecay = .1f;
    c.confidenceThreshold = .6f;
    c.minComponentSize = 2;
    c.loiteringRadiusBlocks = 2;
    c.loiteringFrames = 10;
    c.alarmBlockThreshold = 2;
    c.shadowFilterMode = 2;
    c.chromaRatioTolerance = .1f;
    c.shadowPixelFraction = .5f;
    c.oscillationThreshold = 3;
    c.coherenceRatioMin = .35f;
    c.coherenceNetMin = 1.5f;
    c.coherenceMinFrames = 8;
    c.salienceMinBlocks = 10;
    c.salienceDominanceFrac = .6f;
    for (auto& enabled : c.quadrantEnabled) enabled = true;
    return c;
}
static std::vector<Frame> frames(int mode) {
    std::mt19937 rng(721);
    Frame base(W * H * 3);
    for (auto& v : base) v = 64 + rng() % 128;
    std::vector<Frame> fs(8, base);
    for (int i = 0; i < 8; ++i) {
        if (mode == 1) {
            // A textured moving patch crossing the partial bottom cell.
            for (int y = 200; y < 240; ++y) {
                for (int x = 40 + i * 4; x < 104 + i * 4; ++x) {
                    for (int c = 0; c < 3; ++c) fs[i][(y * W + x) * 3 + c] = rng() % 256;
                }
            }
        } else if (mode >= 2 && i >= 4) {
            // One quadrant changes illumination; the other three are unchanged.
            const int originY = mode == 2 ? 0 : H / 2;
            const int originX = mode == 2 ? 0 : W / 2;
            for (int y = originY; y < originY + H / 2; ++y) {
                for (int x = originX; x < originX + W / 2; ++x) {
                    for (int c = 0; c < 3; ++c) fs[i][(y * W + x) * 3 + c] /= 2;
                }
            }
        }
    }
    return fs;
}
static float mean(const Frame& f, int q) {
    int sum = 0, n = 0;
    for (int y = 0; y < H / 2; y += 8) {
        for (int x = 0; x < W / 2; x += 8) {
            const auto* p = &f[((y + q / 2 * H / 2) * W + x + q % 2 * W / 2) * 3];
            sum += (p[0] + 2 * p[1] + p[2]) >> 2;
            ++n;
        }
    }
    return static_cast<float>(sum) / n;
}
static uint64_t hash(uint64_t h, const void* data, size_t size) {
    const auto* p = static_cast<const uint8_t*>(data);
    for (size_t i = 0; i < size; ++i) h = (h ^ p[i]) * 1099511628211ULL;
    return h;
}
int main(int argc, char**) {
    const bool bench = argc > 1;
    for (int mode = 0; mode < (bench ? 3 : 4); ++mode) {
        auto fs = frames(mode);
        auto c = config();
        v2_initPipeline(&state);
        QuadrantResultV2 results[V2_NUM_QUADRANTS];
        uint64_t digest = 14695981039346656037ULL;
        bool sawActiveBlocks = false;
        const int count = bench ? 4000 : 96;
        if (bench) {
            for (int i = 0; i < 100; ++i) v2_processFrame(&state, fs[i % 8].data(), W, H, &c, results);
        }
        const auto start = std::chrono::steady_clock::now();
        for (int i = 0; i < count; ++i) {
            const auto& f = fs[i % 8];
            if (!bench) {
                c.quadrantEnabled[2] = i < 20 || i >= 40;
                state.quadrants[3].enabled = mode == 3 ? (i < 4 || i >= 70) : (i < 50 || i >= 70);
                c.salienceEnabled = i >= 80;
            }
            int previousSlots[V2_NUM_QUADRANTS];
            if (!bench) {
                for (int q = 0; q < V2_NUM_QUADRANTS; ++q) previousSlots[q] = state.quadrants[q].historyIndex;
            }
            v2_processFrame(&state, f.data(), W, H, &c, results);
            if (!bench) {
                for (int q = 0; q < V2_NUM_QUADRANTS; ++q) {
                    const bool enabled = c.quadrantEnabled[q] && state.quadrants[q].enabled;
                    const int expectedSlot = (previousSlots[q] + (enabled ? 1 : 0)) % V2_FRAME_HISTORY;
                    if (state.quadrants[q].historyIndex != expectedSlot) {
                        std::cerr << "Wrong history index at frame " << i << " quadrant " << q << '\n';
                        return 1;
                    }
                    if (enabled && std::abs(results[q].meanLuma - mean(f, q)) > .00002f) {
                        std::cerr << "Wrong mean at frame " << i << " quadrant " << q << '\n';
                        return 1;
                    }
                    // Flash sync must reach all enabled quadrants, even if its
                    // source has just been internally disabled (mode 3).
                    if (mode >= 2 && i == 4 && enabled && !results[q].brightnessSuppressed) {
                        std::cerr << "Global flash missed quadrant " << q << '\n';
                        return 1;
                    }
                    sawActiveBlocks |= results[q].activeBlocks > 0;
                }
                digest = hash(digest, results, sizeof(results));
                // Includes every history slot and all temporal state, including disabled quadrants.
                digest = hash(digest, &state, sizeof(state));
            }
        }
        if (!bench && mode == 1 && !sawActiveBlocks) {
            std::cerr << "Moving patch did not exercise block analysis\n";
            return 1;
        }
        const auto elapsed = std::chrono::duration<double, std::micro>(
                std::chrono::steady_clock::now() - start).count();
        if (bench) {
            digest = hash(digest, results, sizeof(results));
            digest = hash(digest, &state, sizeof(state));
        }
        std::cout << mode << ' ' << digest;
        if (bench) std::cout << ' ' << elapsed / count << " us/frame";
        std::cout << '\n';
    }
}
