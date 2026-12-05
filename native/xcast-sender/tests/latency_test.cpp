#include <catch2/catch_test_macros.hpp>
#include "xcast/latency.h"

using namespace xcast;

TEST_CASE("latency windows are bounded and reject negative clock deltas") {
    LatencyWindow window;
    REQUIRE(window.summary() == "unknown");
    window.add(-1);
    for (int i = 1; i <= 600; ++i) window.add(i);
    REQUIRE(window.summary() == "n=512,p50=344,p95=575,p99=595,max=600");
}
TEST_CASE("encoder timings match output PTS rather than FIFO order") {
    VideoEncodeLatency trace;
    trace.input(1, 100, 120, 125);
    trace.input(2, 200, 220, 225);
    REQUIRE(trace.output(2, 240).captureBegin == 200);
    REQUIRE(trace.output(1, 250).submitted == 125);
    REQUIRE(trace.output(1, 260).captureBegin == 0);
    REQUIRE(trace.output(99, 270).captureBegin == 0);
    REQUIRE(trace.summary().find("encodeUs=[n=2,p50=15,p95=125,p99=125,max=125]") != std::string::npos);
    REQUIRE(trace.summary().find("unmatched=2") != std::string::npos);
    for (int i = 0; i < 129; ++i) trace.input(i, 300, 310, 320);
    REQUIRE(trace.output(0, 400).captureBegin == 0);
    REQUIRE(trace.output(128, 400).captureBegin == 300);
}
TEST_CASE("send diagnostics separate queue pacing and span without comparing remote clocks") {
    VideoSendLatency trace;
    trace.sent({100, 110, 115, 140, 150}, 180, 185, 200, 240, 9999999, true);
    trace.rtt(1000);
    auto result = trace.summary();
    REQUIRE(result.find("sendQueueUs=[n=1,p50=30") != std::string::npos);
    REQUIRE(result.find("packetizeUs=[n=1,p50=5") != std::string::npos);
    REQUIRE(result.find("firstPacketWaitUs=[n=1,p50=15") != std::string::npos);
    REQUIRE(result.find("sendSpanUs=[n=1,p50=40") != std::string::npos);
    REQUIRE(result.find("captureToSendUs=[n=1,p50=140") != std::string::npos);
    REQUIRE(result.find("lastKeyFrame=[ptsUs=9999999,captureToFirstSendUs=100,captureToSendUs=140,sendSpanUs=40]") != std::string::npos);
    trace.sent({}, 180, 185, 200, 240, 9999999, true);
    trace.sent({100, 110, 115, 140, 150}, 180, 185, 200, 190, 9999999, true);
    REQUIRE(trace.summary() == result);
}
