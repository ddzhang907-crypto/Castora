#include "encoder.h"
#include "media.h"
#include "platform.h"
#include <catch2/catch_test_macros.hpp>
#include <gst/app/gstappsink.h>
#include <chrono>
#include <cstdlib>
#include <thread>

using namespace xcast;
using namespace xcast::linux_sender;

TEST_CASE("Software thread overrides preserve auto and reject malformed or excessive counts", "[linux][encoder]") {
    CHECK(x264ThreadCount(nullptr) == 0);
    CHECK(x264ThreadCount("0") == 0);
    CHECK(x264ThreadCount("1") == 1);
    CHECK(x264ThreadCount("64") == 64);
    for (auto value : {"", "-1", "+1", " 1", "1 ", "1x", "65", "999999999999999999999"})
        CHECK_THROWS(x264ThreadCount(value));
}

TEST_CASE("Software thread override reaches the real encoder without changing latency settings", "[.media]") {
    initializeMedia();
    auto *element = gst_element_factory_make("x264enc", nullptr);
    REQUIRE(element);
    configureEncoder(element, "x264enc", 30, 2000000, 1);
    guint threads{}, bframes{};
    g_object_get(element, "threads", &threads, "bframes", &bframes, nullptr);
    CHECK(threads == 1); CHECK(bframes == 0);
    configureEncoder(element, "x264enc", 30, 2000000);
    g_object_get(element, "threads", &threads, nullptr);
    CHECK(threads == 0);
    CHECK_THROWS(configureEncoder(element, "x264enc", 30, 2000000, 65));
    gst_object_unref(element);
}

TEST_CASE("HEVC auto tries hardware only and retains failures for AVC fallback", "[linux][encoder]") {
    EncoderSelector selector("auto-hevc");
    std::atomic_bool cancelled{};
    std::vector<std::string> attempts;
    CHECK_THROWS(selector.prepare(cancelled, [&](const auto &name) {
        attempts.push_back(name);
        throw std::runtime_error("hardware unavailable");
    }));
    CHECK(attempts == std::vector<std::string>{"vah265enc", "nvh265enc"});
    CHECK(selector.diagnostics().encoder.empty());
    CHECK(encoderPixelFormat("vah265enc") == "NV12");
    CHECK(encoderPixelFormat("nvh265enc") == "NV12");
}

