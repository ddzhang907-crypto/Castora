#pragma once
#include "xcast/protocol.h"
#include <algorithm>
#include <array>

namespace xcast {
// Passive, single-owner diagnostics. No remote clock arithmetic or scheduling decisions.
class LatencyWindow {
    std::array<Micros, 512> samples_{};
    size_t cursor_{}, size_{};
  public:
    void add(Micros value) {
        if (value < 0) return;
        samples_[cursor_] = value;
        cursor_ = (cursor_ + 1) % samples_.size();
        size_ = std::min(size_ + 1, samples_.size());
    }
    std::string summary() const {
        if (!size_) return "unknown";
        auto sorted = samples_;
        std::sort(sorted.begin(), sorted.begin() + size_);
        auto p = [&](size_t percent) { return std::to_string(sorted[(size_ * percent + 99) / 100 - 1]); };
        return "n=" + std::to_string(size_) + ",p50=" + p(50) + ",p95=" + p(95) +
               ",p99=" + p(99) + ",max=" + std::to_string(sorted[size_ - 1]);
    }
};
struct VideoTiming {
    Micros captureBegin{}, captureReady{}, submitted{}, encoded{}, queued{};
};
class VideoEncodeLatency {
    struct Pending { Micros pts{-1}; VideoTiming timing; };
    std::array<Pending, 128> pending_{};
    size_t cursor_{};
    uint64_t unmatched_{};
    LatencyWindow capture_, encode_, total_;
  public:
    void input(Micros pts, Micros begin, Micros ready, Micros submitted) {
        pending_[cursor_] = {pts, {begin, ready, submitted}};
        cursor_ = (cursor_ + 1) % pending_.size();
    }
    VideoTiming output(Micros pts, Micros at) {
        for (auto &entry : pending_) if (entry.pts == pts && pts >= 0) {
            auto timing = entry.timing;
            entry.pts = -1;
            if (timing.captureBegin <= timing.captureReady && timing.captureReady <= timing.submitted &&
                timing.submitted <= at) {
                timing.encoded = at;
                capture_.add(timing.captureReady - timing.captureBegin);
                encode_.add(at - timing.submitted);
                total_.add(at - timing.captureBegin);
                return timing;
            }
            break;
        }
        ++unmatched_;
        return {};
    }
    std::string summary() const {
        return "capturePrepareUs=[" + capture_.summary() + "] encodeUs=[" + encode_.summary() +
               "] captureToEncodedUs=[" + total_.summary() + "] unmatched=" + std::to_string(unmatched_);
    }
};
class VideoSendLatency {
    LatencyWindow outputPrepare_, queue_, packetize_, firstWait_, span_, total_, rtt_;
    // PTS is quantized to the receiver's RTP-derived microseconds, for identity only.
    std::optional<std::array<Micros, 4>> key_;
  public:
    void rtt(Micros value) { rtt_.add(value); }
    void sent(const VideoTiming &t, Micros dequeued, Micros begin, Micros first, Micros last,
              Micros framePtsUs, bool key) {
        if (t.captureBegin <= 0 || t.encoded < t.captureBegin || t.queued < t.encoded ||
            dequeued < t.queued || begin < dequeued || first < begin || last < first) return;
        outputPrepare_.add(t.queued - t.encoded);
        queue_.add(dequeued - t.queued);
        packetize_.add(begin - dequeued);
        firstWait_.add(first - begin);
        span_.add(last - first);
        total_.add(last - t.captureBegin);
        if (key) key_ = {{framePtsUs, first - t.captureBegin, last - t.captureBegin, last - first}};
    }
    std::string summary() const {
        auto result = "outputPrepareUs=[" + outputPrepare_.summary() + "] sendQueueUs=[" + queue_.summary() +
            "] packetizeUs=[" + packetize_.summary() + "] firstPacketWaitUs=[" + firstWait_.summary() +
            "] sendSpanUs=[" + span_.summary() + "] captureToSendUs=[" + total_.summary() +
            "] rttUs=[" + rtt_.summary() + "] lastKeyFrame=[";
        if (key_) result += "ptsUs=" + std::to_string((*key_)[0]) +
            ",captureToFirstSendUs=" + std::to_string((*key_)[1]) +
            ",captureToSendUs=" + std::to_string((*key_)[2]) + ",sendSpanUs=" + std::to_string((*key_)[3]);
        else result += "unknown";
        return result + "]";
    }
};
} // namespace xcast
