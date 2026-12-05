#include "xcast/core.h"
#include <algorithm>

namespace xcast {
void SampleQueue::clearVideoLocked() {
    for (auto& s : video_)
        bytes_ -= s.bytes.size();
    dropped_ += video_.size();
    video_.clear();
    waitingIdr_ = true;
    recoveryDeadline_ = 0;
}
void SampleQueue::clearVideo() {
    std::lock_guard lock(mutex_);
    clearVideoLocked();
}
void SampleQueue::reset(uint32_t video, uint32_t audio, bool adaptive) {
    std::lock_guard lock(mutex_);
    video_.clear();
    audio_.clear();
    bytes_ = 0;
    videoGeneration_ = video;
    audioGeneration_ = audio;
    adaptive_ = adaptive;
    waitingIdr_ = true;
    recoveryDeadline_ = 0;
    dropped_ = 0;
    production_.clear();
}
void SampleQueue::resetAudio(uint32_t gen) {
    std::lock_guard lock(mutex_);
    for (auto& s : audio_)
        bytes_ -= s.bytes.size();
    audio_.clear();
    audioGeneration_ = gen;
}
bool SampleQueue::offer(EncodedSample s, Micros now) {
    std::lock_guard lock(mutex_);
    if (s.bytes.empty() || s.bytes.size() > maxAccessUnit)
        return false;
    s.enqueued = now;
    if (s.track == Track::Audio) {
        if (s.generation != audioGeneration_ || s.bytes.size() > 1184)
            return false;
        while (!audio_.empty() && (audio_.size() >= 6 || now - audio_.front().captured > 100000)) {
            bytes_ -= audio_.front().bytes.size();
            audio_.pop_front();
        }
        if (bytes_ + inflightBytes_ + s.bytes.size() > 8 * 1024 * 1024)
            return false;
        bytes_ += s.bytes.size();
        audio_.push_back(std::move(s));
        return true;
    }
    if (s.generation != videoGeneration_)
        return false;
    production_.push_back({now, s.bytes.size()});
    while (!production_.empty() && (production_.size() > 128 || now - production_.front().at > 1000000))
        production_.pop_front();
    if (s.keyFrame) {
        if (adaptive_ && !video_.empty() && now - video_.front().captured > 150000) {
            // Replace only with an independently decodable IDR. The current AU and
            // audio remain owned, and another IDR cannot slide the recovery deadline.
            auto deadline = recoveryDeadline_;
            clearVideoLocked();
            waitingIdr_ = false;
            recoveryDeadline_ = deadline;
        }
        if (waitingIdr_) {
            clearVideoLocked();
            waitingIdr_ = false;
            recoveryDeadline_ = now + (adaptive_ ? 3000000 : 500000);
        }
    } else if (waitingIdr_) {
        ++dropped_;
        return false;
    }
    auto limit = adaptive_ ? 192u : 16u;
    if (video_.size() >= limit || bytes_ + inflightBytes_ + s.bytes.size() > 8 * 1024 * 1024) {
        clearVideoLocked();
        ++dropped_;
        return false;
    }
    bytes_ += s.bytes.size();
    video_.push_back(std::move(s));
    return true;
}
std::optional<EncodedSample> SampleQueue::take(Micros now) {
    if (auto audio = takeAudio(now))
        return audio;
    std::lock_guard lock(mutex_);
    if (video_.empty() || inflightBytes_)
        return std::nullopt;
    Micros limit = adaptive_ ? 500000 : 200000;
    if (now - video_.front().captured > limit && now > recoveryDeadline_) {
        clearVideoLocked();
        return std::nullopt;
    }
    auto s = std::move(video_.front());
    video_.pop_front();
    bytes_ -= s.bytes.size();
    inflightBytes_ = s.bytes.size();
    return s;
}
void SampleQueue::finishVideo() {
    std::lock_guard lock(mutex_);
    inflightBytes_ = 0;
}
size_t SampleQueue::videoCount() const {
    std::lock_guard lock(mutex_);
    return video_.size() + (inflightBytes_ ? 1 : 0);
}
size_t SampleQueue::videoWireSize(const VideoPacketizer& packetizer, const AvcFormat& parameters) const {
    std::lock_guard lock(mutex_);
    size_t bytes = 0;
    for (const auto& sample : video_)
        bytes += packetizer.wireSize(sample.bytes, sample.keyFrame ? &parameters : nullptr);
    return bytes;
}
std::pair<int, int64_t> SampleQueue::production(Micros now) const {
    std::lock_guard lock(mutex_);
    int frames = 0;
    int64_t bytes = 0;
    for (auto& p : production_)
        if (now >= p.at && now - p.at <= 1000000) {
            ++frames;
            bytes += p.bytes;
        }
    return {frames, bytes * 8};
}
std::optional<EncodedSample> SampleQueue::takeAudio(Micros now) {
    std::lock_guard lock(mutex_);
    while (!audio_.empty()) {
        auto s = std::move(audio_.front());
        audio_.pop_front();
        bytes_ -= s.bytes.size();
        if (now - s.captured <= 100000)
            return s;
    }
    return std::nullopt;
}
size_t SampleQueue::bytes() const {
    std::lock_guard lock(mutex_);
    return bytes_ + inflightBytes_;
}
Micros SampleQueue::age(Micros now) const {
    std::lock_guard lock(mutex_);
    return video_.empty() ? 0 : std::max<Micros>(0, now - video_.front().captured);
}
bool SampleQueue::needsIdr() const {
    std::lock_guard lock(mutex_);
    return waitingIdr_;
}
uint64_t SampleQueue::dropped() const {
    std::lock_guard lock(mutex_);
    return dropped_;
}
void MediaPacer::setRate(int64_t rate) {
    rate_ = std::max<int64_t>(128000, rate);
}
Micros MediaPacer::due(size_t bytes, Micros now) {
    next_ = std::max(next_, now - 5000);
    auto due = std::max(now, next_);
    next_ += int64_t(bytes + 28) * 8000000 / rate_;
    return due;
}
void MediaPacer::reset(Micros now) {
    next_ = now;
}
Micros MediaPacer::completion(size_t bytes, Micros now, int audio) const {
    return std::max(now, std::max(next_, now - 5000) +
                             int64_t(bytes) * 8000000 / std::max<int64_t>(1, rate_ - audio));
}
void RetransmissionCache::expire(Micros now) {
    while (!packets_.empty() &&
           (packets_.front().expires <= now || packets_.size() > 8192 || bytes_ > 4 * 1024 * 1024)) {
        bytes_ -= packets_.front().packet.bytes.size();
        packets_.pop_front();
    }
}
void RetransmissionCache::put(RtpPacket p, Micros now, Micros expiry) {
    expire(now);
    if (p.bytes.size() > 1200)
        return;
    bytes_ += p.bytes.size();
    packets_.push_back({std::move(p), now, expiry, false});
    expire(now);
}
std::optional<RtpPacket> RetransmissionCache::take(uint32_t source, uint16_t sequence, Micros now,
                                                   Micros deliveryBudget) {
    expire(now);
    for (auto i = packets_.rbegin(); i != packets_.rend(); ++i)
        if (i->packet.ssrc == source && i->packet.sequence == sequence) {
            if (i->resent || i->expires <= now + std::max<Micros>(0, deliveryBudget))
                return std::nullopt;
            i->resent = true;
            return i->packet;
        }
    return std::nullopt;
}
void RetransmissionCache::clear() {
    packets_.clear();
    bytes_ = 0;
}
void RateController::reset(const Selection& s, uint32_t gen, Micros now) {
    minimum_ = s.mode.minimum;
    maximum_ = s.bitrate;
    bitrate_ = s.bitrate;
    budget_ = (bitrate_ + 128000) * 5 / 4;
    generation_ = gen;
    sequence_ = 0;
    seen_ = false;
    began_ = lastFeedback_ = lastChange_ = lastDecoded_ = now;
    badSince_ = healthySince_ = queueSince_ = 0;
}
RateDecision RateController::change(int target, const char* reason, bool down) {
    bitrate_ = std::clamp(target, minimum_, maximum_);
    budget_ = (bitrate_ + 128000) * 5 / 4;
    return {bitrate_, budget_, false, down, reason};
}
std::optional<RateDecision> RateController::feedback(const Feedback& f, Micros now, Micros queue) {
    if (!f.hasApp || f.generation != generation_ || (seen_ && unwrap(f.sequence, sequence_, 32) <= sequence_))
        return std::nullopt;
    seen_ = true;
    sequence_ = f.sequence;
    lastFeedback_ = now;
    if (f.decoded)
        lastDecoded_ = now;
    bool loss =
        f.expected > 0 && f.expected > f.received && double(f.expected - f.received) / f.expected > .03;
    bool pressure = f.decodeQueueUs > 50000 || f.ingressQueueUs > 20000 || f.ingressDrops > 0;
    bool bad = loss || pressure || queue > 30000;
    bool severe = queue > 200000 || f.expired > 0;
    if (bad) {
        healthySince_ = 0;
        if (!badSince_)
            badSince_ = now;
        if (now - began_ >= 1500000 && now - lastChange_ >= 500000 && now - badSince_ >= 500000) {
            lastChange_ = now;
            bool down = now - badSince_ >= 10000000;
            return change(int(bitrate_ * (severe ? .75 : .85)),
                          pressure ? "receiver_backlog" : "network_congested", down);
        }
    } else {
        badSince_ = 0;
        if (!healthySince_)
            healthySince_ = now;
        if (now - healthySince_ >= 2000000 && now - lastChange_ >= 2000000 && f.videoBytes > 0 &&
            bitrate_ < maximum_) {
            lastChange_ = now;
            return change(int(bitrate_ * 1.05), "healthy_recovery");
        }
    }
    return std::nullopt;
}
std::optional<RateDecision> RateController::tick(Micros now, Micros queue, bool producing) {
    if (queue >= 500000) {
        if (!queueSince_)
            queueSince_ = now;
    } else if (queue <= 200000)
        queueSince_ = 0;
    if (now - lastChange_ < 1000000)
        return std::nullopt;
    if (producing && (now - lastFeedback_ > 3000000 || now - lastDecoded_ > 3000000)) {
        lastChange_ = now;
        return change(int(bitrate_ * .8), "feedback_timeout");
    }
    if (queueSince_ && now - queueSince_ >= 8000000) {
        lastChange_ = now;
        queueSince_ = now;
        return change(bitrate_, "persistent_send_queue", true);
    }
    return std::nullopt;
}
} // namespace xcast
