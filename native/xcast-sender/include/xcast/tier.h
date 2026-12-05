#pragma once
#include "xcast/transport.h"

namespace xcast {
struct MediaLoad {
    Micros now{}, queue{}, decodeQueue{}, feedbackAge{}, receiverQueue{}, rateReduced{missingTime};
    Micros jitter{INT64_MAX}, excess{INT64_MAX}, capacityAt{missingTime};
    int target{}, networkBudget{}, frames{}, playbackWindowMs{};
    int64_t encoded{}, capacity{};
    uint64_t rejects{}, expired{}, recoveries{}, decoded{}, feedbackSerial{}, playbackSerial{}, expected{},
        received{};
    bool networkCongested{}, networkHealthy{}, adaptationReady{}, encoderUnresponsive{}, receiverCongested{};
    bool playbackFresh{}, startup{}, settling{}, healthAvailable{};
    double loss{};
    std::optional<Micros> rtt, minimumRtt;
};
struct TierDecision {
    size_t index;
    int bitrate;
    std::string reason;
};
class AdaptiveTier {
  public:
    AdaptiveTier(std::vector<Selection> tiers, Micros now);
    std::optional<TierDecision> observe(const MediaLoad&);
    void applied(const TierDecision&, Micros now);
    TierRatePolicy policy;
    size_t index{};

  private:
    struct Bucket {
        Micros second{missingTime}, valid{}, loss{}, pressure{}, low{}, impaired{}, senderValid{},
            senderHigh{}, senderAge{};
        uint64_t expected{}, received{};
        int64_t capacity{};
        bool stalled{};
        bool bad() const {
            return stalled || impaired >= 500000 || loss >= 500000 || pressure >= 500000;
        }
    };
    std::vector<Selection> tiers_;
    std::array<Bucket, 12> buckets_{};
    std::optional<MediaLoad> previous_;
    std::optional<TierDecision> pending_;
    std::optional<size_t> trial_;
    std::optional<Micros> observation_, healthy_, clean_, senderWatch_, senderClear_;
    Micros lastChange_, warmup_, lastSample_, lastCut_{missingTime}, stalled_{}, reduction_{missingTime},
        trialUntil_{};
    Micros lastDamage_{missingTime}, senderValidAt_{missingTime}, lastDown_{missingTime};
    int64_t downCapacity_{};
    bool constrainNetwork_{}, upgradeUsed_{};
    Bucket& bucket(Micros second);
    int count(Micros now, int seconds, const std::function<bool(const Bucket&)>&) const;
    void beginObservation(Micros now, bool reduce, bool network = false);
    void clearObservation();
    void clearSender();
    bool senderBacklog(const MediaLoad&, Micros elapsed, bool active);
    TierDecision change(size_t next, int budget, const MediaLoad&, const char* reason);
};
// Decoder progress can grant a bounded tail, never extend the original recovery end.
class RecoveryProgress {
  public:
    explicit RecoveryProgress(bool boundedLocalQueue = false) : boundedLocalQueue_(boundedLocalQueue) {}
    void reset() { *this = RecoveryProgress(boundedLocalQueue_); }
    void observe(const Feedback&, Micros now, Micros keySent, bool damaged);
    void observeLocalQueue(size_t frames, Micros completionAge);
    static constexpr Micros localQueueLimit = 500000;
    static Micros capLocalDeadline(Micros enqueued, Micros admitted);
    bool caughtUp(Micros now, size_t frames, Micros completionAge) const;
    std::optional<Micros> burstDeadline(Micros enqueued, Micros now, std::optional<Micros> recovery,
                                        Micros tailCompletion);

  private:
    struct Queue {
        Micros age{INT64_MAX}, at{missingTime}, began{}, fall{};
        int falls{};
        void observe(Micros value, Micros now, bool progressing = true);
        bool drains(Micros now) const;
    } receive_, decode_;
    Micros feedbackAt_{missingTime}, decodedAt_{missingTime};
    std::optional<Micros> localGraceDeadline_;
    bool boundedLocalQueue_{};
};
} // namespace xcast
