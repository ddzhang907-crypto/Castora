#pragma once
#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <stdexcept>

namespace xcast {
// One producer (audio worker), one consumer (Oboe callback). Producer never overwrites
// unread slots or moves the consumer cursor. Release/acquire protects non-atomic slots.
class PcmRing {
public:
    // Fixed for the lifetime of a stream; storage is allocated before the callback starts.
    const uint32_t capacity;
    // Keep room for an existing playout cushion plus a new network burst.
    // Continuity/container 500ms; interactive 120ms; ultra 60ms; burst tolerant 400ms.
    // These are ceilings, not startup/rebuffer targets.
    static constexpr int64_t max_age_us = 500000;
    static constexpr uint32_t storage = 32768;
    explicit PcmRing(uint32_t sample_rate = 44100, bool adaptive = true, bool catch_up = false,
        bool interactive = false, bool ultra = false, bool tolerate_bursts = false, bool externally_clocked = false)
        : capacity(sample_rate * (externally_clocked ? 30 : tolerate_bursts ? 400 : ultra ? 60 : interactive ? 120 : 500) / 1000), rate_(sample_rate),
          adaptive_(adaptive), catch_up_(catch_up || interactive || ultra || tolerate_bursts),
          interactive_(interactive || ultra), ultra_(ultra), tolerate_bursts_(tolerate_bursts) {
        if (sample_rate != 44100 && sample_rate != 48000) throw std::invalid_argument("Unsupported PCM rate");
    }
    struct Frame { int16_t left, right; uint32_t epoch; int64_t decoded_us, received_us; };
    struct Read {
        uint32_t frames = 0, dropped = 0, catch_up_dropped = 0;
        int64_t max_age_us = 0, max_source_us = 0;
        bool emergency_catch_up = false;
    };
    uint32_t write(const int16_t* data, uint32_t frames, int64_t decoded, int64_t received) {
        const auto w = write_.load(std::memory_order_relaxed);
        const auto available = capacity - (w - read_.load(std::memory_order_acquire));
        const auto count = std::min(frames, available);
        const auto epoch = epoch_.load(std::memory_order_acquire);
        for (uint32_t i = 0; i < count; ++i)
            slots_[(w + i) & (storage - 1)] = {data[i * 2], data[i * 2 + 1], epoch, decoded, received};
        write_.store(w + count, std::memory_order_release);
        return count;
    }
    Read read(int16_t* data, uint32_t count, int64_t now) {
        Read result;
        auto r = read_.load(std::memory_order_relaxed);
        const auto w = write_.load(std::memory_order_acquire);
        const auto epoch = epoch_.load(std::memory_order_acquire);
        if (epoch != seen_epoch_) {
            seen_epoch_ = epoch; started_ = rebuffering_ = false;
            target_frames_.store(0); stable_since_ = now;
            reset_catch_up(now, false);
        }
        // Expire by original arrival as well as decode time: buffering across
        // multiple layers must not multiply the selected profile's local age budget.
        auto stale = [&](const Frame& f) {
            const auto limit = tolerate_bursts_ ? max_age_us : ultra_ ? 60000 : interactive_ ? 150000 : max_age_us;
            return f.epoch != epoch || now < f.decoded_us || now - f.decoded_us > limit ||
                (f.received_us > 0 && now - f.received_us > limit);
        };
        while (r != w && stale(slots_[r & (storage - 1)])) { ++r; ++result.dropped; }
        if (result.dropped) reset_catch_up(now, true);
        // No fixed startup wait on a healthy stream. After starvation, build
        // 20..120ms (interactive 10..40ms) headroom once, rather than playing a few frames
        // and zeroing every callback. An idle tail cannot wait indefinitely.
        if (rebuffering_ && r != w) {
            const auto target = target_frames_.load(std::memory_order_relaxed);
            const auto wait = now - slots_[r & (storage - 1)].decoded_us;
            if (w - r < target && wait < static_cast<int64_t>(target) * 1000000 / rate_) {
                reset_catch_up(now, true);
                read_.store(r, std::memory_order_release); return result;
            }
            rebuffering_ = false;
        }
        if (catch_up_) {
            // Observe the minimum queue AFTER this callback across 1s (interactive 200ms). Fresh
            // batches naturally drain between arrivals; only a persistent floor is excess.
            // Trimming to the instantaneous queue target instead discards jitter headroom
            // on every burst, causing starvation/rebuffer/trim feedback.
            const auto target = target_frames_.load(std::memory_order_relaxed);
            // Interactive 1024-frame AAC arrives every ~21ms, unlike batched container audio.
            // Keep 20ms (or recovered jitter headroom); never retain a startup burst forever.
            const auto keep = std::max(count, std::max(rate_ * (tolerate_bursts_ ? 80 : ultra_ ? 10 : interactive_ ? 20 : 60) / 1000,
                target + rate_ * (tolerate_bursts_ ? 20 : ultra_ ? 5 : interactive_ ? 10 : 20) / 1000));
            const auto high = std::max(keep, std::max(rate_ * (tolerate_bursts_ ? 160 : ultra_ ? 20 : interactive_ ? 40 : 160) / 1000,
                target + rate_ * (tolerate_bursts_ ? 60 : ultra_ ? 10 : interactive_ ? 20 : 60) / 1000));
            const auto remaining = w - r > count ? w - r - count : 0;
            // Near capacity, bypass observation/protection. Batched sources retain 350ms,
            // interactive sources retain 40ms. The producer never overwrites unread PCM.
            // Android playback capture can deliver three 10ms Opus frames together.
            // A 40ms threshold would trim ordinary bursts plus the learned 20ms cushion,
            // creating a trim/starve/rebuffer cycle. Only approach the hard 60ms bound.
            // Burst-tolerant input uses bounded producer retry at capacity. A fresh
            // batch plus learned headroom is not stale backlog, even near capacity:
            // clipping it makes the next arrival late and starts another starvation.
            // Persistent floor observation and the original-arrival age bound remain.
            const auto emergency_keep = std::max(count, rate_ * (ultra_ ? 35 : interactive_ ? 40 : 350) / 1000);
            if (!tolerate_bursts_ && w - r > std::max(emergency_keep, rate_ * (ultra_ ? 55 : interactive_ ? 100 : 450) / 1000)) {
                result.catch_up_dropped = w - r - emergency_keep;
                r += result.catch_up_dropped;
                result.dropped += result.catch_up_dropped;
                result.emergency_catch_up = true;
                reset_catch_up(now, true);
            } else if (now >= catch_up_after_) {
                if (observing_since_ == 0 || now < observing_since_) {
                    observing_since_ = now;
                    minimum_queued_ = remaining;
                } else {
                    minimum_queued_ = std::min(minimum_queued_, remaining);
                    if (now - observing_since_ >= (tolerate_bursts_ ? 1000000 : ultra_ ? 100000 : interactive_ ? 200000 : 1000000)) {
                        if (minimum_queued_ > high) {
                            result.catch_up_dropped = minimum_queued_ - keep;
                            r += result.catch_up_dropped;
                            result.dropped += result.catch_up_dropped;
                        }
                        reset_catch_up(now, result.catch_up_dropped != 0);
                    }
                }
            }
        }
        while (r != w && result.frames < count) {
            const auto& frame = slots_[r & (storage - 1)];
            ++r;
            const auto age = now - frame.decoded_us;
            if (stale(frame)) { ++result.dropped; continue; }
            data[result.frames * 2] = frame.left;
            data[result.frames * 2 + 1] = frame.right;
            ++result.frames;
            result.max_age_us = std::max(result.max_age_us, age);
            if (frame.received_us > 0 && now >= frame.received_us)
                result.max_source_us = std::max(result.max_source_us, now - frame.received_us);
        }
        if (result.frames) started_ = true;
        if (result.frames < count) reset_catch_up(now, true);
        if (adaptive_ && started_ && result.frames < count && !rebuffering_) {
            target_frames_.store(std::min(rate_ * (tolerate_bursts_ ? 120 : ultra_ ? 20 : interactive_ ? 40 : 120) / 1000,
                std::max(rate_ * (tolerate_bursts_ ? 40 : interactive_ ? 10 : 20) / 1000, target_frames_.load() + rate_ * 10 / 1000)));
            starvations_.fetch_add(1); rebuffering_ = true; stable_since_ = now;
        } else if (!rebuffering_ && result.frames == count && now - stable_since_ > 10000000) {
            const auto target = target_frames_.load();
            target_frames_.store(target > rate_ / 100 ? target - rate_ / 100 : 0);
            stable_since_ = now;
        }
        read_.store(r, std::memory_order_release);
        return result;
    }
    void flush() { epoch_.fetch_add(1, std::memory_order_acq_rel); }
    uint32_t target_frames() const { return target_frames_.load(); }
    uint32_t starvations() const { return starvations_.load(); }
    uint32_t queued() const {
        // Called by producer only. Consumer can only reduce this snapshot.
        const auto w = write_.load(std::memory_order_relaxed);
        return w - read_.load(std::memory_order_acquire);
    }
private:
    // Callback-owned state; no new locks, allocations or producer cursor writes.
    void reset_catch_up(int64_t now, bool protect) {
        if (!catch_up_) return;
        observing_since_ = 0;
        minimum_queued_ = 0;
        catch_up_after_ = now + (protect ? (tolerate_bursts_ ? 2000000 : interactive_ ? 500000 : 2000000) : 0);
    }
    static_assert(std::atomic<uint32_t>::is_always_lock_free, "Callback requires lock-free counters");
    std::array<Frame, storage> slots_{}; // Also preserves indexing across uint32 wrap.
    const uint32_t rate_;
    const bool adaptive_;
    const bool catch_up_;
    const bool interactive_;
    const bool ultra_;
    const bool tolerate_bursts_;
    uint32_t seen_epoch_ = 0;
    bool started_ = false, rebuffering_ = false;
    int64_t stable_since_ = 0;
    int64_t observing_since_ = 0, catch_up_after_ = 0;
    uint32_t minimum_queued_ = 0;
    std::atomic<uint32_t> target_frames_{0}, starvations_{0};
    alignas(64) std::atomic<uint32_t> read_{0};
    alignas(64) std::atomic<uint32_t> write_{0};
    std::atomic<uint32_t> epoch_{1};
};
}
