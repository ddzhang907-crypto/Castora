#pragma once
#include <algorithm>
#include <cstdint>

namespace xcast {
// Callback-only de-clicking. A gap fades the last sample to zero over 2 ms;
// returning audio fades in over 2 ms. Never loop old audio or fabricate AUs.
class PcmConcealment {
public:
    explicit PcmConcealment(uint32_t rate) : ramp_(std::max(1u, rate / 500)) {}
    void skip() {
        if (!playing_) return; // Ordinary fade-in already covers an underrun.
        join_ = ramp_; join_from_[0] = last_[0]; join_from_[1] = last_[1];
    }
    void process(int16_t* data, uint32_t real, uint32_t frames) {
        for (uint32_t i = 0; i < frames; ++i) {
            if (i < real) {
                if (!playing_) { fade_in_ = ramp_; playing_ = true; }
                const uint32_t gain = ramp_ - fade_in_;
                for (uint32_t c = 0; c < 2; ++c) {
                    data[i * 2 + c] = static_cast<int16_t>(static_cast<int32_t>(data[i * 2 + c]) * static_cast<int32_t>(gain) / static_cast<int32_t>(ramp_));
                    if (join_) data[i * 2 + c] = static_cast<int16_t>(
                        (static_cast<int32_t>(join_from_[c]) * static_cast<int32_t>(join_) +
                         static_cast<int32_t>(data[i * 2 + c]) * static_cast<int32_t>(ramp_ - join_)) / static_cast<int32_t>(ramp_));
                    last_[c] = data[i * 2 + c];
                }
                if (fade_in_) --fade_in_;
                if (join_) --join_;
            } else {
                join_ = 0;
                if (playing_) { fade_out_ = ramp_; playing_ = false; }
                if (fade_out_) --fade_out_;
                for (uint32_t c = 0; c < 2; ++c)
                    data[i * 2 + c] = static_cast<int16_t>(last_[c] * static_cast<int32_t>(fade_out_) / static_cast<int32_t>(ramp_));
            }
        }
    }
private:
    const uint32_t ramp_;
    uint32_t fade_in_ = 0, fade_out_ = 0;
    uint32_t join_ = 0;
    int16_t last_[2]{};
    int16_t join_from_[2]{};
    bool playing_ = false;
};
}
