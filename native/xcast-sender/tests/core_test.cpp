#include "xcast/core.h"
#include <catch2/catch_test_macros.hpp>
using namespace xcast;
namespace {
EncodedSample video(bool key, uint32_t gen = 1, Micros time = 0) {
    return {Track::Video, gen, time, time, key, Bytes(100, 1)};
}
} // namespace
TEST_CASE("bounded sample queue requires an IDR and isolates track generations") {
    SampleQueue q;
    q.reset(1, 1);
    CHECK_FALSE(q.offer(video(false), 0));
    CHECK(q.needsIdr());
    CHECK(q.offer(video(true), 0));
    CHECK_FALSE(q.offer(video(false, 2), 0));
    CHECK(q.offer({Track::Audio, 1, 0, 0, false, Bytes(10)}, 0));
    REQUIRE(q.take(0)->track == Track::Audio);
    REQUIRE(q.take(0)->keyFrame);
    CHECK(q.bytes() == 100);
    CHECK_FALSE(q.take(0));
    q.finishVideo();
    q.resetAudio(2);
    CHECK_FALSE(q.offer({Track::Audio, 1, 0, 0, false, Bytes(10)}, 0));
    CHECK(q.offer(video(false), 0));
    CHECK(q.take(0));
}
TEST_CASE("video overflow drops dependent chain while audio remains independently available") {
    SampleQueue q;
    q.reset(1, 1);
    CHECK(q.offer(video(true), 0));
    for (int i = 0; i < 15; ++i)
        CHECK(q.offer(video(false), 0));
    CHECK_FALSE(q.offer(video(false), 0));
    CHECK(q.needsIdr());
    CHECK(q.bytes() == 0);
    CHECK(q.offer({Track::Audio, 1, 0, 0, false, Bytes(10)}, 0));
    CHECK(q.take(0)->track == Track::Audio);
    CHECK_FALSE(q.offer(video(false), 0));
    CHECK(q.offer(video(true), 0));
    CHECK_FALSE(q.take(600000));
    CHECK(q.needsIdr());
}
TEST_CASE("pacer accounts for UDP overhead and bounds idle credit") {
    MediaPacer p;
    p.setRate(8000000);
    p.reset(0);
    CHECK(p.due(972, 0) == 0);
    CHECK(p.due(972, 0) == 1000);
    CHECK(p.due(972, 1000000) == 1000000);
    for (int i = 0; i < 5; ++i)
        p.due(972, 1000000);
    CHECK(p.due(972, 1000000) > 1000000);
}
TEST_CASE("retransmission is once only and never extends packet expiry") {
    RetransmissionCache cache;
    RtpPacket p{Bytes(100), 65535, 7, 4};
    cache.put(p, 100, 200);
    CHECK_FALSE(cache.take(8, 65535, 150));
    CHECK(cache.take(7, 65535, 150));
    CHECK_FALSE(cache.take(7, 65535, 151));
    cache.put({Bytes(100), 0, 7, 4}, 160, 180);
    CHECK_FALSE(cache.take(7, 0, 181));
}
TEST_CASE("rate feedback is scoped to generation and repeated reports do not compound reductions") {
    RateController r;
    Selection s{{"test", 1280, 720, 30, 500000, 6000000, 66, 31}, 3000000, 3};
    r.reset(s, 1, 0);
    Feedback f;
    f.hasApp = true;
    f.generation = 2;
    f.sequence = 1;
    f.expected = 100;
    f.received = 80;
    CHECK_FALSE(r.feedback(f, 2000000, 0));
    f.generation = 1;
    CHECK_FALSE(r.feedback(f, 2000000, 0));
    f.sequence = 2;
    auto decision = r.feedback(f, 2600000, 0);
    REQUIRE(decision);
    CHECK(decision->encoder < 3000000);
    int target = r.bitrate();
    CHECK_FALSE(r.feedback(f, 2700000, 0));
    CHECK(r.bitrate() == target);
}
TEST_CASE("new IDR supersedes stale pending video without touching in-flight AU or audio") {
    SampleQueue q;
    q.reset(1, 1, true);
    REQUIRE(q.offer(video(true), 0));
    REQUIRE(q.take(0)); // Keep the current AU in flight.
    REQUIRE(q.offer(video(false, 1, 100000), 100000));
    REQUIRE(q.offer({Track::Audio, 1, 250000, 250000, false, Bytes(10)}, 250000));
    REQUIRE(q.offer(video(true, 1, 300000), 300000));
    CHECK(q.dropped() == 1);
    CHECK(q.bytes() == 210);
    REQUIRE(q.takeAudio(300000));
    CHECK_FALSE(q.take(300000));
    q.finishVideo();
    auto key = q.take(300000);
    REQUIRE(key); CHECK(key->keyFrame); CHECK(key->pts == 300000);
    q.finishVideo();
    // Initial recovery ends at 3s, not 3.3s after the replacement IDR.
    REQUIRE(q.offer(video(false, 1, 2000000), 2000000));
    CHECK_FALSE(q.take(3100000));
    CHECK(q.needsIdr());
}
TEST_CASE("steady-state half-second queue bound drops a dependent chain and requests recovery") {
    SampleQueue q;
    q.reset(1, 1, true);
    REQUIRE(q.offer(video(true), 0)); REQUIRE(q.take(0)); q.finishVideo();
    REQUIRE(q.offer(video(false, 1, 4000000), 4000000));
    CHECK_FALSE(q.take(4500001));
    CHECK(q.needsIdr());
    CHECK_FALSE(q.offer(video(false, 1, 4600000), 4600000));
    REQUIRE(q.offer(video(true, 1, 4700000), 4700000));
    CHECK(q.take(4700000)->keyFrame);
}
