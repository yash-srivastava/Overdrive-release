#include "../../../app/src/main/cpp/surveillance/motion_sampled_luma.h"

#include <algorithm>
#include <array>
#include <cstdlib>
#include <iostream>
#include <random>
#include <vector>

namespace {
constexpr int Width = 320;
constexpr int Height = 240;
constexpr int Samples = Width / 4 * (Height / 4);

void require(bool ok, const char* message) {
    if (!ok) {
        std::cerr << message << '\n';
        std::exit(1);
    }
}

int rgbLuma(const uint8_t* rgb) {
    return (static_cast<int>(rgb[0]) + 2 * rgb[1] + rgb[2]) / 4;
}

void checkPlane(const std::vector<uint8_t>& rgb) {
    // A quadrant within a mosaic has a nonzero origin and a larger row stride.
    constexpr int Stride = Width * 2 * 3 + 7;
    constexpr int Origin = Width * 3;
    std::vector<uint8_t> mosaic(Stride * Height, 0x69);
    for (int y = 0; y < Height; ++y) {
        std::copy_n(rgb.data() + y * Width * 3, Width * 3,
                    mosaic.data() + y * Stride + Origin);
    }
    std::vector<uint8_t> gray(Width * Height + 2, 0x5a);
    std::array<uint8_t, Samples + 2> plane{};
    std::array<uint8_t, Samples * 3 + 2> colors{};
    plane.front() = colors.front() = 0x5a;
    plane.back() = colors.back() = 0xa5;
    motion_luma::packHistory<Width, Height>(mosaic.data() + Origin, Stride,
            gray.data() + 1, plane.data() + 1, colors.data() + 1);
    require(gray.front() == 0x5a && gray.back() == 0x5a, "Full luma guard overwritten");
    require(plane.front() == 0x5a && plane.back() == 0xa5, "Plane guard overwritten");
    require(colors.front() == 0x5a && colors.back() == 0xa5, "RGB guard overwritten");
    for (int y = 0; y < Height; ++y) {
        for (int x = 0; x < Width; ++x) {
            const int p = (y * Width + x) * 3;
            require(gray[1 + y * Width + x] == rgbLuma(rgb.data() + p), "Full luma mismatch");
            if (y % 4 == 0 && x % 4 == 0) {
                const int i = (y / 4) * (Width / 4) + x / 4;
                require(plane[1 + i] == rgbLuma(rgb.data() + p), "Sample mismatch");
                for (int c = 0; c < 3; ++c) {
                    require(colors[1 + i * 3 + c] == rgb[p + c], "Sample RGB mismatch");
                }
            }
        }
    }
}

bool scalarAny(const uint8_t* a, const uint8_t* b, int threshold) {
    for (int i = 0; i < 8; ++i) {
        if (std::abs(static_cast<int>(a[i]) - b[i]) > threshold) return true;
    }
    return false;
}
} // namespace

