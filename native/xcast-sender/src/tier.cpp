#include "xcast/tier.h"
#include <algorithm>

namespace xcast {
AdaptiveTier::AdaptiveTier(std::vector<Selection> tiers, Micros now)
    : tiers_(std::move(tiers)), lastChange_(now), warmup_(now + 3000000), lastSample_(now - 100000) {
    if (tiers_.empty())
        throw std::invalid_argument("Empty tier ladder");
    policy.ceiling = tiers_[0].bitrate;
}
AdaptiveTier::Bucket& AdaptiveTier::bucket(Micros second) {
    auto& b = buckets_[size_t(second % buckets_.size())];
    if (b.second != second) {
        b = {};
        b.second = second;
    }
    return b;
}
int AdaptiveTier::count(Micros now, int seconds, const std::function<bool(const Bucket&)>& match) const {
    int result = 0;
    for (auto& b : buckets_)
        if (b.second >= now / 1000000 - seconds + 1 && b.second <= now / 1000000 && match(b))
            ++result;
    return result;
}
void AdaptiveTier::beginObservation(Micros now, bool reduce, bool network) {
    if (observation_)
        return;
    observation_ = now;
    if (reduce) {
        reduction_ = now;
        constrainNetwork_ = network;
    }
}
void AdaptiveTier::clearObservation() {
    observation_.reset();
    reduction_ = missingTime;
    constrainNetwork_ = false;
    stalled_ = 0;
    lastDamage_ = missingTime;
    for (auto& b : buckets_) {
        b.loss = b.pressure = b.low = b.impaired = 0;
        b.expected = b.received = 0;
        b.stalled = false;
    }
}
void AdaptiveTier::clearSender() {
    if (senderWatch_)
        for (auto& b : buckets_)
            b.senderValid = b.senderHigh = b.senderAge = 0;
    senderWatch_.reset();
    senderClear_.reset();
    senderValidAt_ = missingTime;
}
bool AdaptiveTier::senderBacklog(const MediaLoad& l, Micros elapsed, bool active) {
    if (!active) {
        clearSender();
        return false;
    }
    if (l.now - senderValidAt_ > 1000000)
        clearSender();
    if (l.feedbackAge >= 500000)
        return false;
    senderValidAt_ = l.now;
    if (l.queue <= 100000) {
        if (!senderClear_)
            senderClear_ = l.now;
        if (l.now - *senderClear_ >= 1000000)
            clearSender();
        return false;
    }
    senderClear_.reset();
    if (!senderWatch_) {
        if (l.queue < 500000)
            return false;
        senderWatch_ = l.now;
    }
    auto second = l.now / 1000000;
    auto& current = bucket(second);
    current.senderValid += elapsed;
    current.senderAge += l.queue * elapsed;
    if (l.queue >= 500000)
        current.senderHigh += elapsed;
    Micros valid = 0, high = 0;
    const Bucket *recent = nullptr, *previous = nullptr;
    for (auto& b : buckets_) {
        if (b.second >= second - 9 && b.second <= second) {
            valid += b.senderValid;
            high += b.senderHigh;
        }
        if (b.second == second - 1 && b.senderValid >= 500000)
            recent = &b;
        if (b.second == second - 2 && b.senderValid >= 500000)
            previous = &b;
    }
    return l.now - *senderWatch_ >= 10000000 && valid >= 8000000 && high >= 8000000 && l.queue >= 500000 &&
           recent && previous &&
           recent->senderAge / recent->senderValid >= previous->senderAge / previous->senderValid - 100000 &&
           l.queue >= recent->senderAge / recent->senderValid - 100000;
}
void AdaptiveTier::applied(const TierDecision& d, Micros now) {
    if (!pending_ || d.index != pending_->index)
        return;
    auto old = index;
    index = d.index;
    pending_.reset();
    lastChange_ = now;
    if (index < old) {
        trial_ = old;
        trialUntil_ = now + 10000000;
    } else {
        lastDown_ = now;
        trial_.reset();
    }
    clearSender();
    buckets_ = {};
    observation_.reset();
    reduction_ = missingTime;
    healthy_.reset();
    clean_.reset();
    warmup_ = now + 3000000;
    stalled_ = 0;
    lastDamage_ = missingTime;
    constrainNetwork_ = false;
    policy = {};
    policy.ceiling = tiers_[index].bitrate;
}
TierDecision AdaptiveTier::change(size_t next, int budget, const MediaLoad& l, const char* why) {
    auto& tier = tiers_[next];
    if (next > index)
        downCapacity_ = l.now >= l.capacityAt && l.now - l.capacityAt <= 500000 ? l.capacity : 0;
    TierDecision result{
        next, std::clamp(std::min(tier.bitrate, budget), tier.mode.minimum, tier.mode.maximum), why};
    pending_ = result;
    policy = {};
    policy.observing = true;
    policy.ceiling = tier.bitrate;
    return result;
}
std::optional<TierDecision> AdaptiveTier::observe(const MediaLoad& l) {
    auto now = l.now;
    if (now - lastSample_ < 100000)
        return {};
    auto elapsed = std::min<Micros>(now - lastSample_, 100000);
    bool discontinuous = now - lastSample_ > 500000;
    lastSample_ = now;
    auto old = previous_;
    previous_ = l;
    bool newPlayback = old && old->playbackSerial != l.playbackSerial && l.playbackWindowMs > 0;
    bool decoded = !old || l.decoded > old->decoded;
    bool damaged =
        old && (l.rejects > old->rejects || l.expired > old->expired || l.recoveries > old->recoveries);
    bool producing = l.frames >= std::min(8, tiers_[index].mode.fps) && l.encoded >= 100000;
    if (decoded || !producing || !l.playbackFresh || discontinuous)
        stalled_ = 0;
    bool warmup = now < warmup_ || l.startup;
    if (discontinuous || !producing || l.feedbackAge >= 1000000)
        clearObservation();
    bool senderDelay =
        senderBacklog(l, elapsed, !warmup && !pending_ && producing && l.adaptationReady && !discontinuous);
    if (l.rateReduced > lastCut_) {
        lastCut_ = l.rateReduced;
        if (!warmup && !pending_)
            beginObservation(now, false);
    }
    if (warmup || pending_ || l.feedbackAge >= 500000) {
        healthy_.reset();
        clean_.reset();
        stalled_ = 0;
        policy = {observation_.has_value() || pending_.has_value(), false, constrainNetwork_,
                  tiers_[index].bitrate, reduction_};
        return {};
    }
    auto second = now / 1000000;
    auto& b = bucket(second);
    b.valid += elapsed;
    if (old && old->feedbackSerial != l.feedbackSerial) {
        b.expected += l.expected - std::min(l.expected, old->expected);
        b.received += l.received - std::min(l.received, old->received);
    }
    uint64_t expected = 0, received = 0;
    for (auto& entry : buckets_)
        if (entry.second >= second - 1 && entry.second <= second) {
            expected += entry.expected;
            received += entry.received;
        }
    bool packetLoss = expected >= 100 && (expected - std::min(expected, received)) * 100 > expected * 5;
    if (packetLoss && producing)
        b.loss += elapsed;
    else if (!packetLoss && b.loss < 500000)
        b.loss = 0;
    if (damaged)
        lastDamage_ = now;
    if (newPlayback && !decoded && producing && l.playbackFresh)
        stalled_ += std::min(l.playbackWindowMs, 1000) * 1000;
    b.stalled |= newPlayback && stalled_ >= 1000000;
    if (newPlayback && old && producing && l.playbackFresh && now - lastDamage_ < 1000000) {
        int window = std::min(l.playbackWindowMs, 1000), expectedFrames = l.frames * window / 1000;
        auto delta = l.decoded - std::min(l.decoded, old->decoded);
        if (expectedFrames >= 4 && delta * 100 < uint64_t(expectedFrames) * 60)
            b.impaired += window * 1000;
    }
    if (producing && (l.decodeQueue > 200000 || l.receiverQueue > 100000 || l.encoderUnresponsive))
        b.pressure += elapsed;
    auto& selection = tiers_[index];
    const int floors[]{4000000,2500000,2500000,1200000,selection.mode.mime=="video/hevc" ? 10000000 : 16000000,selection.mode.mime=="video/hevc" ? 6000000 : 10000000,
                       selection.mode.mime=="video/hevc" ? 5000000 : 7000000,selection.mode.mime=="video/hevc" ? 3000000 : 4000000};
    constexpr int widths[]{1920,1920,1280,1280,3840,3840,2560,2560}, heights[]{1080,1080,720,720,2160,2160,1440,1440};
    auto spec = size_t(selection.tier);
    int floor = std::clamp(int(int64_t(floors[spec]) * selection.mode.width * selection.mode.height /
                               (widths[spec] * heights[spec])),
                           selection.mode.minimum, selection.mode.maximum);
    int budget = std::min(l.target, l.networkBudget);
    if (producing && budget < floor)
        b.low += elapsed;
    if (l.now >= l.capacityAt && l.now - l.capacityAt <= 500000) {
        auto& capacityBucket = bucket(l.capacityAt / 1000000);
        capacityBucket.capacity = std::max(capacityBucket.capacity, l.capacity);
    }
    bool emergency = producing && l.playbackFresh && stalled_ >= 2000000;
    Micros low = 0;
    for (auto& entry : buckets_)
        if (entry.second >= second - 9 && entry.second <= second)
            low += entry.low;
    auto bad = [](auto& entry) { return entry.bad(); };
    int bad10 = count(now, 10, bad), bad5 = count(now, 5, bad),
        valid10 = count(now, 10, [](auto& entry) { return entry.valid >= 500000; });
    bool continuous = count(now, 3, bad) >= 2;
    bool currentProblem = producing && (packetLoss || stalled_ >= 1000000 || b.impaired >= 500000 ||
                          l.decodeQueue > 200000 || l.receiverQueue > 100000 || l.encoderUnresponsive);
    bool clean = !damaged && !currentProblem && l.queue < 500000;
    if (!clean || discontinuous)
        clean_.reset();
    else if (!clean_)
        clean_ = now;
    if (observation_ && clean_ && now - *clean_ >= 1000000)
        clearObservation();
    if (!observation_ && currentProblem)
        beginObservation(now, false);
    // A recovered stream keeps its resolution even if its rate budget remains low.
    bool observed = observation_ && now - *observation_ >= 10000000 && valid10 >= 8 &&
                    bad10 >= 8 && bad5 >= 4 && currentProblem;
    bool early = senderDelay;
    if (trial_ && (early || continuous || observed))
        return change(*trial_, budget, l, "upgrade_rollback");
    if (trial_ && now >= trialUntil_) {
        if (valid10 < 8 || bad5 > 0 || budget < floor)
            return change(*trial_, budget, l, "upgrade_unconfirmed");
        trial_.reset();
    }
    if (index + 1 < tiers_.size() && (early || observed) && now - lastChange_ >= 3000000)
        return change(index + 1, budget, l,
                      emergency && observed ? "playback_stalled"
                      : low >= 8000000 && observed ? "quality_floor"
                      : senderDelay    ? "sender_queue_persistent"
                                       : "continuity_after_rate_cut");
    if (observation_ && now - *observation_ >= 5000000 && bad5 >= 4 && currentProblem &&
        (reduction_ == missingTime || (index + 1 == tiers_.size() && now - reduction_ >= 10000000))) {
        reduction_ = now;
        constrainNetwork_ = l.networkCongested || l.receiverCongested;
    }
    bool healthy = l.healthAvailable && l.networkHealthy && l.playbackFresh && !l.settling && producing &&
                   !discontinuous && clean && bad10 == 0 && l.loss < .1 && l.excess < 10000 &&
                   l.jitter < 10000 && l.rtt && l.minimumRtt && *l.rtt <= *l.minimumRtt + 10000 &&
                   l.queue < 10000 && l.receiverQueue < 10000 && l.decodeQueue < 20000;
    if (!healthy)
        healthy_.reset();
    else if (!healthy_)
        healthy_ = now;
    policy = {observation_.has_value(), !observation_ && clean_ && now - *clean_ >= 5000000,
              constrainNetwork_, tiers_[index].bitrate, reduction_};
    if (index > 0 && !upgradeUsed_ && !pending_ && !observation_ && lastDown_ != missingTime &&
        now - lastDown_ >= 60000000 && healthy_ && now - *healthy_ >= 60000000 && downCapacity_ > 0) {
        int64_t required = std::max<int64_t>(int64_t(tiers_[index - 1].bitrate) * 3 / 2, downCapacity_ * 3 / 2);
        if (count(now, 10, [&](auto& entry) { return entry.capacity >= required; }) >= 5) {
            upgradeUsed_ = true;
            return change(index - 1, tiers_[index - 1].bitrate, l, "verified_upgrade_once");
        }
    }
    return {};
}
void RecoveryProgress::Queue::observe(Micros value, Micros now, bool progressing) {
    if (progressing && now - at >= 1 && now - at <= 1000000 && age - value >= 10000) {
        if (!falls)
            began = at;
        falls = std::min(falls + 1, 2);
        fall += age - value;
    } else {
        falls = 0;
        fall = 0;
        began = now;
    }
    age = value;
    at = now;
}
bool RecoveryProgress::Queue::drains(Micros now) const {
    return age <= 150000 || (age <= 500000 && now >= at && now - at <= 1000000 && falls >= 2 &&
                             at - began >= 200000 && fall >= 50000);
}
void RecoveryProgress::observe(const Feedback& f, Micros now, Micros keySent, bool damaged) {
    if (now < keySent)
        return;
    feedbackAt_ = now;
    if (damaged || f.expired) {
        decodedAt_ = missingTime;
        receive_ = {};
        decode_ = {};
        receive_.observe(f.receiveQueueUs, now);
        return;
    }
    receive_.observe(f.receiveQueueUs, now);
    if (f.playbackWindowMs) {
        decode_.observe(f.decodeQueueUs, now, f.decoded > 0);
        if (f.decoded)
            decodedAt_ = now;
    }
}
void RecoveryProgress::observeLocalQueue(size_t frames, Micros completionAge) {
    if (frames <= 3 && completionAge >= 0 && completionAge <= 100000)
        localGraceDeadline_.reset();
}
Micros RecoveryProgress::capLocalDeadline(Micros enqueued, Micros admitted) {
    return std::min(admitted, enqueued + localQueueLimit);
}
bool RecoveryProgress::caughtUp(Micros now, size_t frames, Micros completionAge) const {
    return now >= feedbackAt_ && now - feedbackAt_ <= 500000 && now >= decodedAt_ &&
           now - decodedAt_ <= 1000000 && receive_.age <= 100000 && decode_.age <= 100000 && frames <= 3 &&
           completionAge >= 0 && completionAge <= 100000;
}
std::optional<Micros> RecoveryProgress::burstDeadline(Micros enqueued, Micros now,
                                                      std::optional<Micros> recovery, Micros tail) {
    auto until = recovery ? *recovery + 1000000 : boundedLocalQueue_
        ? localGraceDeadline_.value_or(enqueued + localQueueLimit) : enqueued + 3000000;
    if (now < feedbackAt_ || now - feedbackAt_ > 500000 || now < decodedAt_ || now - decodedAt_ > 1000000 ||
        !receive_.drains(now) || !decode_.drains(now) || now >= until || tail + 5000 > until)
        return {};
    if (boundedLocalQueue_ && !recovery)
        localGraceDeadline_ = until;
    return until;
}
} // namespace xcast
