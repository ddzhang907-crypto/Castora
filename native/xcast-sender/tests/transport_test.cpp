#include "xcast/tier.h"
#include <catch2/catch_test_macros.hpp>
#include <catch2/catch_approx.hpp>
#include <fstream>
using namespace xcast;
namespace {
Bytes hex(const std::string& value) {
    Bytes bytes;
    for (size_t i = 0; i < value.size(); i += 2)
        bytes.push_back(uint8_t(std::stoul(value.substr(i, 2), nullptr, 16)));
    return bytes;
}
Selection selection(int bitrate = 8000000) {
    return {{"hardware", 1920, 1080, 60, 500000, 16000000, 66, 42}, bitrate, 0};
}
} // namespace
TEST_CASE("Kotlin and native transport share normative vectors") {
    std::ifstream input(std::string(XCAST_TEST_DATA) + "/transport.json");
    REQUIRE(input.good());
    Json v;
    input >> v;
    for (auto& row : v["unwrap"])
        CHECK(unwrap(row[0], row[1], row[2]) == row[3].get<int64_t>());
    CHECK(opusHeader() == hex(v["opusHeader"]));
    CHECK(audioPacket(Bytes{0xfc, 1, 2}, true, 9, 65535, 480).bytes == hex(v["opusPacket"]));
    CHECK(audioPacket(Bytes{0xfc, 1, 2}, false, 9, 65535, 480).bytes == hex(v["aacPacket"]));
    auto feedback = parseFeedback(hex(v["ccfb"]));
    REQUIRE(feedback);
    REQUIRE(feedback->congestion.size() == 1);
    CHECK(feedback->congestion[0].begin == 65535);
    CHECK(feedback->congestion[0].metrics == std::vector<uint16_t>{0x8200, 0, 0xa000});
    auto malformed = hex(v["ccfb"]);
    malformed[malformed.size() - 5] = 1;
    CHECK_FALSE(parseFeedback(malformed));
    TransportPolicy policy;
    for (auto& r : v["budget"])
        CHECK(int(policy.select(TransportBudget(r[0].get<int>()), r[1], r[2], r[3], r[4], r[5], r[6])) ==
              r[7].get<int>());
    RepairBudget repairs;
    for (auto& r : v["repair"]) {
        if (r[0].get<int>())
            repairs.source(r[0], r[1]);
        CHECK(repairs.allow(r[2], r[1]) == r[3].get<bool>());
    }
}
TEST_CASE("CCFB observes clock differences and never counts overlapping acknowledgements twice") {
    auto run = [](Micros offset) {
        PacketFeedbackTracker tracker;
        std::optional<PacketTiming> result;
        for (int i = 0; i <= 40; ++i) {
            auto sent = i * 10000LL;
            tracker.sent({Bytes(1000), uint16_t(i), 5, 0}, sent);
            auto receive = offset + sent + i * 1000;
            Feedback f;
            f.congestion.push_back({5, uint32_t((receive + 20000) * 65536 / 1000000), uint16_t(i), {0x8014}});
            result = tracker.feedback(f, sent + 40000);
            REQUIRE(result);
            CHECK_FALSE(tracker.feedback(f, sent + 40001));
        }
        return *result;
    };
    auto a = run(1000000), b = run(600000000);
    CHECK(a.trend == Catch::Approx(b.trend).margin(.005));
    CHECK(a.trend > .03);
    CHECK(a.excess >= 19000);
    CHECK(a.excess <= 21000);
    CHECK(a.sentBps == 822400); // Actual 1000-byte RTP packets plus 28 bytes, every 10ms.
    CHECK(b.sentBps == a.sentBps);
}
TEST_CASE("FEC reconstructs a lost wraparound source and cannot cross an access unit") {
    ShortFecEncoder encoder(9);
    std::vector<RtpPacket> packets;
    std::optional<RtpPacket> parity;
    VideoPacketizer packetizer(7, 65532, 1172);
    for (int i = 0; i < 8; ++i) {
        auto p = packetizer.packetize(Bytes{0, 0, 0, 1, 0x61, uint8_t(i)}, 100).front();
        packets.push_back(p);
        parity = encoder.offer(p, i * 1000);
    }
    REQUIRE(parity);
    CHECK(parity->bytes.size() <= 1200);
    CHECK(read16(parity->bytes, 20) == 65532);
    Bytes recovered(parity->bytes.begin() + 28, parity->bytes.end());
    auto length = read16(parity->bytes, 24);
    for (size_t i = 0; i < packets.size(); ++i)
        if (i != 3) {
            length ^= uint16_t(packets[i].bytes.size());
            for (size_t j = 0; j < packets[i].bytes.size(); ++j)
                recovered[j] ^= packets[i].bytes[j];
        }
    recovered.resize(length);
    CHECK(recovered == packets[3].bytes);
    for (int i = 0; i < 7; ++i)
        CHECK_FALSE(encoder.offer(packets[i], 20000 + i * 1000));
    auto different = packetizer.packetize(Bytes{0, 0, 0, 1, 0x61, 0}, 101).front();
    CHECK_FALSE(encoder.offer(different, 27000));
}
TEST_CASE("realtime feedback separates local waiting from measured network loss") {
    RealtimeController rate(selection(), 1, 0, 128000, true);
    rate.tick(100000, 0, 60, 8000000);
    for (int i = 1; i <= 20; ++i) {
        Micros now = i * 200000;
        Feedback f;
        f.generation = 1;
        f.sequence = i;
        f.intervalMs = 200;
        f.received = f.expected = 100;
        f.decoded = 12;
        f.playbackWindowMs = 200;
        REQUIRE(rate.feedback(f, now, 10000));
        CHECK_FALSE(rate.feedback(f, now, 10000));
        rate.timing({0, 0, now - 100000, now - 1000, missingTime, 1000, 0, 400000, 10000000, 0, 40}, now);
        rate.tick(now, 600000, 60, 8000000);
    }
    CHECK(rate.networkBudget == 8000000);
    CHECK(rate.healthy);
    rate.update(selection(), 2, 0, false, 4100000);
    CHECK(rate.networkBudget == 8000000);
    auto cut = rate.tick(10000000, 0, 60, 8000000);
    REQUIRE(cut);
    CHECK(cut->encoder == 7200000);
    // An idle desktop does not create repeated delivery-timeout cuts.
    CHECK_FALSE(rate.tick(11000000, 0, 0, 0));
}
TEST_CASE("recovery grace keeps original deadline and needs fresh decoder evidence") {
    RecoveryProgress proof;
    CHECK_FALSE(proof.burstDeadline(0, 1000000, 3000000, 2000000));
    Feedback f;
    f.receiveQueueUs = 10000;
    f.decodeQueueUs = 20000;
    f.playbackWindowMs = 500;
    f.decoded = 30;
    proof.observe(f, 1000000, 500000, false);
    CHECK(proof.caughtUp(1100000, 3, 90000));
    CHECK(proof.burstDeadline(0, 1100000, 3000000, 3900000) == 4000000);
    CHECK_FALSE(proof.burstDeadline(0, 1100000, 3000000, 4000000));
    f.playbackWindowMs = 0;
    f.decoded = 0;
    proof.observe(f, 2200000, 500000, false);
    CHECK_FALSE(proof.burstDeadline(0, 2200000, 3000000, 3000000));
}
TEST_CASE("tier fallback observes sustained queue and does not penalize a draining burst") {
    auto first = selection();
    auto second = first;
    second.mode.fps = 30;
    second.mode.level = 40;
    second.tier = 1;
    second.bitrate = 5000000;
    AdaptiveTier tiers({first, second}, 0);
    std::optional<TierDecision> change;
    for (Micros now = 0; now <= 14000000 && !change; now += 100000) {
        MediaLoad l;
        l.now = now;
        l.target = l.networkBudget = 8000000;
        l.encoded = 8000000;
        l.frames = 60;
        l.queue = 700000;
        l.adaptationReady = true;
        l.feedbackSerial = now / 100000;
        change = tiers.observe(l);
    }
    REQUIRE(change);
    CHECK(change->index == 1);
    CHECK(change->reason == "sender_queue_persistent");
    tiers.applied(*change, 15000000);
    CHECK(tiers.index == 1);
}
TEST_CASE("persistent clean-ingress RTT and forward delivery deficit protect load during observation") {
    RealtimeController rate(selection(), 1, 0, 0, true);
    uint32_t sequence = 0;
    auto report = [&](Micros now, Micros rtt) {
        Feedback f;
        f.generation = 1; f.sequence = ++sequence; f.intervalMs = 200;
        f.expected = f.received = 100;
        f.hasIngress = f.kernelTimestamps = true;
        f.ingressQueueUs = 1000;
        REQUIRE(rate.feedback(f, now, rtt));
        if (now >= 2200000)
            rate.timing({0, 120000, now - 500000, now - 1000, missingTime, 1000, 0, 500000, 4000000, 0, 40, 10000000}, now);
        return rate.tick(now, 0, 60, rate.bitrate);
    };
    for (Micros now = 100000; now <= 2000000; now += 100000) CHECK_FALSE(report(now, 8000));
    TierRatePolicy observation;
    observation.observing = true; // Ordinary continuity observation cannot mask this signal.
    rate.tierPolicy(observation);
    std::optional<RateDecision> cut;
    Micros at = 0;
    for (Micros now = 2200000; now <= 10000000 && !cut; now += 200000) {
        cut = report(now, 250000); at = now;
    }
    REQUIRE(cut);
    CHECK(cut->reason == "persistent_network_rtt");
    CHECK(cut->encoder == 7200000);
    CHECK(rate.networkCongested);
    // The same old RTT cannot be consumed again without newly accepted RR reports.
    for (Micros now = at + 100000; now <= at + 900000; now += 100000)
        CHECK_FALSE(rate.tick(now, 0, 60, rate.bitrate));
}
TEST_CASE("RTT protection tolerates short spikes and rejects receiver pressure and duplicates") {
    for (int scenario = 0; scenario < 8; ++scenario) {
        RealtimeController rate(selection(), 1, 0, 0, true);
        for (int i = 1; i <= 70; ++i) {
            INFO("scenario=" << scenario << "; i=" << i);
            Micros now = i * 100000LL;
            Feedback f;
            f.generation = scenario == 6 && i > 21 ? 2 : 1;
            f.sequence = scenario == 3 && i > 21 ? 21 : i; f.intervalMs = 100;
            f.expected = f.received = 100;
            f.hasIngress = scenario != 1; f.kernelTimestamps = scenario != 7;
            // Falling receiver work is intentionally not network-delay evidence.
            f.ingressQueueUs = scenario == 2 && i > 20 ? 1000000 - i * 10000 : 1000;
            bool high = scenario == 0 ? i >= 30 && i <= 33 : i > 20;
            rate.feedback(f, now, high ? 250000 : 8000);
            if (scenario == 4) // High RTT with healthy forward delivery must not collapse quality.
                rate.timing({0, 0, now - 500000, now - 1000, missingTime, 1000, 0, 500000, 10000000, 0, 40}, now);
            else if (scenario == 5 ? i == 16 : i >= 21)
                rate.timing({0, 120000, now - 500000, now - 1000, missingTime, 1000, 0, 500000, 4000000, 0, 40, 10000000}, now);
            // Avoid independent feedback timeout policy in the duplicate-only case.
            if ((scenario == 3 || scenario == 6) && i > 29) break;
            CHECK_FALSE(rate.tick(now, 0, 60, 8000000));
        }
        CHECK(rate.networkBudget == 8000000);
    }
}

