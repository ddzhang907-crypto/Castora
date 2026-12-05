#include "xcast/tier.h"
#include "xcast/session.h"
#include <catch2/catch_test_macros.hpp>

using namespace xcast;
namespace {
Feedback playback() {
    Feedback feedback;
    feedback.playbackWindowMs = 500;
    feedback.decoded = 30;
    return feedback;
}
Bytes nal(bool hevc, int type, size_t size) {
    Bytes bytes(size, 0x55);
    bytes[0] = uint8_t(hevc ? type << 1 : 0x60 | type);
    if (hevc) bytes[1] = 1;
    return bytes;
}
void append(Bytes& au, const Bytes& bytes) {
    if (bytes.empty()) return;
    au.insert(au.end(), {0, 0, 0, 1});
    au.insert(au.end(), bytes.begin(), bytes.end());
}
size_t actualWire(const std::vector<RtpPacket>& packets) {
    size_t bytes = 0;
    for (const auto& packet : packets) bytes += packet.bytes.size() + 28;
    return bytes;
}
}
TEST_CASE("Local queue grace fits the whole tail and never slides with later frames", "[pacing]") {
    RecoveryProgress progress(true);
    progress.observe(playback(), 350000, 0, false);
    CHECK_FALSE(progress.burstDeadline(0, 400000, {}, 600000));
    CHECK(progress.burstDeadline(0, 400000, {}, 450000) == 500000);
    progress.observe(playback(), 450000, 0, false);
    CHECK_FALSE(progress.burstDeadline(200000, 470000, {}, 510000));
    progress.observeLocalQueue(10, 90000);
    CHECK_FALSE(progress.burstDeadline(200000, 470000, {}, 510000));
    progress.observeLocalQueue(1, 120000);
    CHECK_FALSE(progress.burstDeadline(200000, 470000, {}, 510000));
    progress.observeLocalQueue(1, 90000);
    CHECK(progress.burstDeadline(200000, 470000, {}, 510000) == 700000);
}
TEST_CASE("Weak receiver budgets cannot authorize old local frames and IDR recovery stays separate", "[pacing]") {
    auto deadline = RecoveryProgress::capLocalDeadline(0, receiverTime(TransportBudget::Weak));
    CHECK(deadline == 500000);
    CHECK(495000 <= deadline - 5000);
    CHECK_FALSE(495001 <= deadline - 5000);
    CHECK(RecoveryProgress::capLocalDeadline(0, 120000) == 120000);
    CHECK(RecoveryProgress::capLocalDeadline(1000000, 1400000) == 1400000);
    RecoveryProgress progress(true);
    progress.observe(playback(), 2000000, 0, false);
    // Recorded Android failure: a 1.33s-old ordinary AU was still admitted.
    CHECK_FALSE(progress.burstDeadline(2000000 - 1334641, 2000000, {}, 2008023));
    CHECK(progress.burstDeadline(0, 2000000, 3000000, 3000000) == 4000000);
    progress.observe(playback(), 3600000, 0, false);
    CHECK(progress.burstDeadline(3200000, 3600000, 3000000, 3950000) == 4000000);
    CHECK_FALSE(progress.burstDeadline(3300000, 3990000, 3000000, 4000000));
    progress.reset(); // New track/reference chain cannot reuse previous proof or local grace.
    CHECK_FALSE(progress.burstDeadline(3900000, 4000000, {}, 4020000));
    progress.observe(playback(), 4000000, 0, false);
    CHECK_FALSE(progress.burstDeadline(3000000, 4000000, {}, 4020000));
}
TEST_CASE("Unmigrated platforms retain their existing local grace until explicitly opted in", "[pacing]") {
    CHECK_FALSE(SessionOptions{}.boundedLocalQueue);
    RecoveryProgress existing;
    existing.observe(playback(), 2000000, 0, false);
    CHECK(existing.burstDeadline(2000000 - 1334641, 2000000, {}, 2008023) == 3665359);
    existing.observe(playback(), 2200000, 0, false);
    CHECK(existing.burstDeadline(1000000, 2200000, {}, 3000000) == 4000000);
}
TEST_CASE("Local queue cap starts at offer time without reusing capture or diagnostic timestamps", "[pacing]") {
    SampleQueue queue;
    queue.reset(1, 1, true);
    REQUIRE(queue.offer({Track::Video, 1, 10, 10, true, Bytes{0, 0, 1, 0x65, 1}}, 100000));
    auto key = queue.take(100000);
    REQUIRE(key);
    CHECK(key->enqueued == 100000);
    CHECK(key->captured == 10);
    queue.finishVideo();
    EncodedSample frame{Track::Video, 1, 100000, 100000, false, Bytes{0, 0, 1, 0x61, 1}};
    frame.timing.queued = 99; // Diagnostics must never become policy input.
    REQUIRE(queue.offer(frame, 300000));
    auto delta = queue.take(300000);
    REQUIRE(delta);
    CHECK(delta->enqueued == 300000);
    CHECK(delta->timing.queued == 99);
    CHECK(RecoveryProgress::capLocalDeadline(delta->enqueued, 1500000) == 800000);
}
TEST_CASE("AVC and HEVC wire estimates match RTP fragmentation without consuming sequence numbers", "[pacing]") {
    for (bool hevc : {false, true}) {
        for (size_t mtu : {1172u, 1200u}) {
            for (size_t size : {2u, 1160u, 1188u, 1189u, 40000u}) {
                CAPTURE(hevc, mtu, size);
                VideoPacketizer packetizer(7, 65535, mtu, hevc);
                AvcFormat parameters{nal(hevc, hevc ? 33 : 7, 28), nal(hevc, hevc ? 34 : 8, 9),
                                     hevc ? nal(true, 32, 24) : Bytes{}};
                Bytes payload;
                append(payload, nal(hevc, hevc ? 19 : 5, size));
                Bytes raw;
                append(raw, parameters.sps); // Must be replaced, not counted twice.
                append(raw, parameters.pps);
                raw.insert(raw.end(), payload.begin(), payload.end());
                Bytes transmitted;
                append(transmitted, parameters.vps);
                append(transmitted, parameters.sps);
                append(transmitted, parameters.pps);
                transmitted.insert(transmitted.end(), payload.begin(), payload.end());
                auto predicted = packetizer.wireSize(raw, &parameters);
                auto packets = packetizer.packetize(transmitted, 1234);
                REQUIRE_FALSE(packets.empty());
                CHECK(packets.front().sequence == 65535);
                CHECK(packets.front().timestamp == 1234);
                CHECK((packets.front().bytes[1] & 127) == (hevc ? 100 : 96));
                CHECK(predicted == actualWire(packets));
                CHECK(packetizer.wireSize(transmitted) == predicted);
                MediaPacer pacer;
                pacer.setRate(8000000);
                pacer.reset(0);
                CHECK(pacer.completion(predicted, 0) == Micros(predicted));
            }
        }
    }
}
TEST_CASE("Queued wire cost excludes audio and in-flight AU and includes queued IDR parameter sets", "[pacing]") {
    for (bool hevc : {false, true}) {
        VideoPacketizer packetizer(7, 0, 1172, hevc);
        AvcFormat parameters{nal(hevc, hevc ? 33 : 7, 28), nal(hevc, hevc ? 34 : 8, 9),
                             hevc ? nal(true, 32, 24) : Bytes{}};
        Bytes key, delta;
        append(key, nal(hevc, hevc ? 19 : 5, 40000));
        append(delta, nal(hevc, 1, 10000));
        SampleQueue queue;
        queue.reset(1, 1, true);
        REQUIRE(queue.offer({Track::Video, 1, 0, 0, true, key}, 0));
        REQUIRE(queue.take(0));
        REQUIRE(queue.offer({Track::Audio, 1, 0, 0, false, Bytes(100)}, 0));
        CHECK(queue.videoWireSize(packetizer, parameters) == 0);
        REQUIRE(queue.offer({Track::Video, 1, 1, 1, false, delta}, 1));
        REQUIRE(queue.offer({Track::Video, 1, 2, 2, true, key}, 2));
        auto expected = packetizer.wireSize(delta) + packetizer.wireSize(key, &parameters);
        CHECK(queue.videoWireSize(packetizer, parameters) == expected);
        CHECK(queue.videoCount() == 3);
        queue.finishVideo();
        REQUIRE(queue.takeAudio(3));
        auto next = queue.take(3);
        REQUIRE(next);
        CHECK_FALSE(next->keyFrame);
        CHECK(queue.videoWireSize(packetizer, parameters) == packetizer.wireSize(key, &parameters));
    }
}
