#include "xcast/transport.h"
#include <algorithm>
#include <numeric>

namespace xcast {
namespace {
Micros percentile(std::vector<Micros> values, int p) {
    if (values.empty())
        return 0;
    std::sort(values.begin(), values.end());
    return values[(values.size() - 1) * std::clamp(p, 0, 100) / 100];
}
} // namespace
void PacketFeedbackTracker::beginObservation(Micros now) {
    observeAfter_ = now;
    points_.clear();
    trend_.clear();
    previous_.reset();
    accumulated_ = smoothed_ = 0;
    groupAt_ = missingTime;
    trainFirst_.reset();
    trainLast_.reset();
    trainBytes_ = 0;
    trainPackets_ = 0;
    delivery_ = 0;
    newest_ = deliveryLast_ = missingTime;
}
void PacketFeedbackTracker::sent(const RtpPacket& p, Micros now) {
    uint64_t key = (uint64_t(p.ssrc) << 16) | p.sequence;
    auto old = sent_.find(key);
    if (old != sent_.end() && now - old->second.at < 5000000)
        return;
    sent_[key] = {now, p.bytes.size() + 28};
    order_.emplace_back(key, now);
    while (!order_.empty() && (order_.size() > 8192 || now - order_.front().second > 5000000)) {
        auto [expired, time] = order_.front();
        order_.pop_front();
        auto it = sent_.find(expired);
        if (it != sent_.end() && it->second.at == time)
            sent_.erase(it);
    }
}
std::optional<PacketTiming> PacketFeedbackTracker::feedback(const Feedback& f, Micros now) {
    if (f.congestion.empty())
        return {};
    auto stamp = f.congestion.front().timestamp;
    int64_t report = anchor_ ? unwrap(stamp, *anchor_, 32) : stamp;
    if (anchor_ && report < *anchor_)
        return {};
    anchor_ = report;
    std::vector<Point> received;
    for (auto& block : f.congestion) {
        if (block.timestamp != stamp)
            return {};
        for (size_t i = 0; i < block.metrics.size(); ++i) {
            auto metric = block.metrics[i];
            if (!(metric & 0x8000) || (metric & 0x1fff) >= 0x1ffe)
                continue;
            auto it = sent_.find((uint64_t(block.source) << 16) | uint16_t(block.begin + i));
            if (it == sent_.end() || now < it->second.at || now - it->second.at > 5000000 ||
                it->second.received)
                continue;
            auto& item = it->second;
            item.received = true;
            if (item.at >= observeAfter_)
                received.push_back(
                    {item.at, report * 1000000 / 65536 - (metric & 0x1fff) * 1000000LL / 1024, item.bytes});
        }
    }
    if (received.empty())
        return {};
    std::stable_sort(received.begin(), received.end(), [](auto& a, auto& b) { return a.send < b.send; });
    newest_ = std::max(newest_, received.back().send);
    for (auto& point : received) {
        points_.push_back(point);
        if (!trainLast_ || point.send < trainLast_->send || point.send - trainLast_->send > 5000 ||
            point.receive < trainLast_->receive - 2000) {
            trainFirst_ = point;
            trainBytes_ = 0;
            trainPackets_ = 1;
        } else {
            trainBytes_ += point.bytes;
            ++trainPackets_;
        }
        trainLast_ = point;
        auto sendSpan = point.send - trainFirst_->send, receiveSpan = point.receive - trainFirst_->receive;
        if (trainPackets_ >= 32 && sendSpan >= 50000 && receiveSpan >= 50000) {
            delivery_ = trainBytes_ * 8000000 / std::max(sendSpan, receiveSpan);
            deliveryLast_ = point.send;
        }
        if (point.send - groupAt_ >= 5000) {
            if (previous_ && point.send > previous_->send && point.receive >= previous_->receive &&
                point.send - previous_->send < 500000) {
                accumulated_ +=
                    std::clamp<Micros>((point.receive - previous_->receive) - (point.send - previous_->send),
                                       -100000, 100000) /
                    1000.0;
                smoothed_ = .9 * smoothed_ + .1 * accumulated_;
                trend_.emplace_back(point.send / 1000.0, smoothed_);
                while (trend_.size() > 20)
                    trend_.pop_front();
            } else if (previous_) {
                trend_.clear();
                accumulated_ = smoothed_ = 0;
            }
            previous_ = point;
            groupAt_ = point.send;
            baseline_.emplace_back(now, point.receive - point.send);
        }
    }
    std::erase_if(points_, [&](auto& point) { return newest_ - point.send > 500000; });
    while (points_.size() > 2048)
        points_.pop_front();
    while (!baseline_.empty() && (baseline_.size() > 2048 || now - baseline_.front().first > 10000000))
        baseline_.pop_front();
    double mx = 0, my = 0, variance = 0, covariance = 0;
    for (auto [x, y] : trend_) {
        mx += x;
        my += y;
    }
    if (!trend_.empty()) {
        mx /= trend_.size();
        my /= trend_.size();
    }
    for (auto [x, y] : trend_) {
        variance += (x - mx) * (x - mx);
        covariance += (x - mx) * (y - my);
    }
    Micros firstSend = points_.front().send, lastSend = firstSend, firstReceive = points_.front().receive,
           lastReceive = firstReceive;
    int64_t bytes = 0;
    for (auto& p : points_) {
        firstSend = std::min(firstSend, p.send);
        lastSend = std::max(lastSend, p.send);
        firstReceive = std::min(firstReceive, p.receive);
        lastReceive = std::max(lastReceive, p.receive);
        bytes += p.bytes;
    }
    std::vector<Micros> offsets, early, late;
    for (auto& p : points_) {
        auto offset = p.receive - p.send;
        offsets.push_back(offset);
        (p.send <= firstSend + (lastSend - firstSend) / 2 ? early : late).push_back(offset);
    }
    auto current = percentile(offsets, 50), base = current;
    for (auto& p : baseline_)
        base = std::min(base, p.second);
    PacketTiming result;
    result.trend = trend_.size() >= 5 && variance >= .001 ? covariance / variance : 0;
    result.excess = std::max<Micros>(0, current - base);
    result.acknowledged = lastReceive - firstReceive >= 50000
                              ? (bytes - points_.front().bytes) * 8000000 / (lastReceive - firstReceive)
                              : 0;
    result.samples = points_.size();
    result.firstSent = firstSend;
    result.lastSent = received.back().send;
    result.delivery = deliveryLast_ != missingTime && newest_ - deliveryLast_ < 500000 ? delivery_ : 0;
    result.deliveryLastSent = deliveryLast_;
    result.jitter = std::max<Micros>(0, percentile(offsets, 95) - current);
    result.growth = !early.empty() && !late.empty() ? percentile(late, 50) - percentile(early, 50) : 0;
    result.window = lastSend - firstSend;
    if (result.window >= 50000 && !order_.empty() && firstSend >= order_.front().second) {
        int64_t offered = 0;
        for (auto& [key, item] : sent_)
            if (item.at >= firstSend && item.at <= lastSend)
                offered += item.bytes;
        result.sentBps = std::max<int64_t>(0, offered - points_.front().bytes) * 8000000 / result.window;
    }
    return result;
}
void TransportWindow::add(Micros now, Micros value) {
    samples_[cursor_] = {now, value};
    cursor_ = (cursor_ + 1) % samples_.size();
    size_ = std::min(size_ + 1, samples_.size());
}
Micros TransportWindow::percentile(Micros now, int p) const {
    std::vector<Micros> values;
    for (size_t i = 0; i < size_; ++i)
        if (now >= samples_[i].first && now - samples_[i].first <= 2000000)
            values.push_back(samples_[i].second);
    return xcast::percentile(std::move(values), p);
}
Micros assemblyTime(TransportBudget b) {
    return std::array<Micros, 3>{150000, 400000, 800000}.at(size_t(b));
}
Micros receiverTime(TransportBudget b) {
    return std::array<Micros, 3>{400000, 800000, 1500000}.at(size_t(b));
}
Micros sendTime(TransportBudget b, Micros jitter) {
    return assemblyTime(b) - std::clamp<Micros>(jitter, 5000, 100000);
}
TransportBudget TransportPolicy::select(TransportBudget current, Micros now, Micros assembly, Micros send,
                                        Micros jitter, bool healthy, bool pressure) {
    auto required = std::max({Micros(80000), assembly + 20000, send + jitter + 20000});
    auto wanted = required <= 150000   ? TransportBudget::Normal
                  : required <= 400000 ? TransportBudget::Tolerant
                                       : TransportBudget::Weak;
    if (wanted > current) {
        healthySince_.reset();
        return wanted;
    }
    if (!healthy || pressure || wanted >= current) {
        healthySince_.reset();
        return current;
    }
    if (!healthySince_)
        healthySince_ = now;
    if (now - *healthySince_ < 10000000)
        return current;
    healthySince_ = now;
    return TransportBudget(int(current) - 1);
}
std::optional<RtpPacket> ShortFecEncoder::offer(const RtpPacket& p, Micros now) {
    if (p.bytes.size() < 13 || p.bytes.size() > 1172 || p.bytes[0] != 0x80 ||
        ((p.bytes[1] & 127) != 96 && (p.bytes[1] & 127) != 100))
        return {};
    if (!block_.empty() && (now - began_ > 10000 || p.timestamp != timestamp_ || p.sequence != next_))
        block_.clear();
    if (block_.empty()) {
        began_ = now;
        timestamp_ = p.timestamp;
    }
    block_.push_back(p.bytes);
    next_ = uint16_t(p.sequence + 1);
    if (block_.size() < 8)
        return {};
    size_t length = 0;
    uint16_t sizeXor = 0;
    for (auto& b : block_) {
        length = std::max(length, b.size());
        sizeXor ^= uint16_t(b.size());
    }
    Bytes data{0x80, 99};
    auto sequence = sequence_++;
    append16(data, sequence);
    append32(data, timestamp_);
    append32(data, ssrc_);
    append32(data, 0x58434631);
    append32(data, p.ssrc);
    append16(data, uint16_t(next_ - 8));
    data.insert(data.end(), {8, 0});
    append16(data, sizeXor);
    append16(data, uint16_t(length));
    data.resize(28 + length);
    for (auto& b : block_)
        for (size_t i = 0; i < b.size(); ++i)
            data[28 + i] ^= b[i];
    block_.clear();
    return RtpPacket{std::move(data), sequence, ssrc_, timestamp_};
}
void RepairBudget::source(size_t bytes, Micros now) {
    if (now - at_ > 250000)
        credit_ = 0;
    at_ = now;
    credit_ = std::min(16384.0, credit_ + (bytes + 28) * .15 / .85);
}
bool RepairBudget::allow(size_t bytes, Micros now) {
    if (now - at_ > 250000 || credit_ < bytes + 28)
        return false;
    credit_ -= bytes + 28;
    return true;
}

RealtimeController::RealtimeController(const Selection& s, uint32_t generation, Micros now, int audio,
                                       bool adaptive)
    : generation_(generation), minimum_(s.mode.minimum), maximum_(s.mode.maximum), audio_(audio),
      recoveryCeiling_(s.bitrate), adaptive_(adaptive), feedbackAt_(now), timingAt_(now), deliveryAt_(now),
      tickAt_(now), warmupUntil_(now + 1500000), settleUntil_(now), timeoutCutAt_(now), observationAt_(now) {
    bitrate = networkBudget = std::clamp(s.bitrate, minimum_, maximum_);
}
double RealtimeController::loss() const {
    uint64_t expected = 0, received = 0;
    for (auto& report : reports_) {
        expected += report.second.expected;
        received += report.second.received;
    }
    return expected > received ? (expected - received) * 100.0 / expected : 0;
}
bool RealtimeController::feedback(const Feedback& f, Micros now, std::optional<Micros> measured) {
    if (f.generation != generation_ || f.intervalMs < 1 || f.intervalMs > 2000 ||
        (seen_ && unwrap(f.sequence, sequence_, 32) <= sequence_))
        return false;
    seen_ = true;
    sequence_ = f.sequence;
    feedbackAt_ = now;
    if (f.received || (f.playbackWindowMs && f.decoded))
        deliveryAt_ = now;
    if (f.hasIngress) {
        ingress_ = f;
        ingressAt_ = now;
        newIngress_ = true;
    }
    reports_.emplace_back(now, f);
    while (reports_.size() > 16 || now - reports_.front().first >= 500000)
        reports_.pop_front();
    if (measured && *measured >= 0 && *measured <= 2000000) {
        rtt = measured;
        minimumRtt = std::min(minimumRtt.value_or(*measured), *measured);
        rttAt_ = now;
        newRtt_ = true;
        rtts_.emplace_back(now, *measured);
        while (rtts_.size() > 128 || now - rtts_.front().first > 10000000)
            rtts_.pop_front();
        if (adaptive_ && now >= settleUntil_ && now - *measured >= adjustedAt) {
            bool clean = f.hasIngress && f.kernelTimestamps && f.ingressQueueUs <= 20000 &&
                         !f.ingressDrops && f.received > 0;
            bool high = clean && *measured > 200000 && *measured - *minimumRtt > 100000;
            delayReports_.emplace_back(now, high);
            while (delayReports_.size() > 16 || now - delayReports_.front().first > 2000000)
                delayReports_.pop_front();
        }
    }
    if (f.playbackWindowMs) {
        playbackAt_ = now;
        decodeQueue_ = f.decodeQueueUs;
    }
    return true;
}
void RealtimeController::timing(const PacketTiming& value, Micros now) {
    if (!value.samples || value.lastSent <= lastTimingSend_ || value.firstSent < adjustedAt)
        return;
    lastTimingSend_ = value.lastSent;
    timing_ = value;
    timingAt_ = now;
    newTiming_ = true;
    if (value.delivery > 0 && now >= value.deliveryLastSent && now - value.deliveryLastSent <= 500000 &&
        ingress_ && ingress_->kernelTimestamps && ingress_->ingressQueueUs < 10000 &&
        !ingress_->ingressDrops && now - ingressAt_ < 300000 && value.excess < 10000) {
        auto delivered = int(std::clamp<int64_t>(value.delivery * 4 / 5 - audio_, 0, INT32_MAX));
        capacity = delivered;
        capacityAt = value.deliveryLastSent;
        confirmedPacing_ = std::max(confirmedPacing_,
                                    std::min({maximum_, std::max(networkBudget, probeBudget_), delivered}));
        pacingConfirmedAt_ = now;
    }
}
void RealtimeController::update(const Selection& s, uint32_t generation, int audio, bool videoChanged,
                                Micros now) {
    generation_ = generation;
    minimum_ = s.mode.minimum;
    maximum_ = s.mode.maximum;
    audio_ = audio;
    seen_ = false;
    reports_.clear();
    newRtt_ = false;
    delayReports_.clear();
    rttPressure_.reset();
    ingress_.reset();
    newIngress_ = false;
    receiverBad_.reset();
    receiverSamples_ = overflowSamples_ = 0;
    receiverCongested = false;
    networkBudget = std::clamp(networkBudget, minimum_, maximum_);
    recoveryCeiling_ = std::clamp(std::max(recoveryCeiling_, s.bitrate), minimum_, maximum_);
    if (videoChanged) {
        capacity = 0;
        capacityAt = missingTime;
        bitrate = std::clamp(std::min(s.bitrate, networkBudget), minimum_, maximum_);
        warmupUntil_ = now + 1500000;
        adaptationReady = false;
        playbackAt_ = missingTime;
        decodeQueue_ = 0;
        resetEvidence();
        feedbackAt_ = timingAt_ = deliveryAt_ = timeoutCutAt_ = now;
        timing_.reset();
        newTiming_ = false;
        lastTimingSend_ = missingTime;
        adjustedAt = now;
        healthy = networkCongested = false;
    }
}
int RealtimeController::pacing(Micros now, bool catchUp) {
    if (!ingress_ || !catchUp || !healthy || receiverCongested || now - ingressAt_ > 300000 ||
        !ingress_->kernelTimestamps || ingress_->ingressQueueUs > 10000 || ingress_->ingressDrops)
        return networkBudget;
    int verified = std::min(maximum_, std::max({networkBudget, validated,
                                                now - pacingConfirmedAt_ < 10000000 ? confirmedPacing_ : 0}));
    if (now < pacingProbeUntil_)
        return probeBudget_;
    if (now >= pacingProbeAfter_ && now >= settleUntil_) {
        probeBudget_ = std::min({maximum_, networkBudget * 2, int(verified * 1.25)});
        pacingProbeUntil_ = now + 100000;
        pacingProbeAfter_ = now + 1000000;
        return probeBudget_;
    }
    return verified;
}
void RealtimeController::resetEvidence() {
    bad_.reset();
    severe_.reset();
    healthySince_.reset();
    deep_.reset();
    badSamples_ = severeSamples_ = 0;
}
Micros RealtimeController::responseWindow() const {
    if (adaptive_)
        return 2000000;
    return std::clamp<Micros>(rtt.value_or(0) * 2, 500000, 1500000);
}
std::optional<RateDecision> RealtimeController::adjust(int target, Micros now, const char* why, Micros wait,
                                                       bool increase) {
    int next = std::clamp(target, minimum_, maximum_),
        encoder = std::clamp(increase ? next : std::min(bitrate, next), minimum_, maximum_);
    reason = why;
    if (next == networkBudget && encoder == bitrate)
        return {};
    bitrate = encoder;
    networkBudget = next;
    adjustedAt = now;
    settleUntil_ = now + wait;
    confirmedPacing_ = 0;
    pacingProbeUntil_ = 0;
    pacingProbeAfter_ = settleUntil_;
    adaptationReady = false;
    delayReports_.clear();
    rttPressure_.reset();
    resetEvidence();
    receiverBad_.reset();
    receiverSamples_ = overflowSamples_ = 0;
    return RateDecision{bitrate, networkBudget, false, false, reason};
}
std::optional<RateDecision> RealtimeController::tick(Micros now, Micros queue, int frames, int64_t encoded) {
    if (now - tickAt_ < 100000)
        return {};
    tickAt_ = now;
    if (!videoStarted_ && frames > 0) {
        videoStarted_ = true;
        warmupUntil_ = now + 1500000;
    }
    adaptationReady = videoStarted_ && now >= warmupUntil_ && now >= settleUntil_ &&
                      feedbackAge(now) < 500000 && now - timingAt_ < 500000;
    bool active = frames >= 8 && encoded >= 100000;
    auto feedbackAbsent = now - feedbackAt_, timingAbsent = now - timingAt_,
         deliveryAbsent = now - deliveryAt_;
    if (!active)
        deliveryAt_ = now;
    if (!active || feedbackAbsent >= 1000000 || timingAbsent >= 1000000)
        rttPressure_.reset();
    if (!active || feedbackAbsent >= 1000000) {
        receiverBad_.reset();
        receiverSamples_ = overflowSamples_ = 0;
        receiverCongested = false;
    }
    if (std::max(feedbackAbsent, timingAbsent) >= 500000) {
        healthy = false;
        resetEvidence();
    }
    auto absent = std::max(feedbackAbsent, deliveryAbsent);
    if (active && absent >= 1000000) {
        reason = feedbackAbsent >= 1000000 ? "feedback_missing" : "media_delivery_stalled";
        if (absent >= (adaptive_ ? 5000000 : 3000000) &&
            now - timeoutCutAt_ >= (adaptive_ ? 5000000 : 1000000)) {
            timeoutCutAt_ = now;
            return adjust(int(networkBudget * (adaptive_ ? .9 : .8)), now,
                          feedbackAbsent >= 3000000 ? "feedback_timeout_step" : "media_delivery_timeout_step",
                          adaptive_ ? 2000000 : 1000000);
        }
        return {};
    }
    if (now < settleUntil_) {
        reason = "await_response";
        return {};
    }
    // Delayed RR alone can describe reverse-path/driver delay. Require a current
    // forward delivery deficit as well, while allowing CCFB delayed up to one second.
    while (!delayReports_.empty() && now - delayReports_.front().first > 2000000)
        delayReports_.pop_front();
    bool forwardPressure = timing_ && now - timingAt_ < 1000000 && timing_->firstSent >= adjustedAt &&
                           timing_->window >= 400000 && timing_->excess > 80000 && timing_->growth > -10000 &&
                           timing_->sentBps > 0 && timing_->acknowledged > 0 &&
                           timing_->acknowledged < timing_->sentBps * 9 / 10;
    bool persistentRtt = false;
    if (adaptive_ && active && forwardPressure && now >= warmupUntil_ && delayReports_.size() >= 4 &&
        delayReports_.back().second && now - delayReports_.back().first < 500000 &&
        delayReports_.back().first - delayReports_.front().first >= 1000000) {
        auto high = std::count_if(delayReports_.begin(), delayReports_.end(),
                                  [](const auto& report) { return report.second; });
        if (high >= 4 && size_t(high) * 2 >= delayReports_.size()) {
            persistentRtt = true;
            if (!rttPressure_)
                rttPressure_ = now;
        }
    }
    if (!persistentRtt)
        rttPressure_.reset();
    if (rttPressure_ && now - *rttPressure_ >= 5000000) {
            healthy = false;
            networkCongested = true;
            validated = 0;
            probeRollback_.reset();
            return adjust(int(networkBudget * .9), now, "persistent_network_rtt", responseWindow());
    }
    if (tier_ && tier_->reduction > handledReduction_ && now >= warmupUntil_ && active) {
        handledReduction_ = tier_->reduction;
        if (!tier_->constrainNetwork) {
            int next = std::max(minimum_, int(bitrate * (adaptive_ ? .9 : .85)));
            if (next == bitrate)
                return {};
            bitrate = next;
            reason = "continuity_encoder_cut";
            encoderHold_ = now + 3000000;
            return RateDecision{bitrate, networkBudget, false, false, reason};
        }
        return adjust(int(std::min(bitrate, networkBudget) * (adaptive_ ? .9 : .85)), now, "continuity_rate_cut",
                      responseWindow());
    }
    if (newIngress_ && active) {
        newIngress_ = false;
        auto& receive = *ingress_;
        bool falling = !receive.ingressDrops && receive.ingressQueueUs + 5000 < previousQueue_;
        previousQueue_ = receive.ingressQueueUs;
        if (adaptive_ && falling) {
            receiverBad_.reset();
            receiverSamples_ = overflowSamples_ = 0;
        }
        if (receive.ingressQueueUs > 20000 || receive.ingressDrops) {
            healthy = false;
            if (!receiverBad_)
                receiverBad_ = now;
            ++receiverSamples_;
            overflowSamples_ = receive.ingressDrops ? overflowSamples_ + 1 : 0;
            reason = falling ? "receiver_draining" : "receiver_backlog";
            bool overflow = overflowSamples_ >= 2 && now - *receiverBad_ >= (adaptive_ ? 5000000 : 200000);
            bool persistent = receiverSamples_ >= 3 && now - *receiverBad_ >= (adaptive_ ? 5000000 : 600000) && !falling;
            if (overflow || persistent) {
                receiverCongested = true;
                validated = 0;
                if (tier_ && tier_->observing && !overflow)
                    return {};
                return adjust(int(networkBudget * (adaptive_ ? .9 : .85)), now, "receiver_backlog", responseWindow());
            }
        } else {
            receiverBad_.reset();
            receiverSamples_ = overflowSamples_ = 0;
            receiverCongested = false;
        }
    }
    bool observed = timing_ && newTiming_ && now - timingAt_ < 500000 && timing_->samples >= 5 &&
                    timing_->firstSent >= adjustedAt;
    newTiming_ = false;
    if (!observed || !active || feedbackAge(now) >= 500000) {
        if (!active) {
            resetEvidence();
            healthy = false;
            reason = "application_limited";
        } else if (timingAbsent >= 1000000)
            reason = "timing_feedback_pending";
        return {};
    }
    auto& timing = *timing_;
    if (now - observationAt_ >= 500000)
        resetEvidence();
    observationAt_ = now;
    bool localBacklog = now - ingressAt_ < 500000 && ingressQueue() > 20000;
    Micros minRtt = rtt.value_or(0);
    for (auto& item : rtts_)
        minRtt = std::min(minRtt, item.second);
    auto inflation = !localBacklog && now - rttAt_ < 500000 ? rtt.value_or(0) - minRtt : 0;
    if (timing.excess > (adaptive_ ? 250000 : 120000) && (!adaptive_ || timing.growth > -10000)) {
        if (!deep_)
            deep_ = now;
    } else
        deep_.reset();
    auto offered = adaptive_ ? timing.sentBps : (encoded + audio_) * 5 / 4;
    bool growing = timing.growth >= (adaptive_ ? 20000 : 10000) && timing.window >= 400000 &&
                   (!adaptive_ || timing.excess > 80000) && timing.acknowledged > 0 &&
                   timing.acknowledged < offered * 9 / 10;
    bool deep = deep_ && now - *deep_ >= 1000000;
    bool severe = adaptive_ ? (loss() > 10 && inflation > 20000) || deep
                            : timing.excess > 100000 || (loss() > 10 && inflation > 20000);
    const char* bad = nullptr;
    if (adaptive_) {
        if (!localBacklog && loss() > 5 && inflation > 50000)
            bad = "network_loss";
        else if ((!localBacklog || (ingress_ && ingress_->kernelTimestamps)) && (growing || deep))
            bad = "network_delay";
    } else {
        if (!localBacklog && loss() > 10 && inflation > 20000)
            bad = "network_loss";
        else if ((!localBacklog || (ingress_ && ingress_->kernelTimestamps)) &&
                 (timing.excess > 30000 || (timing.trend > .015 && timing.excess > 15000)))
            bad = "network_delay";
        else if (inflation > 20000)
            bad = "network_rtt";
    }
    if (bad && (std::string_view(bad) == "network_rtt" || std::string_view(bad) == "network_loss") &&
        !newRtt_)
        return {};
    newRtt_ = false;
    if (severe) {
        if (!severe_)
            severe_ = now;
        ++severeSamples_;
    } else {
        severe_.reset();
        severeSamples_ = 0;
    }
    if (bad) {
        healthySince_.reset();
        healthy = false;
        if (!bad_)
            bad_ = now;
        ++badSamples_;
        bool emergency = severeSamples_ >= 3 && now - *severe_ >= (adaptive_ ? 5000000 : 200000) &&
                         (!adaptive_ || now >= warmupUntil_);
        bool confirmed = now >= warmupUntil_ && badSamples_ >= 3 && now - *bad_ >= (adaptive_ ? 5000000 : 500000);
        reason = now < warmupUntil_ ? "startup" : bad;
        if (!emergency && !confirmed)
            return {};
        if (tier_ && tier_->observing && !emergency) {
            reason = "continuity_observing";
            return {};
        }
        networkCongested = true;
        validated = 0;
        int next = int(networkBudget * (adaptive_ ? .9 : .85));
        int64_t ackVideo = std::max<int64_t>(0, timing.acknowledged * 4 / 5 - audio_);
        if (!adaptive_ && emergency && ackVideo > 0 && encoded >= int64_t(bitrate) * 4 / 5)
            next = int(std::min<int64_t>(next, ackVideo * 9 / 10));
        if (probeRollback_) {
            next = std::min(next, *probeRollback_);
            probeAfter_ = now + 2000000;
        }
        probeRollback_.reset();
        return adjust(next, now, bad, responseWindow());
    }
    bad_.reset();
    badSamples_ = 0;
    if (localBacklog || (now - ingressAt_ < 500000 && ingress_ && ingress_->ingressDrops)) {
        healthySince_.reset();
        healthy = false;
        reason = "receiver_observe";
        return {};
    }
    if (!(timing.excess < 10000 && inflation <= 20000 && loss() < 1)) {
        healthySince_.reset();
        healthy = false;
        reason = "network_observe";
        return {};
    }
    if (!healthySince_)
        healthySince_ = now;
    if (now - *healthySince_ < 500000 || now < warmupUntil_)
        return {};
    healthy = true;
    networkCongested = false;
    reason =
        queue > 30000 && encoded > int64_t(bitrate) * 3 / 2 ? "encoder_response_pending" : "network_healthy";
    auto ackVideo = std::max<int64_t>(0, timing.acknowledged * 4 / 5 - audio_);
    bool proven = encoded >= int64_t(bitrate) * 4 / 5 && ackVideo >= int64_t(bitrate) * 4 / 5;
    if (proven) {
        validated = std::max(validated, int(std::min({int64_t(maximum_), encoded, ackVideo})));
        recoveryCeiling_ = std::max(recoveryCeiling_, std::min(bitrate, validated));
        probeRollback_.reset();
    }
    if (ingress_ && queue > 20000 && encoded > int64_t(networkBudget) * 6 / 5) {
        if (!encoderPressure_)
            encoderPressure_ = now;
        if (now - *encoderPressure_ >= (adaptive_ ? 5000000 : 1500000) && now >= encoderHold_) {
            int next = std::max(minimum_, int(bitrate * (adaptive_ ? .9 : .85)));
            encoderHold_ = now + 3000000;
            encoderPressure_.reset();
            if (next < bitrate) {
                bitrate = next;
                reason = "encoder_output_pressure";
                return RateDecision{bitrate, networkBudget, false, false, reason};
            }
        }
    } else
        encoderPressure_.reset();
    if (tier_) {
        if (tier_->observing || !tier_->recoveryAllowed || now - *healthySince_ < 5000000 ||
            now < rateRecoveryAfter_ || now < encoderHold_)
            return {};
        int next = std::min({tier_->ceiling, maximum_, int(bitrate * 1.05)});
        if (next <= bitrate || now < capacityAt || now - capacityAt > 500000 || capacity < next)
            return {};
        rateRecoveryAfter_ = now + 2000000;
        if (next <= networkBudget) {
            bitrate = next;
            reason = "tier_rate_recovery";
            return RateDecision{bitrate, networkBudget, false, false, reason};
        }
        return adjust(next, now, "tier_rate_recovery", 500000, true);
    }
    if (!proven || now < probeAfter_ || now < encoderHold_ || bitrate >= recoveryCeiling_)
        return {};
    probeRollback_ = bitrate;
    return adjust(std::min(recoveryCeiling_, int(bitrate * 1.25)), now, "healthy_probe", 500000, true);
}
} // namespace xcast
