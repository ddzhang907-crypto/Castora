#pragma once
#include "xcast/core.h"
#include <limits>

namespace xcast {
inline constexpr Micros missingTime = std::numeric_limits<Micros>::min() / 4;
struct PacketTiming {
    double trend{};
    Micros excess{}, firstSent{}, lastSent{}, deliveryLastSent{missingTime}, jitter{}, growth{}, window{};
    int64_t acknowledged{}, delivery{};
    size_t samples{};
    int64_t sentBps{}; // Actual original packet bytes in the same send interval as the ACK window.
};
// Mirrors CongestionFeedback.kt: original send times, deduplicated ACKs, independent clocks.
class PacketFeedbackTracker {
  public:
    void sent(const RtpPacket&, Micros now);
    std::optional<PacketTiming> feedback(const Feedback&, Micros now);
    void beginObservation(Micros now);

  private:
    struct Sent {
        Micros at;
        size_t bytes;
        bool received{};
    };
    struct Point {
        Micros send, receive;
        size_t bytes;
    };
    std::map<uint64_t, Sent> sent_;
    std::deque<std::pair<uint64_t, Micros>> order_;
    std::deque<Point> points_;
    std::deque<std::pair<double, double>> trend_;
    std::deque<std::pair<Micros, Micros>> baseline_;
    std::optional<int64_t> anchor_;
    std::optional<Point> previous_, trainFirst_, trainLast_;
    Micros observeAfter_{missingTime}, groupAt_{missingTime}, deliveryLast_{missingTime},
        newest_{missingTime};
    double accumulated_{}, smoothed_{};
    int64_t trainBytes_{}, delivery_{};
    int trainPackets_{};
};
class TransportWindow {
  public:
    void add(Micros now, Micros value);
    Micros percentile(Micros now, int percent) const;

  private:
    std::array<std::pair<Micros, Micros>, 256> samples_{};
    size_t cursor_{}, size_{};
};
enum class TransportBudget { Normal, Tolerant, Weak };
Micros assemblyTime(TransportBudget);
Micros receiverTime(TransportBudget);
Micros sendTime(TransportBudget, Micros jitter);
class TransportPolicy {
  public:
    TransportBudget select(TransportBudget current, Micros now, Micros assembly, Micros send, Micros jitter,
                           bool healthy, bool pressure);

  private:
    std::optional<Micros> healthySince_;
};
class ShortFecEncoder {
  public:
    explicit ShortFecEncoder(uint32_t ssrc) : ssrc_(ssrc) {}
    std::optional<RtpPacket> offer(const RtpPacket&, Micros now);
    void clear() {
        block_.clear();
    }

  private:
    uint32_t ssrc_, timestamp_{};
    uint16_t sequence_{}, next_{};
    Micros began_{};
    std::vector<Bytes> block_;
};
class RepairBudget {
  public:
    void source(size_t bytes, Micros now);
    bool allow(size_t bytes, Micros now);

  private:
    double credit_{};
    Micros at_{missingTime};
};
struct TierRatePolicy {
    bool observing{}, recoveryAllowed{}, constrainNetwork{};
    int ceiling{INT32_MAX};
    Micros reduction{missingTime};
};
// Network budget is video-equivalent; wire pacing adds audio and 25% overhead once.
class RealtimeController {
  public:
    RealtimeController(const Selection&, uint32_t generation, Micros now, int audio, bool adaptive);
    bool feedback(const Feedback&, Micros now, std::optional<Micros> rtt);
    void timing(const PacketTiming&, Micros now);
    std::optional<RateDecision> tick(Micros now, Micros queue, int frames, int64_t encodedBps);
    void update(const Selection&, uint32_t generation, int audio, bool videoChanged, Micros now);
    int pacing(Micros now, bool catchUp);
    void tierPolicy(TierRatePolicy policy) {
        tier_ = policy;
    }
    int bitrate{}, networkBudget{}, validated{};
    bool healthy{}, networkCongested{}, receiverCongested{}, adaptationReady{};
    Micros adjustedAt{missingTime}, capacityAt{missingTime};
    int64_t capacity{};
    std::optional<Micros> rtt, minimumRtt;
    std::string reason{"startup"};
    double loss() const;
    Micros feedbackAge(Micros now) const {
        return std::max<Micros>(0, now - feedbackAt_);
    }
    Micros excess() const {
        return timing_ ? timing_->excess : 0;
    }
    std::string diagnostic(Micros now) const {
        return "ccfbAgeUs=" + std::to_string(now - timingAt_) +
            " networkExcessUs=" + std::to_string(excess()) +
            " acknowledgedBps=" + std::to_string(timing_ ? timing_->acknowledged : 0) +
            " offeredBps=" + std::to_string(timing_ ? timing_->sentBps : 0) +
            " rttWatchUs=" + std::to_string(rttPressure_ ? now - *rttPressure_ : 0) +
            " encoderTarget=" + std::to_string(bitrate) + " networkBudget=" + std::to_string(networkBudget);
    }
    Micros ingressQueue() const {
        return ingress_ ? ingress_->ingressQueueUs : 0;
    }
    Micros decodeQueue(Micros now) const {
        return now - playbackAt_ < 1000000 ? decodeQueue_ : 0;
    }
    bool settling(Micros now) const {
        return now < settleUntil_;
    }

  private:
    uint32_t generation_, sequence_{};
    int minimum_, maximum_, audio_, recoveryCeiling_, confirmedPacing_{}, probeBudget_{};
    bool adaptive_, seen_{}, newIngress_{}, newTiming_{}, newRtt_{}, videoStarted_{};
    std::optional<Feedback> ingress_;
    std::optional<PacketTiming> timing_;
    std::optional<TierRatePolicy> tier_;
    std::optional<int> probeRollback_;
    std::optional<Micros> receiverBad_, encoderPressure_, bad_, severe_, deep_, healthySince_, rttPressure_;
    int receiverSamples_{}, overflowSamples_{}, badSamples_{}, severeSamples_{};
    Micros feedbackAt_, timingAt_, deliveryAt_, tickAt_, warmupUntil_, settleUntil_, timeoutCutAt_,
        observationAt_;
    Micros ingressAt_{missingTime}, lastTimingSend_{missingTime}, playbackAt_{missingTime},
        rttAt_{missingTime};
    Micros previousQueue_{}, decodeQueue_{}, encoderHold_{}, pacingConfirmedAt_{missingTime};
    Micros pacingProbeUntil_{}, pacingProbeAfter_{}, probeAfter_{}, rateRecoveryAfter_{},
        handledReduction_{missingTime};
    std::deque<std::pair<Micros, Feedback>> reports_;
    std::deque<std::pair<Micros, Micros>> rtts_;
    // Independent RR evidence survives gaps in CCFB, but never a rate/track change.
    std::deque<std::pair<Micros, bool>> delayReports_;
    void resetEvidence();
    Micros responseWindow() const;
    std::optional<RateDecision> adjust(int target, Micros now, const char* why, Micros wait,
                                       bool increase = false);
};
} // namespace xcast
