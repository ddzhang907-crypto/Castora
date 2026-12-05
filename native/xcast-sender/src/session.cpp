#include "xcast/session.h"
#include <thread>
#include "xcast/tier.h"
#include <algorithm>
#include <sstream>

namespace xcast {
namespace {
struct SendState {
    uint32_t generation{1}, videoGeneration{1}, audioGeneration{1};
    uint32_t videoSsrc{}, audioSsrc{}, videoBase{}, audioBase{}, feedbackSsrc{};
    bool opus{}, adaptive{}, tracks{}, ccfb{}, fec{}, fecControl{}, burst{}, transport{};
    uint32_t fecSsrc{};
    size_t tierIndex{};
    std::shared_ptr<const std::vector<Selection>> ladder;
    AvcFormat format;
    Selection selection;
};
Json videoConfig(const SendState &state, const AvcFormat &format) {
    auto &s = state.selection;
    Json result = {{"mime", s.mode.mime},
            {"profile", s.mode.profile},
            {"level", s.mode.level},
            {"width", s.mode.width},
            {"height", s.mode.height},
            {"fps", s.mode.fps},
            {"bitrate", s.bitrate},
            {"ssrc", state.videoSsrc},
            {"rtpTimestampBase", state.videoBase},
            {"payloadType", s.mode.mime=="video/hevc" ? 100 : 96},
            {"clockRate", 90000},
            {"csd", {{"sps", base64(format.sps)}, {"pps", base64(format.pps)}}}};
    if (s.mode.mime=="video/hevc") result["csd"]["vps"]=base64(format.vps);
    return result;
}
Json audioConfig(const SendState &s) {
    Json j = {{"mime", s.opus ? "audio/opus" : "audio/mp4a-latm"},
              {"sampleRate", 48000},
              {"channels", 2},
              {"bitrate", 128000},
              {"ssrc", s.audioSsrc},
              {"rtpTimestampBase", s.audioBase},
              {"payloadType", s.opus ? 98 : 97},
              {"clockRate", 48000},
              {"csd", s.opus ? base64(opusHeader()) : base64(Bytes{0x11, 0x90})}};
    if (s.opus)
        j["frameUs"] = 10000;
    else
        j["profile"] = 2;
    return j;
}
uint32_t positiveUint(const Json &j, const char *key) {
    const auto &value = j.at(key);
    if (!value.is_number_integer())
        throw std::runtime_error("Invalid response integer");
    auto n = value.get<int64_t>();
    if (n < 1 || n > UINT32_MAX)
        throw std::runtime_error("Response integer out of range");
    return uint32_t(n);
}
uint16_t readyPort(const Message &response, const Json &expected, SendState &state) {
    if (response.body.at("config") != expected)
        throw std::runtime_error("Receiver changed selected configuration");
    auto port = positiveUint(response.body, "udpPort");
    if (port > 65535)
        throw std::runtime_error("Invalid receiver UDP port");
    auto ssrc = positiveUint(response.body, "feedbackSsrc");
    if (ssrc == state.videoSsrc || ssrc == state.audioSsrc || ssrc == state.fecSsrc)
        throw std::runtime_error("Receiver SSRC collides with media");
    state.feedbackSsrc = ssrc;
    return uint16_t(port);
}
uint64_t ntpAt(uint64_t anchor, Micros elapsed) {
    return anchor + (uint64_t(elapsed / 1000000) << 32) + (uint64_t(elapsed % 1000000) << 32) / 1000000;
}
} // namespace
struct SessionRuntime::Impl {
    std::shared_ptr<SessionPlatform> platform;
    Micros now() const { return platform->now(); }
    uint32_t random32() const { return platform->random32(); }
    void waitFor(Micros us) const { platform->waitFor(us); }
    void log(const std::string &message) const { platform->log(message); }
    void updateEncodingDiagnostics(const MediaPipeline &media, const Selection &selection) {
        auto actual = media.encodingDiagnostics();
        std::lock_guard lock(mutex);
        diagnostics.encoder = actual ? actual->encoder : selection.mode.codec;
        diagnostics.encoderReason = actual ? actual->reason : "";
        diagnostics.hardwareEncoding = actual ? std::optional<bool>(actual->hardware) : std::nullopt;
    }
    void waitUntil(Micros deadline, std::atomic_bool &cancel, std::stop_token token) {
        while (!cancel && !token.stop_requested()) {
            auto left = deadline - now();
            if (left <= 0)
                return;
            waitFor(left);
        }
    }