TEST_CASE("Encoder auto selection requires a successful preparation and records failed attempts", "[linux][encoder]") {
    EncoderSelector selector("auto");
    std::atomic_bool cancelled{};
    std::vector<std::string> attempts;
    selector.prepare(cancelled, [&](const auto &name) {
        attempts.push_back(name);
        if (name == "vah264enc") throw std::runtime_error("driver cannot open device");
        if (name == "nvh264enc") throw std::runtime_error("invalid SPS profile or missing IDR");
    });
    CHECK(attempts == std::vector<std::string>{"vah264enc", "nvh264enc", "x264enc"});
    auto result = selector.diagnostics();
    CHECK(result.encoder == "x264enc"); CHECK_FALSE(result.hardware);
    CHECK(result.reason.find("driver cannot open device") != std::string::npos);
    CHECK(result.reason.find("missing IDR") != std::string::npos);
}
TEST_CASE("Hardware selection stops at the first valid backend and pins subsequent restarts", "[linux][encoder]") {
    EncoderSelector selector("auto");
    std::atomic_bool cancelled{};
    int attempts = 0;
    selector.prepare(cancelled, [&](const auto &name) { ++attempts; CHECK(name == "vah264enc"); });
    CHECK(attempts == 1); CHECK(selector.diagnostics().hardware);
    CHECK_THROWS(selector.prepare(cancelled, [&](const auto &name) {
        ++attempts; CHECK(name == "vah264enc"); throw std::runtime_error("device lost");
    }));
    CHECK(attempts == 2); CHECK(selector.diagnostics().encoder == "vah264enc");
}
TEST_CASE("Explicit encoding failure never falls back and all-auto failure keeps reasons", "[linux][encoder]") {
    std::atomic_bool cancelled{};
    for (const auto &request : {"vah264enc", "nvh264enc", "x264enc", "auto"}) {
        EncoderSelector selector(request);
        int attempts = 0;
        CHECK_THROWS(selector.prepare(cancelled, [&](const auto &) { ++attempts; throw std::runtime_error("unavailable"); }));
        CHECK(attempts == (std::string(request) == "auto" ? 3 : 1));
        CHECK(selector.diagnostics().encoder.empty());
    }
    CHECK_THROWS(EncoderSelector("untrusted ! pipeline"));
}
TEST_CASE("Cancellation prevents subsequent encoder attempts including after successful priming", "[linux][encoder]") {
    for (bool fail : {false, true}) {
        EncoderSelector selector("auto");
        std::atomic_bool cancelled{};
        int attempts = 0;
        CHECK_THROWS(selector.prepare(cancelled, [&](const auto &) {
            ++attempts; cancelled = true;
            if (fail) throw std::runtime_error("interrupted");
        }));
        CHECK(attempts == 1); CHECK(selector.diagnostics().encoder.empty());
        CHECK_THROWS(selector.prepare(cancelled, [&](const auto &) { ++attempts; }));
        CHECK(attempts == 1);
    }
}
TEST_CASE("Encoder property validation rejects unsupported values without a GLib warning", "[linux][encoder]") {
    initializeMedia();
    auto *element = gst_element_factory_make("identity", nullptr);
    REQUIRE(element);
    CHECK(setEncoderProperty(element, "silent", "false"));
    CHECK_THROWS(setEncoderProperty(element, "not-a-property", "1"));
    CHECK_FALSE(setEncoderProperty(element, "not-a-property", "1", false));
    CHECK_THROWS(setEncoderProperty(element, "drop-probability", "2.0"));
    CHECK_FALSE(updateEncoderBitrate(element, 2000000));
    gst_object_unref(element);
}
TEST_CASE("Encoding failure diagnostics stay bounded and retain valid UTF8", "[linux][encoder]") {
    EncoderSelector selector("auto");
    std::atomic_bool cancelled{};
    std::string message;
    for (int i = 0; i < 3000; ++i) message += "错误";
    CHECK_THROWS(selector.prepare(cancelled, [&](const auto &) { throw std::runtime_error(message); }));
    const auto reason = selector.diagnostics().reason;
    CHECK(reason.size() < 6400);
    CHECK(g_utf8_validate(reason.c_str(), reason.size(), nullptr));
}
TEST_CASE("Hardware conversion produces actual NV12 frames without requiring a GPU", "[.media]") {
    initializeMedia();
    for (const auto &encoder : {"vah264enc", "nvh264enc"}) {
        auto description = "videotestsrc num-buffers=1 ! video/x-raw,format=BGRx,width=1920,height=1053 ! " +
            videoConversion(1280, 702, 30, encoder) + " ! appsink name=output sync=false";
        GError *error = nullptr;
        auto *pipeline = gst_parse_launch(description.c_str(), &error);
        REQUIRE(error == nullptr); REQUIRE(pipeline);
        auto *sink = GST_APP_SINK(gst_bin_get_by_name(GST_BIN(pipeline), "output"));
        REQUIRE(gst_element_set_state(pipeline, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE);
        auto *sample = gst_app_sink_try_pull_sample(sink, 5 * GST_SECOND);
        REQUIRE(sample);
        auto *caps = gst_sample_get_caps(sample);
        auto *format = gst_structure_get_string(gst_caps_get_structure(caps, 0), "format");
        REQUIRE(format); CHECK(std::string(format) == "NV12");
        CHECK(gst_buffer_get_size(gst_sample_get_buffer(sample)) == 1280 * 702 * 3 / 2);
        gst_sample_unref(sample);
        gst_element_set_state(pipeline, GST_STATE_NULL);
        gst_object_unref(sink); gst_object_unref(pipeline);
    }
}
TEST_CASE("Auto probe verifies real output and a selected encoder instead of reporting auto", "[.media]") {
    Options options; options.display = {"test", "synthetic", 0, 0, 1920, 1080, false};
    std::atomic_bool cancelled{};
    auto result = probe(options, cancelled);
    CHECK(result.at("encodingVerified") == true);
    CHECK(result.at("requestedEncoder") == "auto");
    CHECK(result.at("encoder") != "auto");
    CHECK(result.at("hardwareEncoding") == (result.at("encoder") != "x264enc"));
    CHECK_FALSE(result.at("encoderReason").get<std::string>().empty());
    CHECK(result.at("width") == 1920); CHECK(result.at("height") == 1080); CHECK(result.at("fps") == 60);
}
TEST_CASE("Hardware IDR acceptance requires an actual available driver", "[.hardware]") {
    initializeMedia();
    const char *requested = std::getenv("XCAST_TEST_ENCODER");
    if (!requested) SKIP("Set XCAST_TEST_ENCODER=vah264enc or nvh264enc on physical GPU hardware");
    REQUIRE((std::string(requested) == "vah264enc" || std::string(requested) == "nvh264enc"));
    auto *factory = gst_element_factory_find(requested);
    if (!factory) SKIP("Hardware plugin/driver unavailable; hardware encoding is NOT verified");
    gst_object_unref(factory);
    Options options; options.encoder = requested;
    options.display = {"test", "synthetic", 0, 0, 1920, 1080, false};
    std::atomic_bool cancelled{};
    auto result = probe(options, cancelled);
    CHECK(result.at("encodingVerified") == true); CHECK(result.at("hardwareEncoding") == true);
    CHECK(result.at("encoder") == requested);
}
TEST_CASE("Slow encoded output keeps recent raw frames instead of accumulating timestamp lag", "[.media]") {
    Options options; options.encoder = "x264enc";
    options.display = {"test", "synthetic", 0, 0, 1280, 720, false};
    std::atomic_bool cancelled{};
    auto media = createMedia(options, cancelled);
    auto caps = media->capabilities();
    auto ladder = selectLadder(caps, caps, 1280, 720);
    REQUIRE_FALSE(ladder.empty());
    std::atomic<int> frames{};
    std::atomic<Micros> age{};
    std::atomic<Micros> firstPts{};
    std::atomic_bool firstIsIdr{};
    media->prepareVideo(ladder.front(), 1, [&](EncodedSample sample) {
        if (++frames == 1) { firstPts = sample.pts; firstIsIdr = sample.keyFrame; }
        age = now() - sample.pts;
        std::this_thread::sleep_for(std::chrono::milliseconds(80)); // Slower than the requested 60 fps.
    });
    std::this_thread::sleep_for(std::chrono::milliseconds(100)); // Leave primed output queued before START.
    auto began = now();
    media->startVideo();
    std::this_thread::sleep_for(std::chrono::milliseconds(2500));
    media->stopVideo();
    CHECK(frames > 10);
    CHECK(firstIsIdr); CHECK(firstPts >= began);
    CHECK(age < 900000);
    CHECK(media->videoFailure().empty());
}
TEST_CASE("Bitrate changes and track rebuilds retain the validated encoder and produce a fresh IDR", "[.media]") {
    Options options; options.encoder = "x264enc"; options.maxFps = 30;
    options.display = {"test", "synthetic", 0, 0, 1280, 720, false};
    std::atomic_bool cancelled{};
    auto media = createMedia(options, cancelled);
    auto caps = media->capabilities();
    auto selection = selectLadder(caps, caps, 1280, 720).front();
    std::atomic<uint32_t> lastGeneration{};
    std::atomic_bool key{};
    auto output = [&](EncodedSample sample) { if (sample.keyFrame) { lastGeneration = sample.generation; key = true; } };
    for (uint32_t generation = 1; generation <= 2; ++generation) {
        selection.bitrate = generation == 1 ? 2500000 : 1500000;
        key = false;
        media->prepareVideo(selection, generation, output);
        media->startVideo();
        auto deadline = now() + 2000000;
        while (!key && now() < deadline) waitFor(1000);
        CHECK(key); CHECK(lastGeneration == generation);
        CHECK(media->encodingDiagnostics()->encoder == "x264enc");
        CHECK_FALSE(media->encodingDiagnostics()->hardware);
        media->bitrate(selection.bitrate - 100000);
        auto restart = media->takeVideoRateRestart();
        if (restart) CHECK(*restart == selection.bitrate - 100000);
        CHECK_FALSE(media->takeVideoRateRestart());
        CHECK(media->videoFailure().empty());
        media->stopVideo();
    }
}
