#include "platform.h"
#include "media.h"
#include <catch2/catch_test_macros.hpp>
#include <fcntl.h>
#include <sys/socket.h>
#include <gst/app/gstappsrc.h>
#include <gst/app/gstappsink.h>

using namespace xcast;
using namespace xcast::linux_sender;
TEST_CASE("Linux endpoint validation rejects hostnames and invalid IPv4", "[linux]") {
    CHECK_THROWS(endpoint("localhost", 1)); CHECK_THROWS(endpoint("192.168.1.999", 1));
    auto a = endpoint("192.168.1.2", 45888);
    CHECK(ntohs(a.sin_port) == 45888); CHECK(ntohl(a.sin_addr.s_addr) == 0xc0a80102);
    CHECK_THROWS(route({"", "", "127.0.0.1", "", 45888}));
    CHECK_THROWS(route({"", "", "192.168.1.2", "", 0}));
}
TEST_CASE("Linux descriptor moves preserve ownership and shutdown does not recycle fd", "[linux]") {
    int pair[2]; REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    Socket receiver(pair[1]);
    int descriptor;
    {
        Socket original(pair[0]); Socket moved(std::move(original));
        CHECK(original.get() == -1); descriptor = moved.get();
        moved.shutdown();
        CHECK(fcntl(descriptor, F_GETFD) != -1);
        char c; CHECK(recv(receiver.get(), &c, 1, 0) == 0);
    }
    CHECK(fcntl(descriptor, F_GETFD) == -1);
}
TEST_CASE("Linux connected media transport only receives its peer", "[linux]") {
    UdpConnection sender("127.0.0.1"), peer("127.0.0.1"), outsider("127.0.0.1");
    sender.connect("127.0.0.1", peer.port());
    peer.connect("127.0.0.1", sender.port());
    outsider.connect("127.0.0.1", sender.port());
    REQUIRE(outsider.send(Bytes{9})); REQUIRE(peer.send(Bytes{1, 2, 3}));
    auto until = now() + 500000;
    std::optional<Bytes> received;
    do { received = sender.receive(); if (received) break; waitFor(1000); } while (now() < until);
    REQUIRE(received); CHECK(*received == Bytes{1, 2, 3}); CHECK_FALSE(sender.receive());
}
TEST_CASE("Linux capture probe verifies an actual software encoded IDR", "[.media]") {
    // Explicit opt-in: synthetic video only, no desktop or microphone access.
    initializeMedia();
    Options options; options.display = {"test", "synthetic", 0, 0, 1280, 720, false};
    options.encoder = "x264enc";
    options.maxHeight = 720; options.maxFps = 30;
    std::atomic_bool cancel{};
    auto result = probe(options, cancel);
    CHECK(result.at("encodingVerified") == true); CHECK(result.at("softwareEncoding") == true);
    CHECK(result.at("width") == 1280); CHECK(result.at("fps") == 30);
}
TEST_CASE("Wayland variable-rate odd-sized input negotiates to fixed-rate H264", "[.media]") {
    initializeMedia();
    auto description = std::string("appsrc name=input format=time ! ") + videoConversion(1280, 702, 30) +
        " ! x264enc tune=zerolatency speed-preset=ultrafast ! "
        "video/x-h264,stream-format=byte-stream,alignment=au ! appsink name=output sync=false";
    GError *error = nullptr;
    auto *pipeline = gst_parse_launch(description.c_str(), &error);
    REQUIRE(error == nullptr); REQUIRE(pipeline != nullptr);
    auto *source = GST_APP_SRC(gst_bin_get_by_name(GST_BIN(pipeline), "input"));
    auto *sink = GST_APP_SINK(gst_bin_get_by_name(GST_BIN(pipeline), "output"));
    auto *captureCaps = gst_caps_from_string("video/x-raw,format=BGRx,width=1920,height=1053,"
        "framerate=0/1,max-framerate=15728577/262144");
    auto *inputCaps = encoderInputCaps(captureCaps, 30);
    gst_app_src_set_caps(source, inputCaps);
    gst_caps_unref(inputCaps); gst_caps_unref(captureCaps);
    REQUIRE(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE);
    for (int i = 0; i < 4; ++i) {
        auto *buffer = gst_buffer_new_allocate(nullptr, 1920 * 1053 * 4, nullptr);
        gst_buffer_memset(buffer, 0, 0, 1920 * 1053 * 4);
        GST_BUFFER_PTS(buffer) = i * 50 * GST_MSECOND;
        CHECK(gst_app_src_push_buffer(source, buffer) == GST_FLOW_OK);
    }
    gst_app_src_end_of_stream(source);
    auto *sample = gst_app_sink_try_pull_sample(sink, 5 * GST_SECOND);
    CHECK(sample != nullptr);
    if (sample) {
        auto *caps = gst_sample_get_caps(sample);
        int width = 0, height = 0;
        gst_structure_get_int(gst_caps_get_structure(caps, 0), "width", &width);
        gst_structure_get_int(gst_caps_get_structure(caps, 0), "height", &height);
        CHECK(width == 1280); CHECK(height == 702);
        CHECK(gst_buffer_get_size(gst_sample_get_buffer(sample)) > 0);
        gst_sample_unref(sample);
    }
    gst_element_set_state(pipeline, GST_STATE_NULL);
    gst_object_unref(source); gst_object_unref(sink); gst_object_unref(pipeline);
}
