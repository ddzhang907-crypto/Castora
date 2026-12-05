#include "alac.hpp"
#include <algorithm>
#include <array>
#include <cstdint>
#include <vector>

namespace castora::airplay {
namespace {
struct Invalid {};
class Bits {
    const unsigned char *bytes_;
    size_t bit_ = 0, end_;

  public:
    Bits(const char *data, size_t size)
        : bytes_(reinterpret_cast<const unsigned char *>(data)), end_(size * 8) {}
    uint32_t take(unsigned n) {
        if (n > 32 || n > end_ - bit_)
            throw Invalid{};
        uint32_t value = 0;
        while (n) {
            unsigned room = 8 - static_cast<unsigned>(bit_ % 8), width = std::min(n, room);
            value = (value << width) | ((bytes_[bit_ / 8] >> (room - width)) & ((1u << width) - 1));
            bit_ += width;
            n -= width;
        }
        return value;
    }
    uint32_t rice(unsigned k, unsigned literalWidth) {
        unsigned q = 0;
        while (q < 9 && take(1))
            ++q;
        if (q == 9)
            return take(literalWidth);
        if (k == 1)
            return q;
        unsigned divisor = (1u << k) - 1;
        unsigned prefix = take(k - 1);
        return q * divisor + (prefix ? 2 * prefix + take(1) - 1 : 0);
    }
};
unsigned log2floor(uint32_t n) {
    unsigned k = 0;
    while (n > 1) {
        n >>= 1;
        ++k;
    }
    return k;
}
int32_t signed_bits(int64_t value, unsigned width) {
    uint32_t sign = 1u << (width - 1), mask = 2 * sign - 1;
    return static_cast<int32_t>((static_cast<uint32_t>(value) & mask) ^ sign) - static_cast<int32_t>(sign);
}
int signOf(int64_t x) { return (x > 0) - (x < 0); }
struct Predictor {
    unsigned type, shift, multiplier;
    std::vector<int32_t> coefficients;
    explicit Predictor(Bits &b) : type(b.take(4)), shift(b.take(4)), multiplier(b.take(3) * 10) {
        unsigned count = b.take(5);
        if ((type != 0 && type != 15) || (!shift && count && count != 31))
            throw Invalid{};
        for (unsigned i = 0; i < count; i++)
            coefficients.push_back(signed_bits(b.take(16), 16));
    }
    std::vector<int32_t> channel(Bits &b, unsigned count, unsigned width) {
        std::vector<int32_t> out(count);
        unsigned history = 10, bias = 0;
        for (unsigned i = 0; i < count;) {
            unsigned code = b.rice(std::min(14u, log2floor(3 + (history >> 9))), width) + bias;
            out[i++] = (code & 1) ? -static_cast<int32_t>((code + 1) / 2) : static_cast<int32_t>(code / 2);
            bias = 0;
            history = code > 65535 ? 65535 : history + code * multiplier - ((history * multiplier) >> 9);
            if (history < 128 && i < count) {
                unsigned k = (history ? 7 - log2floor(history) : 8) + (history + 16) / 64;
                unsigned zeros = b.rice(std::min(k, 14u), 16);
                if (zeros > count - i)
                    throw Invalid{};
                i += zeros;
                history = 0;
                bias = zeros < 65535;
            }
        }
        const unsigned order = static_cast<unsigned>(coefficients.size());
        if (type == 15)
            for (unsigned i = 1; i < count; i++)
                out[i] = signed_bits(int64_t(out[i]) + out[i - 1], width);
        if (!order)
            return out;
        for (unsigned i = 1; i < count; i++) {
            if (i <= order || order == 31) {
                out[i] = signed_bits(int64_t(out[i]) + out[i - 1], width);
                continue;
            }
            int32_t base = out[i - order - 1], error = out[i];
            int64_t sum = int64_t(1) << (shift - 1);
            for (unsigned j = 0; j < order; j++)
                sum += int64_t(out[i - 1 - j] - base) * coefficients[j];
            out[i] = signed_bits(base + (sum >> shift) + error, width);
            const int direction = signOf(error);
            int64_t remainder = error;
            for (unsigned n = order; n && direction * remainder > 0; --n) {
                int diff = base - out[i - n], adjust = signOf(diff) * direction;
                coefficients[n - 1] = signed_bits(coefficients[n - 1] - adjust, 16);
                remainder -= ((int64_t(diff) * adjust) >> shift) * (order - n + 1);
            }
        }
        return out;
    }
};
} // namespace
bool alac_pcm16(const char *data, size_t size, unsigned frames, unsigned channels, std::string &pcm) {
    if (!size || size > 32768 || !frames || frames > 4096 || (channels != 1 && channels != 2))
        return false;
    try {
        Bits b(data, size);
        if (b.take(3) + 1 != channels)
            return false;
        b.take(4);
        if (b.take(12) != 0)
            return false;
        bool explicitSize = b.take(1);
        unsigned lowBits = 8 * b.take(2);
        bool raw = b.take(1);
        unsigned n = explicitSize ? b.take(32) : frames;
        if (!n || n > frames || lowBits > 8)
            return false;
        std::string decoded;
        decoded.reserve(n * channels * 2);
        auto write = [&](int64_t sample) {
            auto u = static_cast<uint16_t>(sample);
            decoded.push_back(static_cast<char>(u));
            decoded.push_back(static_cast<char>(u >> 8));
        };
        if (raw)
            for (unsigned i = 0; i < n * channels; i++)
                write(b.take(16));
        else {
            unsigned shift = b.take(8), weight = b.take(8);
            if (shift > 31 || (channels == 1 && weight))
                return false;
            std::vector<Predictor> coding;
            for (unsigned c = 0; c < channels; ++c)
                coding.emplace_back(b);
            std::vector<uint32_t> low(n * channels);
            if (lowBits)
                for (auto &v : low)
                    v = b.take(lowBits);
            std::array<std::vector<int32_t>, 2> values;
            for (unsigned c = 0; c < channels; ++c)
                values[c] = coding[c].channel(b, n, 16 - lowBits + channels - 1);
            for (unsigned i = 0; i < n; ++i) {
                int64_t left = values[0][i], right = channels == 2 ? values[1][i] : 0;
                if (weight) {
                    int64_t side = right;
                    right = left - ((side * weight) >> shift);
                    left = right + side;
                }
                write(left * (1u << lowBits) + low[i * channels]);
                if (channels == 2)
                    write(right * (1u << lowBits) + low[i * channels + 1]);
            }
        }
        if (b.take(3) != 7)
            return false;
        pcm = std::move(decoded);
        return true;
    } catch (const Invalid &) {
        return false;
    }
}
} // namespace castora::airplay
