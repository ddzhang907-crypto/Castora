#pragma once
#include <algorithm>
#include <cstdint>
#include <span>
#include <stdexcept>
#include <vector>

namespace xcast::windows {
// Center-aligned bilinear scaling with cached fixed-point coordinates. Unlike
// StretchBlt(HALFTONE), this never waits on a second GDI operation per frame.
class BgraScaler {
    struct Axis {
        int first, second, fraction;
    };
    int sourceWidth_, sourceHeight_, width_, height_;
    std::vector<Axis> x_, y_;
    static std::vector<Axis> axis(int source, int target) {
        std::vector<Axis> result;
        result.reserve(target);
        for (int i = 0; i < target; ++i) {
            auto position = std::clamp<int64_t>(((int64_t(i) * 2 + 1) * source * 128) / target - 128, 0,
                                                int64_t(source - 1) * 256);
            int first = int(position / 256);
            result.push_back({first, std::min(first + 1, source - 1), int(position % 256)});
        }
        return result;
    }

  public:
    BgraScaler(int sourceWidth, int sourceHeight, int width, int height)
        : sourceWidth_(sourceWidth), sourceHeight_(sourceHeight), width_(width), height_(height) {
        if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0 || height <= 0)
            throw std::invalid_argument("Invalid scale dimensions");
        x_ = axis(sourceWidth, width);
        y_ = axis(sourceHeight, height);
    }
    void scale(std::span<const uint8_t> source, std::span<uint8_t> target) const {
        if (source.size() < size_t(sourceWidth_) * sourceHeight_ * 4 ||
            target.size() < size_t(width_) * height_ * 4)
            throw std::invalid_argument("Short scale buffer");
        for (int y = 0; y < height_; ++y) {
            const auto &row = y_[y];
            auto a = source.data() + size_t(row.first) * sourceWidth_ * 4;
            auto b = source.data() + size_t(row.second) * sourceWidth_ * 4;
            auto out = target.data() + size_t(y) * width_ * 4;
            for (int x = 0; x < width_; ++x) {
                const auto &col = x_[x];
                for (int c = 0; c < 3; ++c) {
                    int top =
                        a[col.first * 4 + c] * (256 - col.fraction) + a[col.second * 4 + c] * col.fraction;
                    int bottom =
                        b[col.first * 4 + c] * (256 - col.fraction) + b[col.second * 4 + c] * col.fraction;
                    out[x * 4 + c] =
                        uint8_t((top * (256 - row.fraction) + bottom * row.fraction + 32768) >> 16);
                }
                out[x * 4 + 3] = 255;
            }
        }
    }
};
// Top-down BGRA to BT.709 limited-range NV12. Chroma is averaged over each 2x2 block.
inline void bgraToNv12(std::span<const uint8_t> bgra, int width, int height, int stride,
                       std::span<uint8_t> nv12) {
    if (width <= 0 || height <= 0 || (width & 1) || (height & 1) || stride < width * 4 ||
        bgra.size() < size_t(stride) * height || nv12.size() < size_t(width) * height * 3 / 2)
        throw std::invalid_argument("Invalid BGRA/NV12 dimensions");
    auto clamp = [](int value) { return uint8_t(std::clamp(value, 0, 255)); };
    for (int y = 0; y < height; y += 2)
        for (int x = 0; x < width; x += 2) {
            int red = 0, green = 0, blue = 0;
            for (int dy = 0; dy < 2; ++dy)
                for (int dx = 0; dx < 2; ++dx) {
                    auto p = bgra.data() + size_t(y + dy) * stride + (x + dx) * 4;
                    int b = p[0], g = p[1], r = p[2];
                    nv12[size_t(y + dy) * width + x + dx] =
                        clamp(((47 * r + 157 * g + 16 * b + 128) >> 8) + 16);
                    red += r;
                    green += g;
                    blue += b;
                }
            red = (red + 2) / 4;
            green = (green + 2) / 4;
            blue = (blue + 2) / 4;
            auto uv = size_t(width) * height + size_t(y / 2) * width + x;
            nv12[uv] = clamp(((-26 * red - 86 * green + 112 * blue + 128) >> 8) + 128);
            nv12[uv + 1] = clamp(((112 * red - 102 * green - 10 * blue + 128) >> 8) + 128);
        }
}
} // namespace xcast::windows
