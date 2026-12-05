#include <catch2/catch_test_macros.hpp>
#include "../../../native/xcast-sender/src/windows/pixels.h"
#include "../../../native/xcast-sender/src/windows/video_input.h"
#include "../src/presentation.h"
#include <array>
#include <atomic>
#include <cstdlib>

using namespace xcast;
using namespace xcast::windows;
// Explicit opt-in: captures the local desktop into memory; never sends or saves media.
TEST_CASE("Hardware encoder applies bitrate reduction live or requests a video restart", "[.hardware]") {
    PlatformLifetime platform;
    auto screens = displays();
    REQUIRE_FALSE(screens.empty());
    const char* backend = std::getenv("XCAST_TEST_CAPTURE_BACKEND");
    auto media = createMedia(screens.front(), backend ? backend : "auto");
    auto caps = media->capabilities();
    REQUIRE_FALSE(caps.video.empty());
    Selection selection{caps.video.front(), 8000000, 0};
    REQUIRE(selection.mode.maximum >= selection.bitrate);
    std::atomic<uint64_t> bytes{}, frames{};
    auto format = media->prepareVideo(selection, 1, [&](EncodedSample s) {
        bytes += s.bytes.size();
        ++frames;
    });
    REQUIRE_FALSE(format.sps.empty());
    media->startVideo();
    std::this_thread::sleep_for(std::chrono::seconds(3));
    media->bitrate(4000000);
    std::this_thread::sleep_for(std::chrono::seconds(2));
    if (auto restart = media->takeVideoRateRestart()) {
        REQUIRE(*restart == 4000000);
        selection.bitrate = *restart;
        media->prepareVideo(selection, 2, [&](EncodedSample s) {
            bytes += s.bytes.size();
            ++frames;
        });
        media->startVideo();
        std::this_thread::sleep_for(std::chrono::seconds(2));
    }
    CHECK_FALSE(media->takeVideoRateRestart());
    auto begin = now();
    auto before = bytes.load(), beforeFrames = frames.load();
    std::this_thread::sleep_for(std::chrono::seconds(4));
    auto actual = int64_t((bytes.load() - before) * 8000000 / (now() - begin));
    auto count = frames.load() - beforeFrames;
    media->stopVideo();
    INFO("encoded bitrate after 8 to 4 Mbps: " << actual << "; frames: " << count);
    REQUIRE(count >= 30);
    REQUIRE(media->videoFailure().empty());
    CHECK(actual <= 5600000);
}
TEST_CASE("Bilinear capture scaling keeps identity and averages the source center") {
    std::array<uint8_t, 16> source{0, 0, 0, 255, 64, 64, 64, 255, 128, 128, 128, 255, 192, 192, 192, 255};
    std::array<uint8_t, 16> identical{};
    BgraScaler(2, 2, 2, 2).scale(source, identical);
    REQUIRE(source == identical);
    std::array<uint8_t, 4> center{};
    BgraScaler(2, 2, 1, 1).scale(source, center);
    REQUIRE(center == std::array<uint8_t, 4>{96, 96, 96, 255});
    REQUIRE_THROWS(BgraScaler(0, 2, 1, 1));
    REQUIRE_THROWS(BgraScaler(2, 2, 2, 2).scale(source, center));
}
TEST_CASE("Legacy pixel conversion preserves black white and chroma") {
    std::array<uint8_t, 16> pixels{};
    std::array<uint8_t, 6> output{};
    bgraToNv12(pixels, 2, 2, 8, output);
    REQUIRE(output == std::array<uint8_t, 6>{16, 16, 16, 16, 128, 128});
    pixels.fill(255);
    bgraToNv12(pixels, 2, 2, 8, output);
    REQUIRE(output[0] >= 235);
    REQUIRE(output[0] <= 236);
    REQUIRE(output[4] == 128);
    for (int p = 0; p < 4; ++p) {
        pixels[p * 4] = 0;
        pixels[p * 4 + 1] = 0;
        pixels[p * 4 + 2] = 255;
    }
    bgraToNv12(pixels, 2, 2, 8, output);
    REQUIRE(output[0] == 63);
    REQUIRE(output[4] == 102);
    REQUIRE(output[5] == 240);
}
TEST_CASE("Legacy conversion respects stride and rejects odd or short frames") {
    std::array<uint8_t, 24> padded{};
    for (int x = 0; x < 8; ++x)
        padded[12 + x] = 255;
    std::array<uint8_t, 6> output{};
    bgraToNv12(padded, 2, 2, 12, output);
    REQUIRE(output[0] == 16);
    REQUIRE(output[2] >= 235);
    REQUIRE_THROWS(bgraToNv12(padded, 3, 2, 12, output));
    REQUIRE_THROWS(bgraToNv12(padded, 2, 2, 4, output));
    REQUIRE_THROWS(bgraToNv12(padded, 2, 2, 12, std::span(output).first(4)));
}
TEST_CASE("Capture override validates input without initializing modern capture") {
    REQUIRE(chooseCapture("gdi").backend == "gdi");
    REQUIRE_THROWS(chooseCapture("unknown"));
}
TEST_CASE("Presentation exposes one safe action through the session lifecycle") {
    ui::displayLanguage = ui::UiLanguage::Chinese;
    SessionSnapshot s;
    auto view = ui::present(s, false, true, false, true, false);
    REQUIRE_FALSE(view.canAct);
    REQUIRE(view.canSelect);
    REQUIRE(view.action == L"开始投屏");
    REQUIRE(ui::present(s, true, true, true, false, false).canAct);
    s.state = SessionState::Connecting;
    view = ui::present(s, true, true, true, false, false);
    REQUIRE(view.active);
    REQUIRE_FALSE(view.canSelect);
    REQUIRE_FALSE(view.canMute);
    REQUIRE(view.action == L"取消");
    s.state = SessionState::Streaming;
    view = ui::present(s, true, true, true, false, false);
    REQUIRE(view.canMute);
    REQUIRE(view.action == L"停止投屏");
    s.state = SessionState::Stopping;
    REQUIRE_FALSE(ui::present(s, true, true, true, false, false).canAct);
    s.state = SessionState::Failed;
    s.error = "No hardware H.264 encoder accepts the selected Baseline mode";
    view = ui::present(s, true, true, true, false, false);
    REQUIRE(view.canSelect);
    REQUIRE(view.error);
    REQUIRE(view.status.find(L"硬件编码器") != std::wstring::npos);
}

