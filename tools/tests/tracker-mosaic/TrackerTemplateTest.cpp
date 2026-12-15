// Build with texture_tracker.cpp and HAVE_OPENCV=0 or the app's OpenCV imgproc/core.
#include "texture_tracker.h"

#include <algorithm>
#include <array>
#include <cassert>
#include <cstdio>
#include <random>
#include <vector>

#if HAVE_OPENCV
#include <opencv2/imgproc.hpp>
#endif

struct Box {
    int x, y, w, h;
};

using Template = std::array<uint8_t, TRACKER_TEMPLATE_SIZE * TRACKER_TEMPLATE_SIZE>;

// The expected rectangles below are explicit. The reference converts the full
// frame and passes a strided submatrix to the same OpenCV interpolation.
static Template fullFrameReference(const std::vector<uint8_t>& rgb, int width, int height,
                                   const Box& core) {
    Template result{};
    if (core.w == 0 || core.h == 0) {
        result.fill(128);
        return result;
    }

    std::vector<uint8_t> gray(width * height);
    for (size_t i = 0; i < gray.size(); i++) {
        gray[i] = (rgb[i * 3] + 2 * rgb[i * 3 + 1] + rgb[i * 3 + 2]) / 4;
    }

#if HAVE_OPENCV
    cv::Mat source(height, width, CV_8UC1, gray.data());
    cv::Mat roi = source(cv::Rect(core.x, core.y, core.w, core.h));
    cv::Mat target(TRACKER_TEMPLATE_SIZE, TRACKER_TEMPLATE_SIZE, CV_8UC1, result.data());
    cv::resize(roi, target, target.size(), 0, 0, cv::INTER_LINEAR);
#else
    for (int y = 0; y < TRACKER_TEMPLATE_SIZE; y++) {
        for (int x = 0; x < TRACKER_TEMPLATE_SIZE; x++) {
            const int sx = core.x + x * core.w / TRACKER_TEMPLATE_SIZE;
            const int sy = core.y + y * core.h / TRACKER_TEMPLATE_SIZE;
            result[y * TRACKER_TEMPLATE_SIZE + x] = gray[sy * width + sx];
        }
    }
#endif
    return result;
}

static void checkTemplate(const TrackedObject& track, const Template& expected) {
    assert(std::equal(expected.begin(), expected.end(), track.templateData));
}

static void checkGeometry(int width, int height, const Box& box, const Box& core) {
    std::mt19937 rng(6591);
    std::vector<uint8_t> rgb(width * height * 3);
    std::generate(rgb.begin(), rgb.end(), [&] { return rng(); });

    TrackerState state{};
    tracker_init(&state);
    const int slot = tracker_startTrack(&state, rgb.data(), width, height, 2, 0,
                                       box.x, box.y, box.w, box.h, 1000);
    assert(slot >= 0);
    const TrackedObject& track = state.tracks[slot];
    const Template first = fullFrameReference(rgb, width, height, core);
    checkTemplate(track, first);

    std::generate(rgb.begin(), rgb.end(), [&] { return rng(); });
    checkTemplate(track, first); // producer reuse leaves the seeded template owned by the track
    tracker_refreshTemplate(&state, rgb.data(), width, height, 2, box.x, box.y, box.w, box.h, 4000);
    const Template second = fullFrameReference(rgb, width, height, core);
    checkTemplate(track, second);
    assert(track.active && track.quadrant == 2 && track.startTimeMs == 1000);
    assert(track.lastUpdateMs == 4000 && track.lastYoloTimeMs == 4000);
    assert(track.x == box.x && track.y == box.y && track.w == box.w && track.h == box.h);
    std::fill(rgb.begin(), rgb.end(), 0);
    checkTemplate(track, second);
}

static void checkOversizedFrame() {
    TrackerState state{};
    tracker_init(&state);
    const uint8_t pixel[] = {17, 81, 137};
    const int slot = tracker_startTrack(&state, pixel, 1, 1, 0, 0, 0, 0, 1, 1, 100);
    assert(slot >= 0);
    Template first;
    first.fill(79);
    checkTemplate(state.tracks[slot], first);

    // Both entry points keep the existing template for frames above the area limit.
    // The tiny buffer makes an unintended frame read visible under sanitizers.
    tracker_refreshTemplate(&state, pixel, 320, 241, 0, 0, 0, 100, 100, 400);
    checkTemplate(state.tracks[slot], first);
    assert(state.tracks[slot].lastUpdateMs == 400);
    assert(tracker_startTrack(&state, pixel, 320, 241, 0, 0, 0, 0, 100, 100, 500) == slot);
    checkTemplate(state.tracks[slot], first);
    assert(state.tracks[slot].startTimeMs == 500);
}

int main() {
    checkGeometry(320, 240, {92, 70, 25, 60}, {95, 79, 19, 42});
    checkGeometry(320, 240, {-20, -18, 40, 30}, {0, 0, 14, 8});
    checkGeometry(320, 240, {303, 224, 34, 41}, {308, 230, 12, 10});
    checkGeometry(320, 240, {317, 237, 20, 20}, {317, 237, 3, 3});
    checkGeometry(320, 240, {20, 31, 2, 1}, {20, 31, 2, 1});
    checkGeometry(320, 240, {860, 400, 55, 120}, {0, 0, 0, 0});
    checkGeometry(320, 240, {20, 31, 0, 7}, {0, 0, 0, 0});
    checkGeometry(320, 240, {0, 0, 320, 240}, {48, 36, 224, 168});
    checkGeometry(37, 27, {5, 4, 22, 17}, {8, 6, 16, 13});
    checkGeometry(1280, 60, {1197, 59, 96, 10}, {1197, 59, 83, 1});
    checkOversizedFrame();
    std::puts("Tracker template pixel, ownership and area guard tests passed.");
}