namespace {
Json qualityScenarios(const char* group) {
    std::ifstream input(std::string(XCAST_TEST_DATA) + "/quality-adaptation.json");
    REQUIRE(input.good());
    Json data;
    input >> data;
    return data[group];
}
void replayQuality(const Json& row, const std::function<std::string(Micros, const std::string&, Micros)>& sample) {
    INFO(row["name"].get<std::string>());
    Micros ms = 0;
    std::string decision;
    for (auto& phase : row["phases"]) {
        for (Micros offset = 100; offset <= phase[0].get<Micros>(); offset += 100) {
            ms += 100;
            decision = sample(ms, phase[1], offset);
            if (!decision.empty()) break;
        }
        if (!decision.empty()) break;
    }
    CHECK(decision == row.value("reason", std::string{}));
    if (!decision.empty() && row.contains("earliestMs")) {
        CHECK(ms >= row["earliestMs"].get<Micros>());
        CHECK(ms <= row["latestMs"].get<Micros>());
    }
}
}
TEST_CASE("Windows and Android share rate recovery scenarios") {
    for (auto& row : qualityScenarios("rate")) {
        RealtimeController c(selection(), 1, 0, 128000, true);
        replayQuality(row, [&](Micros ms, const std::string& kind, Micros offset) {
            auto now = ms * 1000;
            if (kind != "missing") {
                Feedback f;
                f.generation = 1; f.sequence = uint32_t(ms); f.intervalMs = 100;
                f.expected = 100; f.received = kind == "loss" ? 80 : 100;
                f.hasIngress = f.kernelTimestamps = true;
                f.ingressQueueUs = kind == "receiver" ? 100000 : kind == "receiver_draining" ? 1000000 - offset * 100 : 1000;
                c.feedback(f, now, kind.starts_with("rtt") ? 250000 : kind == "loss" ? 100000 : 8000);
                auto excess = kind.starts_with("rtt") ? 120000 : kind == "deep" || kind == "draining" ? 400000 : 0;
                PacketTiming timing{0, excess, now - 500000, now - 1000, missingTime, 0,
                    kind == "draining" ? -20000 : 0, 500000,
                    kind.starts_with("rtt") && kind != "rtt_delivered" ? 4000000 : 10000000, 0, 40,
                    kind == "rtt_unknown" ? 0 : 10000000};
                c.timing(timing, now);
            }
            auto decision = c.tick(now, 0, 60, 8000000);
            if (decision) CHECK(decision->encoder == 7200000);
            return decision ? decision->reason : std::string{};
        });
    }
}
TEST_CASE("Windows and Android share conservative tier recovery scenarios") {
    Capabilities caps{videoCandidates(1920, 1080), true, true};
    auto ladder = selectLadder(caps, caps, 1920, 1080);
    REQUIRE(ladder.size() == 4);
    for (auto& row : qualityScenarios("tier")) {
        auto initial = row.value("initial", 0);
        AdaptiveTier c(std::vector<Selection>(ladder.begin() + initial, ladder.end()), 0);
        uint64_t decoded = 0;
        replayQuality(row, [&](Micros ms, const std::string& kind, Micros) {
            if (kind != "stall") decoded += 6;
            MediaLoad l;
            l.now = ms * 1000; l.target = l.networkBudget = kind.starts_with("low") ? 500000 : 8000000;
            l.encoded = 8000000; l.frames = 60; l.decodeQueue = kind.ends_with("pressure") ? 250000 : 0;
            l.feedbackAge = kind == "missing" ? 1500000 : 0;
            l.decoded = decoded; l.playbackFresh = true; l.adaptationReady = true;
            l.feedbackSerial = l.playbackSerial = ms; l.expected = l.received = ms * 3; l.playbackWindowMs = 100;
            auto decision = c.observe(l);
            if (decision) {
                CHECK(decision->index == 1);
                l.now += 100000;
                CHECK_FALSE(c.observe(l));
            }
            return decision ? decision->reason : std::string{};
        });
    }
}