    mutable std::mutex mutex;
    SessionSnapshot snapshot;
    SessionDiagnostics diagnostics;
    std::atomic_bool cancelled{}, muted{}, downTier{};
    std::atomic<int> desiredTier{-1}, tierBitrate{};
    struct Extension {
        std::string type;
        Json body;
        bool accepted{};
    };
    std::mutex extensionMutex;
    std::deque<Extension> extensionRequests, extensionReplies;
    SampleQueue samples;
    std::mutex sendMutex;
    SendState sendState;
    std::jthread worker;
    ~Impl() {
        stop();
    }
    void state(SessionState s, const std::string &text) {
        std::lock_guard lock(mutex);
        snapshot.state = s;
        snapshot.status = text;
        log("session state=" + std::to_string(int(s)) + " " + text);
    }
    void stop() {
        cancelled = true;
        worker.request_stop();
        if (worker.joinable())
            worker.join();
    }
    void start(SessionOptions options, std::shared_ptr<SessionPlatform> service) {
        stop();
        platform = std::move(service);
        cancelled = false;
        muted = !options.audio;
        downTier = false;
        desiredTier = -1;
        {
            std::lock_guard lock(extensionMutex);
            extensionRequests.clear();
            extensionReplies.clear();
        }
        {
            std::lock_guard lock(mutex);
            snapshot = {};
            diagnostics = {};
            snapshot.state = SessionState::Connecting;
            snapshot.status = "正在连接…";
            snapshot.receiver = options.receiver.name;
        }
        worker = std::jthread(
            [this, options = std::move(options)](std::stop_token token) { run(token, options); });
    }
    void publishSendState(const SendState &s) {
        std::lock_guard lock(sendMutex);
        sendState = s;
    }
    SendState currentSendState() {
        std::lock_guard lock(sendMutex);
        return sendState;
    }
    void sendLoop(std::stop_token token, FeedbackTransport &udp, MediaPipeline &media, Micros origin,
                  uint64_t ntpOrigin, const std::string &cname, bool boundedLocalQueue) {
        try {
            auto threadContext = platform->enterSendThread();
            MediaPacer pacer;
            RetransmissionCache cache;
            RepairBudget repairs;
            RateController legacy;
            PacketFeedbackTracker tracker;
            std::unique_ptr<RealtimeController> realtime;
            std::unique_ptr<AdaptiveTier> tiers;
            std::unique_ptr<VideoPacketizer> packetizer;
            std::unique_ptr<ShortFecEncoder> fec;
            TransportPolicy transportPolicy;
            TransportWindow sendSpans, jitters;
            RecoveryProgress progress(boundedLocalQueue);
            if (boundedLocalQueue)
                log("transport localQueueLimitUs=500000 localGrace=fixed tailCost=rtp_wire");
            VideoSendLatency latency;
            SendState active;
            uint16_t audioSequence{};
            uint32_t videoPackets{}, audioPackets{}, videoOctets{}, audioOctets{};
            uint64_t sent{}, videoFrames{}, audioFrames{}, retransmissions{}, fecPackets{}, rejects{},
                recoveries{};
            uint64_t feedbackSerial{}, playbackSerial{}, decoded{}, expected{}, received{};
            uint64_t feedbackDatagrams{}, invalidFeedback{}, invalidRtt{};
            Micros lastSr{}, lastIdr{}, lastSummary{now()}, lastLatency{now()}, lastPolicy{}, keySent{INT64_MAX};
            Micros playbackAt{missingTime}, healthAt{missingTime}, rateReduced{missingTime};
            Micros encoderBad{missingTime}, encoderRefreshed{missingTime};
            Micros lastRejectDiagnostic{missingTime};
            const char *lastSendFailure = "none";
            int encoderTarget{};
            Micros fecHealthy{missingTime}, nextTransport{}, retryTransport{}, retryFec{};
            int playbackWindow{}, randomLossReports{}, fecRevision{}, transportRevision{};
            bool frameSending{}, fecEnabled{}, fecDesired{}, fecAcknowledged{}, fecPending{},
                transportPending{};
            TransportBudget budget{TransportBudget::Normal};
            std::optional<Micros> recoveryEnd;
            std::optional<std::array<uint32_t, 11>> health;
            std::deque<std::pair<uint32_t, Micros>> senderReports;
            struct Repair {
                RtpPacket packet;
                Micros deadline;
            };
            std::deque<Repair> retryPackets, parity;
            auto wireRate = [&]() -> int64_t {
                return realtime
                           ? (int64_t(realtime->pacing(now(), samples.age(now()) > 5000 || frameSending)) +
                              (active.audioSsrc ? 128000 : 0)) *
                                 5 / 4
                           : legacy.budget();
            };
            auto post = [&](std::string type, Json body) {
                std::lock_guard lock(extensionMutex);
                if (extensionRequests.size() >= 2)
                    return false;
                extensionRequests.push_back({std::move(type), std::move(body)});
                return true;
            };
            auto maintenance = [&](bool boundary) {
                auto current = now();
                if (threadContext) threadContext->refresh(current);
                auto next = currentSendState();
                bool videoChanged = next.videoSsrc != active.videoSsrc;
                if (next.generation != active.generation || videoChanged || !packetizer) {
                    latency = {};
                    if (videoChanged || !packetizer) {
                        packetizer = std::make_unique<VideoPacketizer>(next.videoSsrc, uint16_t(random32()),
                                                                       next.fec ? 1172 : 1200, next.selection.mode.mime=="video/hevc");
                        cache.clear();
                        retryPackets.clear();
                        parity.clear();
                        senderReports.clear();
                        tracker.beginObservation(current);
                        videoPackets = videoOctets = 0;
                        recoveryEnd.reset();
                        keySent = INT64_MAX;
                        progress.reset();
                        health.reset();
                        healthAt = missingTime;
                        if (next.ccfb) {
                            if (!realtime)
                                realtime = std::make_unique<RealtimeController>(
                                    next.selection, next.generation, current, next.audioSsrc ? 128000 : 0,
                                    next.transport);
                            else
                                realtime->update(next.selection, next.generation, next.audioSsrc ? 128000 : 0,
                                                 true, current);
                            if (!tiers)
                                tiers = std::make_unique<AdaptiveTier>(*next.ladder, current);
                            else
                                tiers->applied({next.tierIndex, next.selection.bitrate, "applied"}, current);
                        }
                        legacy.reset(next.selection, next.generation, current);
                        fec = next.fec ? std::make_unique<ShortFecEncoder>(next.fecSsrc) : nullptr;
                        pacer.reset(current);
                    } else {
                        legacy.generation(next.generation);
                        if (realtime)
                            realtime->update(next.selection, next.generation, next.audioSsrc ? 128000 : 0,
                                             false, current);
                    }
                    if (next.audioSsrc != active.audioSsrc) {
                        audioSequence = uint16_t(random32());
                        audioPackets = audioOctets = 0;
                    }
                    if (fec)
                        fec->clear();
                    fecEnabled = fecDesired = fecAcknowledged = fecPending = transportPending = false;
                    fecRevision = transportRevision = randomLossReports = 0;
                    budget = TransportBudget::Normal;
                    transportPolicy = {};
                    sendSpans = {};
                    jitters = {};
                    active = next;
                    pacer.setRate(wireRate());
                }
                for (int i = 0; i < 32; ++i) {
                    auto datagram = udp.receive();
                    if (!datagram)
                        break;
                    ++feedbackDatagrams;
                    auto f = parseFeedback(*datagram);
                    if (!f || f->sender != active.feedbackSsrc) {
                        ++invalidFeedback;
                        continue;
                    }
                    // RTT must use receipt time, not the start of a multi-packet poll batch.
                    current = now();
                    if (f->pli && f->pliSource == active.videoSsrc && current - lastIdr >= 500000) {
                        media.requestIdr();
                        lastIdr = current;
                    }
                    for (auto &[source, sequences] : f->nacks)
                        if (source == active.videoSsrc) {
                            for (auto sequence : sequences) {
                                if (retryPackets.size() >= 128)
                                    break;
                                auto p = cache.take(source, sequence, current,
                                                    (realtime ? realtime->rtt.value_or(0) / 2 : 0) + 1000);
                                if (p)
                                    retryPackets.push_back({std::move(*p), current + 20000});
                            }
                        }
                    if (active.ccfb)
                        if (auto timing = tracker.feedback(*f, current)) {
                            realtime->timing(*timing, current);
                            jitters.add(current, timing->jitter);
                        }
                    if (!f->hasApp || f->generation != active.generation)
                        continue;
                    bool verified = false;
                    std::optional<Micros> measured;
                    for (auto &report : f->reports)
                        if (report.source == active.videoSsrc) {
                            if (!report.lastSr)
                                verified = true;
                            for (auto &[stamp, at] : senderReports)
                                if (stamp == report.lastSr) {
                                    auto delay = Micros(report.delaySr) * 1000000 / 65536;
                                    if (current - at >= delay && current - at - delay <= 2000000) {
                                        measured = current - at - delay;
                                        verified = true;
                                    }
                                }
                        }
                    if (!verified) {
                        ++invalidRtt;
                        continue;
                    }
                    bool accepted = realtime ? realtime->feedback(*f, current, measured) : true;
                    if (!accepted)
                        continue;
                    if (measured) latency.rtt(*measured);
                    ++feedbackSerial;
                    decoded += f->decoded;
                    expected += f->expected;
                    received += f->received;
                    if (f->playbackWindowMs) {
                        playbackAt = current;
                        ++playbackSerial;
                        playbackWindow = int(f->playbackWindowMs);
                    }
                    bool damaged = f->expired > 0;
                    if (f->transport && active.transport) {
                        if (health)
                            for (int k : {6, 7, 8, 9})
                                damaged |= (*f->transport)[k] > (*health)[k];
                        health = f->transport;
                        healthAt = current;
                    }
                    progress.observe(*f, current, keySent, damaged);
                    if (f->presented) {
                        std::lock_guard lock(mutex);
                        snapshot.firstOutput = true;
                    }
                    if (realtime) {
                        bool random = realtime->loss() >= .5 && realtime->loss() <= 10 &&
                                      realtime->excess() < 10000 && !realtime->networkCongested &&
                                      !realtime->receiverCongested && f->ingressQueueUs < 10000 &&
                                      !f->ingressDrops;
                        randomLossReports = random ? randomLossReports + 1 : 0;
                        bool overloaded = realtime->networkCongested || realtime->receiverCongested ||
                                          f->ingressDrops || f->ingressQueueUs >= 10000;
                        bool want = fecDesired;
                        if (overloaded) {
                            fecHealthy = missingTime;
                            want = false;
                        } else if (randomLossReports >= 3) {
                            fecHealthy = missingTime;
                            want = true;
                        } else if (realtime->loss() < .5 && realtime->excess() < 5000) {
                            if (fecHealthy == missingTime)
                                fecHealthy = current;
                            if (current - fecHealthy >= 2000000)
                                want = false;
                        } else
                            fecHealthy = missingTime;
                        if (want != fecDesired) {
                            fecDesired = want;
                            fecEnabled = false;
                            if (fec)
                                fec->clear();
                            parity.clear();
                        }
                    } else if (active.adaptive) {
                        if (auto decision = legacy.feedback(*f, current, samples.age(current))) {
                            media.bitrate(decision->encoder);
                            pacer.setRate(decision->transport);
                            if (decision->downTier)
                                downTier = true;
                        }
                    }
                }
                if (boundary) {
                    std::deque<Extension> replies;
                    {
                        std::lock_guard lock(extensionMutex);
                        replies.swap(extensionReplies);
                    }
                    for (auto &reply : replies) {
                        if (reply.body.value("generation", 0u) != active.generation)
                            continue;
                        if (reply.type == "FEC_STATE") {
                            fecPending = false;
                            if (reply.accepted)
                                fecAcknowledged = reply.body.value("enabled", false);
                            fecEnabled = fecDesired && fecAcknowledged;
                            retryFec = current + 1000000;
                        } else {
                            transportPending = false;
                            if (reply.accepted)
                                budget = TransportBudget(reply.body.at("profile").get<int>());
                            retryTransport = current + 1000000;
                        }
                    }
                    if (active.fecControl && !fecPending && fecDesired != fecAcknowledged &&
                        current >= retryFec) {
                        fecPending = post("FEC_STATE", {{"generation", active.generation},
                                                        {"revision", ++fecRevision},
                                                        {"enabled", fecDesired}});
                    } else if (!active.fecControl)
                        fecEnabled = active.fec && fecDesired;
                    if (active.transport && !transportPending && current >= nextTransport &&
                        current >= retryTransport && realtime->feedbackAge(current) < 500000 && health &&
                        current - healthAt < 500000) {
                        nextTransport = current + 200000;
                        auto wanted = transportPolicy.select(
                            budget, current, (*health)[4], sendSpans.percentile(current, 95),
                            jitters.percentile(current, 95),
                            realtime->healthy && !realtime->receiverCongested,
                            recoveryEnd.has_value() || realtime->networkCongested);
                        if (wanted != budget && !(wanted > budget && realtime->receiverCongested)) {
                            if (wanted < budget)
                                budget = wanted; // Shorten locally before asking the peer.
                            transportPending = post("TRANSPORT_BUDGET", {{"generation", active.generation},
                                                                         {"revision", ++transportRevision},
                                                                         {"profile", int(wanted)}});
                        }
                    }
                }
                if (current - lastPolicy >= 100000) {
                    lastPolicy = current;
                    auto [produced, encoded] = samples.production(current);
                    if (realtime) {
                        auto old = realtime->bitrate;
                        if (auto decision =
                                realtime->tick(current, samples.age(current), produced, encoded)) {
                            media.bitrate(decision->encoder);
                            if (decision->encoder < old)
                                rateReduced = current;
                            if (realtime->adjustedAt == current)
                                tracker.beginObservation(current);
                            log("rate " + decision->reason + " encoder=" + std::to_string(decision->encoder) +
                                " network=" + std::to_string(decision->transport));
                        }
                        MediaLoad load;
                        load.now = current;
                        load.target = realtime->bitrate;
                        load.networkBudget = realtime->networkBudget;
                        load.frames = produced;
                        load.encoded = encoded;
                        load.queue = samples.age(current);
                        load.decodeQueue = realtime->decodeQueue(current);
                        load.feedbackAge = realtime->feedbackAge(current);
                        if (encoderTarget != load.target || encoded <= int64_t(load.target) * 3 / 2 ||
                            load.queue <= 30000) {
                            encoderBad = encoderRefreshed = missingTime;
                            encoderTarget = load.target;
                        } else {
                            if (encoderBad == missingTime)
                                encoderBad = current;
                            if (encoderRefreshed == missingTime && current - encoderBad >= 2000000) {
                                log("encoder_diag event=rate_refresh generation=" + std::to_string(active.generation) +
                                    " requestedBps=" + std::to_string(load.target) + " actualBps=" + std::to_string(encoded) +
                                    " producedFrames=" + std::to_string(produced) + " queueUs=" + std::to_string(load.queue) +
                                    " pressureUs=" + std::to_string(current - encoderBad));
                                media.bitrate(load.target);
                                encoderRefreshed = current;
                            }
                            load.encoderUnresponsive =
                                current - encoderBad >= (active.transport ? 5000000 : 2000000) &&
                                (!active.transport || current - encoderRefreshed >= 3000000);
                        }
                        load.receiverQueue = realtime->ingressQueue();
                        load.loss = realtime->loss();
                        load.networkCongested = realtime->networkCongested;
                        load.receiverCongested = realtime->receiverCongested;
                        load.networkHealthy = realtime->healthy;
                        load.adaptationReady = realtime->adaptationReady;
                        load.playbackFresh = current - playbackAt < 1500000;
                        load.settling = realtime->settling(current);
                        load.healthAvailable = health && current - healthAt < 500000;
                        load.decoded = decoded;
                        load.feedbackSerial = feedbackSerial;
                        load.playbackSerial = playbackSerial;
                        load.playbackWindowMs = playbackWindow;
                        load.expected = expected;
                        load.received = received;
                        load.rejects = rejects + (health ? (*health)[8] : 0);
                        load.expired = health ? (*health)[6] : 0;
                        load.recoveries = recoveries + (health ? (*health)[9] : 0);
                        load.rateReduced = rateReduced;
                        load.jitter = jitters.percentile(current, 95);
                        load.excess = realtime->excess();
                        load.rtt = realtime->rtt;
                        load.minimumRtt = realtime->minimumRtt;
                        load.capacity = realtime->capacity;
                        load.capacityAt = realtime->capacityAt;
                        if (auto decision = tiers->observe(load)) {
                            tierBitrate = decision->bitrate;
                            desiredTier = int(decision->index);
                            log("tier " + decision->reason + " index=" + std::to_string(decision->index));
                        }
                        realtime->tierPolicy(tiers->policy);
                    } else if (active.adaptive) {
                        if (auto decision = legacy.tick(current, samples.age(current),
                                                        produced >= 8 && encoded >= 100000)) {
                            media.bitrate(decision->encoder);
                            if (decision->downTier)
                                downTier = true;
                        }
                    }
                    pacer.setRate(wireRate());
                }
                if (samples.needsIdr() && current - lastIdr >= 500000) {
                    media.requestIdr();
                    lastIdr = current;
                }
                if (current - lastSr >= 500000) {
                    lastSr = current;
                    auto ntp = ntpAt(ntpOrigin, current - origin);
                    udp.send(senderReport(active.videoSsrc, ntp,
                                          active.videoBase + uint32_t((current - origin) * 90000 / 1000000),
                                          videoPackets, videoOctets, cname));
                    senderReports.emplace_back(uint32_t(ntp >> 16), current);
                    while (senderReports.size() > 16)
                        senderReports.pop_front();
                    if (active.audioSsrc)
                        udp.send(
                            senderReport(active.audioSsrc, ntp,
                                         active.audioBase + uint32_t((current - origin) * 48000 / 1000000),
                                         audioPackets, audioOctets, cname));
                }
                {
                    std::lock_guard lock(mutex);
                    snapshot.sentBytes = sent;
                    snapshot.videoFrames = videoFrames;
                    snapshot.audioFrames = audioFrames;
                    snapshot.retransmissions = retransmissions;
                    snapshot.droppedFrames = samples.dropped();
                    snapshot.queueAge = samples.age(current);
                    snapshot.bitrate = realtime ? realtime->bitrate : legacy.bitrate();
                    snapshot.networkBudget = realtime ? realtime->networkBudget : legacy.budget();
                }
                if (current - lastSummary >= 10000000) {
                    lastSummary = current;
                    log("transport bytes=" + std::to_string(sent) + " video=" + std::to_string(videoFrames) +
                        " audio=" + std::to_string(audioFrames) + " rejected=" + std::to_string(rejects) +
                        " fec=" + std::to_string(fecPackets) + " budget=" + std::to_string(int(budget)) +
                        " queueUs=" + std::to_string(samples.age(current)) + " received=" +
                        std::to_string(feedbackDatagrams) + " invalid=" + std::to_string(invalidFeedback) +
                        " rttRejected=" + std::to_string(invalidRtt) + " accepted=" +
                        std::to_string(feedbackSerial) + " decoded=" + std::to_string(decoded) +
                        " encodedBps=" + std::to_string(samples.production(current).second) +
                        " feedbackAgeUs=" + std::to_string(realtime ? realtime->feedbackAge(current) : 0));
                }
                if (current - lastLatency >= 2000000) {
                    lastLatency = current;
                    log("latency stage=send ssrc=" + std::to_string(active.videoSsrc) +
                        " generation=" + std::to_string(active.generation) + " window=rolling512 completedFramesOnly=true " +
                        "oldestQueuedFrameAgeUs=" + std::to_string(samples.age(current)) + " " + latency.summary() +
                        (realtime ? " " + realtime->diagnostic(current) : ""));
                }
            };
            auto send = [&](const RtpPacket &packet, bool source, bool retain, Micros deadline,
                            Micros repairDeadline = 0, Micros *sentAt = nullptr) {
                waitUntil(pacer.due(packet.bytes.size(), now()), cancelled, token);
                auto at = now();
                if (cancelled || token.stop_requested()) {
                    lastSendFailure = "cancelled";
                    return false;
                }
                if (at >= deadline) {
                    lastSendFailure = "packet_deadline";
                    return false;
                }
                if (!udp.send(packet.bytes)) {
                    lastSendFailure = "socket_send_failed";
                    return false;
                }
                if (sentAt) *sentAt = now(); // Local socket handoff, not receiver acknowledgement.
                sent += packet.bytes.size();
                if (source)
                    repairs.source(packet.bytes.size(), at);
                if (active.ccfb)
                    tracker.sent(packet, at);
                if (retain)
                    cache.put(packet, at, repairDeadline ? repairDeadline : deadline);
                return true;
            };
            auto sendAudio = [&](const EncodedSample &sample) {
                if (!active.audioSsrc || sample.generation != active.audioGeneration || sample.pts < origin)
                    return;
                auto timestamp = active.audioBase + uint32_t((sample.pts - origin) * 48000 / 1000000);
                auto packet =
                    audioPacket(sample.bytes, active.opus, active.audioSsrc, audioSequence++, timestamp);
                if (send(packet, true, false, sample.captured + 100000)) {
                    ++audioPackets;
                    ++audioFrames;
                    audioOctets += uint32_t(sample.bytes.size());
                }
            };
            auto sendRepair = [&](std::deque<Repair> &queue, bool parityPacket) {
                while (!queue.empty() && queue.front().deadline <= now())
                    queue.pop_front();
                if (queue.empty())
                    return;
                auto item = std::move(queue.front());
                queue.pop_front();
                if (repairs.allow(item.packet.bytes.size(), now()) &&
                    send(item.packet, false, false, item.deadline)) {
                    if (parityPacket)
                        ++fecPackets;
                    else
                        ++retransmissions;
                }
            };
            while (!token.stop_requested() && !cancelled) {
                maintenance(true);
                if (auto audio = samples.takeAudio(now()))
                    sendAudio(*audio);
                sendRepair(retryPackets, false);
                sendRepair(parity, true);
                auto sample = samples.take(now());
                if (!sample) {
                    waitFor(1000);
                    continue;
                }
                if (sample->track == Track::Audio) {
                    sendAudio(*sample);
                    continue;
                }
                auto dequeuedAt = now();
                struct Completion {
                    SampleQueue &queue;
                    ~Completion() {
                        queue.finishVideo();
                    }
                } completion{samples};
                if (sample->generation != active.videoGeneration || sample->pts < origin)
                    continue;
                auto source = active.videoSsrc;
                if (sample->keyFrame) {
                    Bytes bytes;
                    for (auto &nal : {active.format.vps, active.format.sps, active.format.pps}) {
                        if (nal.empty()) continue;
                        bytes.insert(bytes.end(), {0, 0, 0, 1});
                        bytes.insert(bytes.end(), nal.begin(), nal.end());
                    }
                    for (auto &nal : avcNals(sample->bytes))
                        if (active.selection.mode.mime=="video/hevc" ? (videoNalType(nal,true)<32 || videoNalType(nal,true)>34) : (nal[0]&31)!=7 && (nal[0]&31)!=8) {
                            bytes.insert(bytes.end(), {0, 0, 0, 1});
                            bytes.insert(bytes.end(), nal.begin(), nal.end());
                        }
                    sample->bytes = std::move(bytes);
                }
                const auto encodedBytes = sample->bytes.size();
                auto packets = packetizer->packetize(
                    sample->bytes, active.videoBase + uint32_t((sample->pts - origin) * 90000 / 1000000));
                Bytes().swap(sample->bytes);
                size_t wire = 0;
                for (auto &packet : packets)
                    wire += packet.bytes.size() + 28;
                auto begin = now();
                pacer.setRate(wireRate());
                auto predicted = pacer.completion(wire, begin, active.audioSsrc ? 128000 : 0);
                if (active.transport && !sample->keyFrame)
                    sendSpans.add(begin, predicted - begin);
                if (boundedLocalQueue)
                    progress.observeLocalQueue(samples.videoCount(), predicted - sample->enqueued);
                if (recoveryEnd && active.transport &&
                    progress.caughtUp(begin, samples.videoCount(), predicted - sample->captured)) {
                    recoveryEnd.reset();
                    progress.reset();
                }
                if (active.burst && sample->keyFrame && !recoveryEnd &&
                    predicted - sample->captured > 100000) {
                    recoveryEnd = sample->captured + (active.transport ? 3000000 : 500000);
                    progress.reset();
                    keySent = INT64_MAX;
                }
                Micros deadline = sample->captured + (sample->keyFrame ? 500000 : 200000);
                Micros reserve = 20000;
                auto repairAgeEnd = recoveryEnd;
                if (active.burst) {
                    auto age = recoveryEnd.value_or(
                        sample->captured +
                        (active.transport ? (sample->keyFrame ? 3000000 : receiverTime(budget)) : 200000));
                    auto assembly =
                        begin +
                        (sample->keyFrame
                             ? (active.transport ? 1500000 : 350000)
                             : (active.transport ? sendTime(budget, jitters.percentile(begin, 95)) : 75000));
                    deadline = std::min(age, assembly);
                    reserve = active.transport ? 5000 : 20000;
                    if (boundedLocalQueue && active.transport && !sample->keyFrame && !recoveryEnd)
                        deadline = RecoveryProgress::capLocalDeadline(sample->enqueued, deadline);
                    if (predicted > deadline - reserve && active.transport && !sample->keyFrame &&
                        !samples.needsIdr()) {
                        auto tail = boundedLocalQueue
                            ? pacer.completion(wire + samples.videoWireSize(*packetizer, active.format),
                                               begin, active.audioSsrc ? 128000 : 0)
                            : predicted + int64_t(samples.bytes()) * 10 * 1000000 / std::max<int64_t>(1, wireRate());
                        auto grace = progress.burstDeadline(boundedLocalQueue ? sample->enqueued : sample->captured,
                                                            begin, recoveryEnd, tail);
                        if (grace) {
                            deadline = std::min(*grace, assembly);
                            if (boundedLocalQueue) repairAgeEnd = grace;
                        }
                    }
                }
                bool failed = predicted > deadline - reserve;
                const char *failureReason = failed ? "predicted_deadline" : "none";
                size_t sentFramePackets = 0;
                Micros firstPacketAt = 0, lastPacketAt = 0;
                frameSending = !failed;
                for (auto &packet : packets) {
                    if (failed)
                        break;
                    maintenance(false);
                    if (auto audio = samples.takeAudio(now()))
                        sendAudio(*audio);
                    sendRepair(retryPackets, false);
                    sendRepair(parity, true);
                    if (active.videoSsrc != source || now() >= deadline) {
                        failureReason = active.videoSsrc != source ? "track_changed" : "frame_deadline";
                        failed = true;
                        break;
                    }
                    // Store only within the original AU repair ceiling; retries cannot renew it.
                    auto repairEnd =
                        active.transport
                            ? std::min(
                                  (boundedLocalQueue ? repairAgeEnd : recoveryEnd).value_or(sample->captured +
                                                       (sample->keyFrame ? 3000000 : receiverTime(budget))),
                                  begin + (sample->keyFrame ? 2000000
                                                            : std::min(assemblyTime(budget) + 100000,
                                                                       receiverTime(budget))))
                            : std::min(deadline, now() + 150000);
                    if (!send(packet, true, true, deadline, repairEnd, &lastPacketAt)) {
                        failureReason = lastSendFailure;
                        failed = true;
                        break;
                    }
                    if (!firstPacketAt) firstPacketAt = lastPacketAt;
                    ++sentFramePackets;
                    ++videoPackets;
                    videoOctets += uint32_t(packet.bytes.size() - 12);
                    if (fecEnabled && fec)
                        if (auto repair = fec->offer(packet, now())) {
                            if (parity.size() < 4)
                                parity.push_back({std::move(*repair), std::min(deadline, now() + 20000)});
                        }
                }
                frameSending = false;
                if (failed && active.videoSsrc == source) {
                    ++rejects;
                    ++recoveries;
                    const auto rejectedAt = now();
                    const bool diagnose = rejects <= 5 || rejectedAt - lastRejectDiagnostic >= 500000;
                    std::string diagnostic;
                    if (diagnose) {
                        lastRejectDiagnostic = rejectedAt;
                        const auto production = samples.production(rejectedAt);
                        diagnostic = "encoder_diag event=video_reject generation=" + std::to_string(active.generation) +
                            " ssrc=" + std::to_string(source) + " reason=" + failureReason +
                            " rejects=" + std::to_string(rejects) + " key=" + std::to_string(sample->keyFrame) +
                            " encodedBytes=" + std::to_string(encodedBytes) + " wireBytes=" + std::to_string(wire) +
                            " packets=" + std::to_string(packets.size()) + " sentPackets=" + std::to_string(sentFramePackets) +
                            " firstSequence=" + std::to_string(packets.empty() ? 0 : packets.front().sequence) +
                            " lastSequence=" + std::to_string(packets.empty() ? 0 : packets.back().sequence) +
                            " queueAgeUs=" + std::to_string(rejectedAt - sample->enqueued) +
                            " captureAgeUs=" + std::to_string(rejectedAt - sample->captured) +
                            " predictedSendUs=" + std::to_string(predicted - begin) +
                            " deadlineBudgetUs=" + std::to_string(deadline - begin) +
                            " remainingUs=" + std::to_string(deadline - rejectedAt) + " reserveUs=" + std::to_string(reserve) +
                            " queuedFrames=" + std::to_string(samples.videoCount()) +
                            " queueDrops=" + std::to_string(samples.dropped()) +
                            " requestedBps=" + std::to_string(realtime ? realtime->bitrate : legacy.bitrate()) +
                            " actualBps=" + std::to_string(production.second) + " producedFrames=" + std::to_string(production.first) +
                            " wireRateBps=" + std::to_string(wireRate()) +
                            " recoveryRemainingUs=" + std::to_string(recoveryEnd ? *recoveryEnd - rejectedAt : 0);
                    }
                    samples.clearVideo();
                    if (boundedLocalQueue) {
                        progress.reset();
                        keySent = INT64_MAX;
                    }
                    cache.clear();
                    retryPackets.clear();
                    parity.clear();
                    if (fec)
                        fec->clear();
                    if (recoveryEnd && now() >= *recoveryEnd)
                        recoveryEnd.reset();
                    if (now() - lastIdr >= 500000) {
                        media.requestIdr();
                        lastIdr = now();
                    }
                    if (diagnose) log(diagnostic);
                } else if (!failed) {
                    auto framePtsUs = ((sample->pts - origin) * 90000 / 1000000) * 100 / 9;
                    latency.sent(sample->timing, dequeuedAt, begin, firstPacketAt, lastPacketAt,
                                 framePtsUs, sample->keyFrame);
                    ++videoFrames;
                    if (sample->keyFrame) {
                        keySent = now();
                        if (boundedLocalQueue) progress.reset();
                    }
                }
            }
            log("transport stopped bytes=" + std::to_string(sent));
        } catch (const std::exception &e) {
            {
                std::lock_guard lock(mutex);
                snapshot.error = e.what();
            }
            cancelled = true;
        }
    }
    void run(std::stop_token token, const SessionOptions &options) {
        std::shared_ptr<void> lifetime;
        std::unique_ptr<MediaPipeline> media;
        std::unique_ptr<ControlChannel> control;
        std::unique_ptr<FeedbackTransport> udp;
        std::jthread heartbeat, sender;
        std::optional<std::string> session;
        std::string failure;
        bool cleanStop = false;
        try {
            lifetime = platform->enter();
            state(SessionState::Connecting, "正在检查屏幕与编码能力…");
            media = platform->media(cancelled);
            {
                std::lock_guard lock(mutex);
                diagnostics = platform->diagnostics();
            }
            auto caps = media->capabilities();
            if (caps.video.empty())
                throw std::runtime_error("未找到支持当前显示器比例的 H.264 Baseline 编码器。");
            if (cancelled || token.stop_requested())
                throw std::runtime_error("已取消连接");
            Device receiver = platform->route(options.receiver);
            state(SessionState::Connecting, "正在连接接收端…");
            control = platform->control(receiver, cancelled);
            auto compatible = caps;
            compatible.opus = false;
            for (auto &m : compatible.video)
                m.maximum = std::min(m.maximum, 6000000);
            Json hello = {{"senderId", platform->installationId()},
                          {"name", options.name},
                          {"features",
                           {"discovery", "negotiation", "adaptiveBitrate", "performanceTiers", "realtimeV2",
                            "trackUpdates", "congestionFeedback", "shortFec", "burstTolerance", "fecControl",
                            "adaptiveTransport", "extendedVideo"}},
                          {"media", capabilitiesJson(caps, true)},
                          {"performanceMedia", capabilitiesJson(compatible)},
                          {"realtimeMedia", capabilitiesJson(caps)}, {"extendedVideoMedia", capabilitiesJson(caps,false,true)}};
            auto response = control->request("HELLO", hello, {}, 5000);
            if (!response.session || response.session->empty() ||
                response.body.value("role", std::string()) != "receiver" ||
                (!receiver.id.empty() && response.body.value("deviceId", std::string()) != receiver.id))
                throw std::runtime_error("Receiver identity mismatch");
            session = response.session;
            auto features = response.body.at("features").get<std::vector<std::string>>();
            if (features.size() > 16)
                throw std::runtime_error("Invalid receiver capability list");
            auto supports = [&](const char *f) {
                return std::find(features.begin(), features.end(), f) != features.end();
            };
            if (!supports("negotiation") || !response.body.value("videoMirror", false))
                throw std::runtime_error("接收端尚未支持镜像。");
            if (response.body.value("busy", false))
                throw std::runtime_error("接收端正在使用中。");
            bool extended=supports("realtimeV2") && supports("extendedVideo") && response.body.contains("extendedVideoMedia");
            auto remote = parseCapabilities(response.body.at(extended ? "extendedVideoMedia" : "media"), extended);
            auto [sourceWidth, sourceHeight] = media->sourceSize().value_or(
                std::pair{options.width, options.height});
            auto ladder = selectLadder(caps, remote, sourceWidth, sourceHeight);
            if (ladder.empty())
                throw std::runtime_error("双方没有兼容的显示尺寸、帧率或编码能力。");
            heartbeat = std::jthread([&](auto stop) {
                Micros next = now() + 2000000;
                while (!stop.stop_requested() && !cancelled) {
                    if (now() >= next) {
                        try {
                            control->request("PING", Json::object(), session, 30000, true);
                        } catch (...) {
                        }
                        next = now() + 2000000;
                    }
                    std::this_thread::sleep_for(std::chrono::milliseconds(20));
                }
            });
            udp = platform->datagrams(receiver.localAddress);
            SendState selected;
            selected.videoSsrc = random32();
            selected.videoBase = random32();
            selected.audioBase = random32();
            selected.adaptive = supports("adaptiveBitrate");
            selected.tracks = supports("realtimeV2") && supports("trackUpdates");
            selected.opus = supports("realtimeV2") && caps.opus && remote.opus;
            selected.selection = ladder.front();
            selected.ladder = std::make_shared<const std::vector<Selection>>(ladder);
            selected.ccfb = supports("realtimeV2") && selected.adaptive && supports("congestionFeedback");
            selected.fec = selected.ccfb && supports("shortFec");
            selected.fecControl = selected.fec && supports("fecControl");
            selected.burst = selected.ccfb && supports("burstTolerance");
            selected.transport = selected.burst && supports("adaptiveTransport");
            if (selected.fec)
                do {
                    selected.fecSsrc = random32();
                } while (selected.fecSsrc == selected.videoSsrc);
            bool canAudio =
                response.body.value("playbackAudio", false) && (selected.opus || (caps.aac && remote.aac));
            samples.reset(1, 1, selected.transport);
            auto output = [this](EncodedSample sample) { samples.offer(std::move(sample), now()); };
            state(SessionState::Preparing, "正在准备屏幕与声音…");
            AvcFormat format;
            auto remaining = caps;
            for (;;) {
                try { format=media->prepareVideo(selected.selection,1,output); break; }
                catch (const std::exception&) {
                    media->stopVideo();
                    if (cancelled) throw;
                    auto failed=selected.selection.mode;
                    std::erase_if(remaining.video,[&](const auto& m){return m.mime==failed.mime && m.width==failed.width && m.height==failed.height && m.fps==failed.fps;});
                    ladder=selectLadder(remaining,remote,sourceWidth,sourceHeight);
                    if (ladder.empty()) throw;
                    selected.selection=ladder.front();
                    selected.ladder=std::make_shared<const std::vector<Selection>>(ladder);
                    state(SessionState::Preparing,"当前编码模式不可用，正在尝试兼容模式…");
                }
            }
            updateEncodingDiagnostics(*media, selected.selection);
            selected.format = format;
            bool audio = options.audio && canAudio && media->startAudio(selected.opus, 1, output);
            if (audio)
                selected.audioSsrc = random32();
            while (selected.audioSsrc &&
                   (selected.audioSsrc == selected.videoSsrc || selected.audioSsrc == selected.fecSsrc))
                selected.audioSsrc = random32();
            Json config = {
                {"generation", 1}, {"udpPort", udp->port()}, {"video", videoConfig(selected, format)}};
            if (extended) config["extendedVideo"]=true;
            if (supports("performanceTiers"))
                config["performanceTiers"] = true;
            if (supports("realtimeV2"))
                config["realtimeV2"] = true;
            if (selected.adaptive)
                config["adaptiveBitrate"] = true;
            if (selected.tracks)
                config["trackUpdates"] = true;
            if (selected.ccfb)
                config["congestionFeedback"] = true;
            if (selected.fec) {
                config["shortFec"] = true;
                config["fecSsrc"] = selected.fecSsrc;
            }
            if (selected.fecControl)
                config["fecControl"] = true;
            if (selected.burst)
                config["burstTolerance"] = true;
            if (selected.transport)
                config["adaptiveTransport"] = true;
            if (audio)
                config["audio"] = audioConfig(selected);
            auto ready = control->request("CONFIG", config, session, 15000);
            auto remotePort = readyPort(ready, config, selected);
            udp->connect(receiver.address, remotePort);
            control->request("START", {{"generation", 1}}, session);
            Micros origin = now();
            uint64_t ntpOrigin = platform->ntpNow();
            samples.reset(1, audio ? 1 : 0, selected.transport);
            publishSendState(selected);
            sender = std::jthread([&](auto stop) {
                sendLoop(stop, *udp, *media, origin, ntpOrigin, "xcast-" + std::to_string(random32()),
                         options.boundedLocalQueue);
            });
            media->startVideo();
            {
                std::lock_guard lock(mutex);
                snapshot.width = selected.selection.mode.width;
                snapshot.height = selected.selection.mode.height;
                snapshot.fps = selected.selection.mode.fps;
                snapshot.audio = audio;
                snapshot.muted = muted;
                snapshot.bitrate = selected.selection.bitrate;
            }
            state(SessionState::Streaming, audio ? "正在投屏，系统声音已开启" : "正在无声投屏");
            size_t tier = 0;
            Micros nextDisplayCheck = now() + 1000000;
            while (!cancelled && !token.stop_requested()) {
                if (!control->alive())
                    throw std::runtime_error("接收端控制连接已断开。");
                auto videoFailure = media->videoFailure();
                if (!videoFailure.empty())
                    throw std::runtime_error(videoFailure);
                if (now() >= nextDisplayCheck) {
                    nextDisplayCheck = now() + 1000000;
                    platform->validate(receiver);
                }
                bool desiredAudio = !muted && canAudio;
                bool audioFailed = audio && !media->audioHealthy();
                bool changeAudio = desiredAudio != audio || audioFailed;
                int requestedTier = desiredTier.exchange(-1);
                bool lower = (requestedTier >= 0 && size_t(requestedTier) < ladder.size() &&
                              size_t(requestedTier) != tier) ||
                             (downTier.exchange(false) && tier + 1 < ladder.size());
                auto restartRate = media->takeVideoRateRestart();
                bool restartVideo = restartRate && *restartRate != selected.selection.bitrate;
                bool changeVideo = lower || restartVideo;
                if (changeAudio || changeVideo) {
                    auto next = selected;
                    ++next.generation;
                    auto updated = config;
                    updated["generation"] = next.generation;
                    if (changeVideo) {
                        if (lower) {
                            tier = requestedTier >= 0 ? size_t(requestedTier) : tier + 1;
                            next.tierIndex = tier;
                            next.selection = ladder[tier];
                            if (requestedTier >= 0)
                                next.selection.bitrate = std::clamp(
                                    tierBitrate.load(), next.selection.mode.minimum, next.selection.mode.maximum);
                        } else {
                            next.selection.bitrate = std::clamp(
                                *restartRate, next.selection.mode.minimum, next.selection.mode.maximum);
                            log("video rate restart target=" + std::to_string(next.selection.bitrate));
                        }
                        next.videoGeneration = next.generation;
                        next.videoSsrc = random32();
                        while (next.videoSsrc == selected.videoSsrc || next.videoSsrc == selected.audioSsrc ||
                               next.videoSsrc == selected.fecSsrc || next.videoSsrc == selected.feedbackSsrc)
                            next.videoSsrc = random32();
                        if (next.fec) {
                            do {
                                next.fecSsrc = random32();
                            } while (next.fecSsrc == next.videoSsrc || next.fecSsrc == selected.videoSsrc ||
                                     next.fecSsrc == selected.audioSsrc || next.fecSsrc == selected.fecSsrc ||
                                     next.fecSsrc == selected.feedbackSsrc);
                            updated["fecSsrc"] = next.fecSsrc;
                        }
                        next.videoBase = random32();
                        if (selected.tracks) {
                            media->stopVideo();
                            format = media->prepareVideo(next.selection, next.videoGeneration, output);
                            next.format = format;
                            updated["video"] = videoConfig(next, format);
                        }
                    }
                    if (changeAudio) {
                        media->stopAudio();
                        next.audioGeneration = next.generation;
                        next.audioSsrc = 0;
                        samples.resetAudio(0);
                        if (desiredAudio && !audioFailed &&
                            media->startAudio(next.opus, next.audioGeneration, output)) {
                            next.audioSsrc = random32();
                            while (next.audioSsrc == selected.audioSsrc ||
                                   next.audioSsrc == selected.videoSsrc ||
                                   next.audioSsrc == selected.fecSsrc || next.audioSsrc == next.videoSsrc ||
                                   next.audioSsrc == next.fecSsrc || next.audioSsrc == selected.feedbackSsrc)
                                next.audioSsrc = random32();
                            next.audioBase = random32();
                            updated["audio"] = audioConfig(next);
                        } else {
                            updated.erase("audio");
                            if (desiredAudio)
                                muted = true;
                        }
                    }
                    if (selected.tracks) {
                        auto trackResponse = control->request("UPDATE_TRACKS", updated, session);
                        if (readyPort(trackResponse, updated, next) != remotePort ||
                            next.feedbackSsrc != selected.feedbackSsrc)
                            throw std::runtime_error("Receiver changed the persistent media endpoint");
                    } else {
                        sender.request_stop();
                        if (sender.joinable())
                            sender.join();
                        media->stopAudio();
                        media->stopVideo();
                        next.videoGeneration = next.generation;
                        next.videoSsrc = random32();
                        while (next.videoSsrc == selected.videoSsrc || next.videoSsrc == next.audioSsrc ||
                               next.videoSsrc == next.fecSsrc || next.videoSsrc == selected.feedbackSsrc)
                            next.videoSsrc = random32();
                        if (next.fec) {
                            do {
                                next.fecSsrc = random32();
                            } while (next.fecSsrc == next.videoSsrc || next.fecSsrc == next.audioSsrc ||
                                     next.fecSsrc == selected.videoSsrc || next.fecSsrc == selected.fecSsrc ||
                                     next.fecSsrc == selected.feedbackSsrc);
                            updated["fecSsrc"] = next.fecSsrc;
                        }
                        next.videoBase = random32();
                        format = media->prepareVideo(next.selection, next.videoGeneration, output);
                        next.format = format;
                        updated["video"] = videoConfig(next, format);
                        if (next.audioSsrc) {
                            next.audioGeneration = next.generation;
                            next.audioSsrc = random32();
                            while (next.audioSsrc == selected.audioSsrc || next.audioSsrc == next.videoSsrc ||
                                   next.audioSsrc == next.fecSsrc || next.audioSsrc == selected.feedbackSsrc)
                                next.audioSsrc = random32();
                            next.audioBase = random32();
                            if (media->startAudio(next.opus, next.audioGeneration, output))
                                updated["audio"] = audioConfig(next);
                            else {
                                next.audioSsrc = 0;
                                updated.erase("audio");
                            }
                        }
                        auto fallbackReady = control->request("CONFIG", updated, session);
                        remotePort = readyPort(fallbackReady, updated, next);
                        udp->connect(receiver.address, remotePort);
                        control->request("START", {{"generation", next.generation}}, session);
                    }
                    if (changeVideo || !selected.tracks)
                        samples.reset(next.videoGeneration, next.audioSsrc ? next.audioGeneration : 0,
                                      next.transport);
                    else if (changeAudio)
                        samples.resetAudio(next.audioSsrc ? next.audioGeneration : 0);
                    selected = next;
                    config = updated;
                    audio = selected.audioSsrc != 0;
                    publishSendState(selected);
                    if (!sender.joinable())
                        sender = std::jthread([&](auto stop) {
                            sendLoop(stop, *udp, *media, origin, ntpOrigin,
                                     "xcast-" + std::to_string(random32()), options.boundedLocalQueue);
                        });
                    if (changeVideo || !selected.tracks)
                        media->startVideo();
                    updateEncodingDiagnostics(*media, selected.selection);
                    {
                        std::lock_guard lock(mutex);
                        snapshot.width = selected.selection.mode.width;
                        snapshot.height = selected.selection.mode.height;
                        snapshot.fps = selected.selection.mode.fps;
                        snapshot.audio = audio;
                        snapshot.muted = muted;
                    }
                    state(SessionState::Streaming, audio ? "正在投屏，系统声音已开启" : "正在无声投屏");
                }
                std::optional<Extension> extension;
                {
                    std::lock_guard lock(extensionMutex);
                    if (!extensionRequests.empty()) {
                        extension = std::move(extensionRequests.front());
                        extensionRequests.pop_front();
                    }
                }
                if (extension && extension->body.value("generation", 0u) == selected.generation) {
                    try {
                        auto reply = control->request(extension->type, extension->body, session, 1000, true);
                        extension->accepted = reply.body == extension->body;
                    } catch (...) {
                        extension->accepted = false;
                    }
                    std::lock_guard lock(extensionMutex);
                    if (extensionReplies.size() < 4)
                        extensionReplies.push_back(std::move(*extension));
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
            cleanStop = true;
        } catch (const std::exception &e) {
            if (!cancelled && !token.stop_requested())
                failure = e.what();
        }
        state(SessionState::Stopping, "正在停止并释放资源…");
        if (media) {
            media->stopAudio();
            media->stopVideo();
        }
        sender.request_stop();
        if (sender.joinable())
            sender.join();
        if (control && session && control->alive()) {
            try {
                control->request("STOP", Json::object(), session, 500);
            } catch (...) {
            }
        }
        cancelled = true;
        if (control)
            control->close();
        heartbeat.request_stop();
        if (heartbeat.joinable())
            heartbeat.join();
        control.reset();
        udp.reset();
        media.reset();
        samples.reset(0, 0);
        samples.finishVideo();
        {
            std::lock_guard lock(mutex);
            if (failure.empty() && !snapshot.error.empty())
                failure = snapshot.error;
            snapshot.audio = false;
            snapshot.error = failure;
        }
        if (!failure.empty())
            state(SessionState::Failed, failure);
        else
            state(SessionState::Idle, cleanStop ? "投屏已停止" : "连接已取消");
    }
};
SessionRuntime::SessionRuntime() : impl_(std::make_unique<Impl>()) {}
SessionRuntime::~SessionRuntime() = default;
void SessionRuntime::start(SessionOptions options, std::shared_ptr<SessionPlatform> service) {
    if (!service) throw std::invalid_argument("Session platform is required");
    impl_->start(std::move(options), std::move(service));
}
void SessionRuntime::stop() {
    impl_->cancelled = true;
    impl_->worker.request_stop();
}
void SessionRuntime::mute(bool value) {
    impl_->muted = value;
}
SessionDiagnostics SessionRuntime::diagnostics() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->diagnostics;
}
SessionSnapshot SessionRuntime::snapshot() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->snapshot;
}
} // namespace xcast
