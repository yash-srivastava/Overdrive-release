#ifndef TRACKER_RGB_H
#define TRACKER_RGB_H

#include <stdint.h>
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

// Exact legacy luma approximation: (R + 2*G + B) >> 2. Input rows may
// belong to a larger RGB mosaic; the output is always tightly packed.
static inline void trackerRgbToGray(const uint8_t* rgb, uint8_t* gray,
                                    int width, int height, int rgbStride) {
    for (int y = 0; y < height; ++y) {
        const uint8_t* src = rgb + y * rgbStride;
        uint8_t* dst = gray + y * width;
        int x = 0;
#if defined(__ARM_NEON) || defined(__ARM_NEON__)
        for (; x + 16 <= width; x += 16) {
            const uint8x16x3_t p = vld3q_u8(src + x * 3);
            const uint8x16_t rb = vhaddq_u8(p.val[0], p.val[2]);
            vst1q_u8(dst + x, vhaddq_u8(rb, p.val[1]));
        }
#endif
        for (; x < width; ++x) {
            const uint8_t* p = src + x * 3;
            dst[x] = static_cast<uint8_t>((p[0] + 2 * p[1] + p[2]) >> 2);
        }
    }
}

#endif // TRACKER_RGB_H