TEST_CASE("Windows and Android share UHD and QHD recovery scenarios for both codecs") {
    for (bool hevc : {false, true}) {
        Capabilities caps{videoCandidates(3840, 2160), true, true};
        if (hevc) for (auto& mode : caps.video) {
            mode.mime = "video/hevc"; mode.profile = 1; mode.level = hevcLevel(mode.width, mode.height, mode.fps);
        }
        auto ladder = selectLadder(caps, caps, 3840, 2160);
        REQUIRE(ladder.size() == 8);
        for (auto& row : qualityScenarios("extendedTier")) {
            auto initial = row.value("initial", 0);
            AdaptiveTier c(std::vector<Selection>(ladder.begin() + initial, ladder.end()), 0);
            uint64_t decoded = 0;
            replayQuality(row, [&](Micros ms, const std::string& kind, Micros) {
                if (kind != "stall") decoded += 6;
                MediaLoad l;
                l.now = ms * 1000; l.target = l.networkBudget = kind.starts_with("low") ? 500000 : 64000000;
                l.encoded = 64000000; l.frames = 60; l.decodeQueue = kind.ends_with("pressure") ? 250000 : 0;
                l.feedbackAge = kind == "missing" ? 1500000 : 0;
                l.decoded = decoded; l.playbackFresh = true; l.adaptationReady = true;
                l.feedbackSerial = l.playbackSerial = ms; l.expected = l.received = ms * 3; l.playbackWindowMs = 100;
                auto decision = c.observe(l);
                if (decision) {
                    CHECK(decision->index == 1);
                    l.now += 100000;
                    CHECK_FALSE(c.observe(l));
                }
                return decision ? decision->reason : std::string{};
            });
        }
    }
}