int main() {
    std::mt19937 rng(417);
    std::vector<uint8_t> rgb(Width * Height * 3);
    checkPlane(rgb);
    for (auto& value : rgb) value = 255;
    checkPlane(rgb);
    // Distinct values at each lane and channel expose ordering mistakes.
    for (int y = 0; y < Height; ++y) {
        for (int x = 0; x < Width; ++x) {
            const int p = (y * Width + x) * 3;
            rgb[p] = static_cast<uint8_t>(x + 3 * y);
            rgb[p + 1] = static_cast<uint8_t>(7 * x + y);
            rgb[p + 2] = static_cast<uint8_t>(x + 11 * y);
        }
    }
    checkPlane(rgb);
    for (int trial = 0; trial < 100; ++trial) {
        for (auto& value : rgb) value = static_cast<uint8_t>(rng());
        checkPlane(rgb);
    }

    std::array<uint8_t, 8> a{}, b{};
    for (int lane = 0; lane < 8; ++lane) {
        for (int diff = 0; diff <= 255; ++diff) {
            a.fill(0);
            b.fill(0);
            a[lane] = static_cast<uint8_t>(diff);
            for (int threshold : {-1, 0, diff - 1, diff, diff + 1, 255, 256}) {
                const bool expected = scalarAny(a.data(), b.data(), threshold);
                require(motion_luma::rowHasChange(a.data(), b.data(), threshold) == expected,
                        "Positive difference or threshold mismatch");
                require(motion_luma::rowHasChange(b.data(), a.data(), threshold) == expected,
                        "Negative difference or threshold mismatch");
            }
        }
    }
    for (int trial = 0; trial < 10000; ++trial) {
        for (auto& value : a) value = static_cast<uint8_t>(rng());
        for (auto& value : b) value = static_cast<uint8_t>(rng());
        const int threshold = static_cast<int>(rng() % 258) - 1;
        require(motion_luma::rowHasChange(a.data(), b.data(), threshold)
                        == scalarAny(a.data(), b.data(), threshold), "Mixed row mismatch");
    }
    // Quiet fast path must see changes anywhere, including the partial
    // bottom block row and the last sample of the quadrant.
    std::array<uint8_t, Samples> pa{}, pb{};
    pa.fill(128);
    pb.fill(128);
    require(!motion_luma::planeHasChange<Samples>(pa.data(), pb.data(), 0),
            "Identical plane reported changed");
    require(motion_luma::planeHasChange<Samples>(pa.data(), pb.data(), -1),
            "Negative threshold must admit all differences");
    for (int i = 0; i < Samples; ++i) {
        pa[i] = 120;
        require(!motion_luma::planeHasChange<Samples>(pa.data(), pb.data(), 8),
                "Equality must not pass the luma gate");
        require(motion_luma::planeHasChange<Samples>(pa.data(), pb.data(), 7),
                "Plane gate missed a changed sample");
        pa[i] = 136;
        require(motion_luma::planeHasChange<Samples>(pa.data(), pb.data(), 7),
                "Plane gate missed a positive change");
        pa[i] = 128;
    }
    pa.back() = 0;
    pb.back() = 255;
    require(motion_luma::planeHasChange<Samples>(pa.data(), pb.data(), 254),
            "Maximum difference missed");
    require(!motion_luma::planeHasChange<Samples>(pa.data(), pb.data(), 255),
            "Maximum threshold must reject all differences");

    // All byte pairs, including threshold equality and changes in both
    // directions. Compare against the original division, not a rearrangement.
    motion_luma::RatioGate gate{};
    std::vector<float> thresholds = {1.05f, 1.3f, 2.0f, 1.05f, 0.0f, 255.0f, 256.0f,
                                     127.0f / 93.0f, 255.0f / 256.0f};
    for (int i = 0; i < 64; ++i) {
        thresholds.push_back(static_cast<float>(rng() % 256) / (1 + rng() % 256));
    }
    for (float threshold : thresholds) {
        gate.prepare(threshold);
        gate.prepare(threshold);  // warm cache
        for (int a = 0; a < 256; ++a) {
            for (int b = 0; b < 256; ++b) {
                const float ratio = static_cast<float>(std::max(a, b)) / (std::min(a, b) + 1);
                require(gate.passes(a, b) == !(ratio < threshold), "Luma ratio gate mismatch");
            }
        }
    }

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
    // Exercise the actual SIMD implementation over all 256^3 RGB triples.
    for (int r = 0; r < 256; ++r) {
        for (int g = 0; g < 256; ++g) {
            for (int b = 0; b < 256; b += 16) {
                uint8_t blue[16], actual[16];
                for (int i = 0; i < 16; ++i) blue[i] = static_cast<uint8_t>(b + i);
                uint8x16x3_t channels;
                channels.val[0] = vdupq_n_u8(static_cast<uint8_t>(r));
                channels.val[1] = vdupq_n_u8(static_cast<uint8_t>(g));
                channels.val[2] = vld1q_u8(blue);
                vst1q_u8(actual, motion_luma::luma16(channels));
                for (int i = 0; i < 16; ++i) {
                    require(actual[i] == (r + 2 * g + b + i) / 4, "SIMD luma mismatch");
                }
            }
        }
    }
#endif

    std::cout << "Packed motion history and row gate cases passed\n";
}
