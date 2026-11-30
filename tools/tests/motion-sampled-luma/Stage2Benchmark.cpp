// Standalone host benchmark. Select the baseline or candidate native source
// with -I; see the PR description for the JNI/log header setup.
#include "motion_pipeline_v2.cpp"

#include <array>
#include <chrono>
#include <iomanip>
#include <iostream>
#include <random>

int main() {
    static QuadrantState q{};
    PipelineConfigV2 cfg{};
    cfg.shadowThreshold = 12;
    cfg.edgeDiffThreshold = 8;
    cfg.densityThreshold = 12;
    cfg.lumaRatioThreshold = 1.3f;
    cfg.shadowFilterMode = 2;
    cfg.chromaRatioTolerance = 0.1f;
    cfg.shadowPixelFraction = 0.5f;

    static std::array<uint8_t, V2_SAMPLED_SIZE * 3> a, b;
    static std::array<uint8_t, V2_SAMPLED_SIZE> al, bl;
    const char* names[] = {"quiet", "sparse", "independent", "darkening", "brightening"};
    std::mt19937 rng(417);
    volatile uint64_t digest = 0;
    constexpr int iterations = 20000;
    for (int scene = 0; scene < 5; ++scene) {
        for (int i = 0; i < V2_SAMPLED_SIZE; ++i) {
            for (int c = 0; c < 3; ++c) {
                const int x = rng() % 256;
                b[i * 3 + c] = x;
                switch (scene) {
                    case 0: a[i * 3 + c] = std::min(255, std::max(0, x + static_cast<int>(rng() % 9) - 4)); break;
                    case 1: a[i * 3 + c] = i % 13 == 0 ? rng() % 256 : x; break;
                    case 2: a[i * 3 + c] = rng() % 256; break;
                    case 3: a[i * 3 + c] = x / 2; break;
                    case 4: a[i * 3 + c] = (x + 255) / 2; break;
                }
            }
            al[i] = (a[i * 3] + 2 * a[i * 3 + 1] + a[i * 3 + 2]) / 4;
            bl[i] = (b[i * 3] + 2 * b[i * 3 + 1] + b[i * 3 + 2]) / 4;
        }
        auto work = [&]() {
            bool active[V2_TOTAL_BLOCKS];
            int suppressed = 0;
            const int n = stage2_blockAnalysis(a.data(), b.data(), al.data(), bl.data(),
                    &q, &cfg, active, &suppressed);
            uint64_t h = n * 31 + suppressed;
            for (int i = 0; i < V2_TOTAL_BLOCKS; ++i) h = h * 31 + active[i];
            digest += h;
        };
        for (int i = 0; i < 200; ++i) work();
        const auto start = std::chrono::steady_clock::now();
        for (int i = 0; i < iterations; ++i) work();
        const double us = std::chrono::duration<double, std::micro>(
                std::chrono::steady_clock::now() - start).count() / iterations;
        std::cout << names[scene] << ' ' << std::fixed << std::setprecision(3)
                  << us << ' ' << digest << '\n';
    }
}
