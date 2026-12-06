// Host CPU-only benchmark, built with the same JNI headers as DashcamColumnsTest.
// Define OD_COMPOSITOR_SOURCE to an alternate source file for a baseline run.
#ifndef OD_COMPOSITOR_SOURCE
#define OD_COMPOSITOR_SOURCE "../../../app/src/main/cpp/camera/CpuMosaicCompositor.cpp"
#endif
#include OD_COMPOSITOR_SOURCE
#include <cstdio>
#include <random>

namespace {
struct Frame {
    std::vector<uint8_t> y, uv;
    odcpu::Planes planes;

    Frame(int w, int h) : y(w * h), uv(w * h / 2) {
        std::mt19937 rng(47);
        for (auto& x : y) x = (uint8_t) rng();
        for (auto& x : uv) x = (uint8_t) rng();
        planes = {y.data(), uv.data(), uv.data() + 1, y.size(), uv.size(), uv.size() - 1,
                  w, w, 2};
    }
};
}

int main(int argc, char** argv) {
    const bool gridOnly = argc == 2 && strcmp(argv[1], "grid") == 0;
    Frame strip(2560, 480), windshield(1280, 720), dst(1920, 1080);
    const char* names[] = {"grid", "dashcam", "windshield", "dewarped dashcam",
                           "dewarped windshield", "2560x1920 dewarped dashcam",
                           "2560x1920 dashcam", "dewarped grid",
                           "2560x1920 dewarped grid", "2560x1920 scaled grid"};
    constexpr int frames = 80;
    for (int mode = 0; mode < 10; mode++) {
        const bool grid = mode == 0 || mode >= 7;
        if (gridOnly && !grid) continue;
        const bool large = mode == 5 || mode == 6 || mode >= 8;
        const bool mildDewarp = mode == 5 || mode == 8;
        const bool strongDewarp = mode == 3 || mode == 4 || mode == 7;
        const int stripW = mode == 9 ? 4096 : 5120;
        Frame largeStrip(large ? stripW : 2, large ? 960 : 2);
        Frame largeDst(large ? 2560 : 2, large ? 1920 : 2);
        Frame& output = large ? largeDst : dst;
        odcpu::RemapSource sr = large ? odcpu::RemapSource{largeStrip.planes, stripW, 960}
                                      : odcpu::RemapSource{strip.planes, 2560, 480};
        odcpu::RemapSource wr = {windshield.planes, 1280, 720};
        odcpu::RemapSpec p = {large ? 2560 : 1920, large ? 1920 : 1080,
                              grid ? 0 : 1, {0.f, .25f, .5f, .75f},
                              mildDewarp ? .12f : strongDewarp ? .3f : 0.f,
                              mildDewarp ? .04f : strongDewarp ? .07f : 0.f, .75f,
                              mode == 2 || mode == 4, .12f, .7f};
        for (int i = 0; i < 5; i++) {
            if (odcpu::remapGrid(p, sr, &wr, output.planes, 16)) return 1;
        }
        timespec a, b;
        clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &a);
        const auto start = odcpu::nowNs();
        for (int i = 0; i < frames; i++) {
            if (odcpu::remapGrid(p, sr, &wr, output.planes, 16)) return 1;
        }
        const auto stop = odcpu::nowNs();
        clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &b);
        uint64_t checksum = 0;
        for (auto x : output.y) checksum = checksum * 31 + x;
        for (auto x : output.uv) checksum = checksum * 31 + x;
        std::printf("%s: CPU %.3f ms/frame, wall %.3f ms/frame, checksum %llu\n",
                    names[mode], ((b.tv_sec - a.tv_sec) * 1e9 + b.tv_nsec - a.tv_nsec) / (frames * 1e6),
                    (stop - start) / (frames * 1e6), (unsigned long long) checksum);
    }
}