TEST_CASE("Display language changes text without changing session actions") {
    for (auto state : {SessionState::Idle, SessionState::Connecting, SessionState::Preparing,
                       SessionState::Streaming, SessionState::Stopping, SessionState::Failed}) {
        for (bool selected : {false, true}) {
            SessionSnapshot snapshot;
            snapshot.state = state;
            snapshot.error = "No hardware H.264 encoder accepts the selected Baseline mode";
            ui::displayLanguage = ui::UiLanguage::Chinese;
            auto chinese = ui::present(snapshot, selected, true, true, false, false);
            ui::displayLanguage = ui::UiLanguage::English;
            auto english = ui::present(snapshot, selected, true, true, false, false);
            CHECK(chinese.action != english.action);
            CHECK(chinese.status != english.status);
            CHECK(chinese.active == english.active);
            CHECK(chinese.canAct == english.canAct);
            CHECK(chinese.canSelect == english.canSelect);
            CHECK(chinese.canMute == english.canMute);
            CHECK(chinese.error == english.error);
            CHECK(snapshot.error == "No hardware H.264 encoder accepts the selected Baseline mode");
        }
    }
    CHECK(ui::languageFor("zh-CN") == ui::UiLanguage::Chinese);
    CHECK(ui::languageFor("zh-TW") == ui::UiLanguage::Chinese);
    CHECK(ui::languageFor("en-GB") == ui::UiLanguage::English);
    CHECK(ui::languageFor("de-DE") == ui::UiLanguage::English);
    CHECK(ui::languageFor("") == ui::UiLanguage::English);
    ui::displayLanguage = ui::UiLanguage::English;
}
