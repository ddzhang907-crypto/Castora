#include "media_sender/session.h"
#include "media_sender/http_range.h"
#include <catch2/catch_test_macros.hpp>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>

using namespace media_sender;
namespace {
bool until(std::function<bool()> predicate, int milliseconds = 4000) {
    auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(milliseconds);
    do { if (predicate()) return true; std::this_thread::sleep_for(std::chrono::milliseconds(10)); } while (std::chrono::steady_clock::now() < end);
    return predicate();
}
struct Catalog : IMediaCatalog {
    MediaItem inspect(const std::filesystem::path &path, Kind kind, Cancellation) override {
        MediaItem m; m.path = path; m.title = path.string(); m.kind = kind; m.mime = kind == Kind::Image ? "image/png" : "video/mp4"; m.bytes = 123; return m;
    }
};
struct Publisher : IMediaPublisher {
    std::atomic<int> alive{}, count{};
    struct Lease : MediaLease { std::atomic<int> *alive; ~Lease() override { --*alive; } };
    std::shared_ptr<MediaLease> publish(const MediaItem &, const PublicationRoute &, Cancellation c) override {
        c.check(); auto value = std::make_shared<Lease>(); value->alive = &alive; ++alive;
        value->url = "http://127.0.0.1/media/" + std::to_string(++count); return value;
    }
};
struct Control : IRendererControl {
    std::mutex mutex;
    RemoteState remote;
    std::atomic<int> sets{}, stops{}, queries{}, pauses{};
    std::atomic<bool> blocked{}, entered{}, reject{}, blockedSet{}, enteredSet{};
    PublicationRoute route(const Renderer &) const override { return {"127.0.0.1", "127.0.0.1"}; }
    void setMedia(const Renderer &, const MediaItem &, const std::string &url, Cancellation) override {
        ++sets; if (reject) throw Error(ErrorCode::Unsupported, "Unsupported MIME");
        { std::lock_guard lock(mutex); remote.uri = url; remote.state = State::Stopped; remote.durationMs = 100000; remote.canPause = remote.canSeek = true; }
        enteredSet = true;
        while (blockedSet) std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    void play(const Renderer &, Cancellation) override { std::lock_guard lock(mutex); remote.state = State::Playing; }
    void pause(const Renderer &, Cancellation) override { ++pauses; std::lock_guard lock(mutex); remote.state = State::Paused; }
    void stop(const Renderer &, Cancellation) override { ++stops; std::lock_guard lock(mutex); remote.state = State::Stopped; }
    void seek(const Renderer &, int64_t ms, Cancellation) override { std::lock_guard lock(mutex); remote.positionMs = ms; }
    void volume(const Renderer &, int, Cancellation) override {}
    void mute(const Renderer &, bool, Cancellation) override {}
    RemoteState query(const Renderer &, Cancellation) override {
        ++queries; entered = true;
        while (blocked) std::this_thread::sleep_for(std::chrono::milliseconds(10));
        std::lock_guard lock(mutex); return remote;
    }
};
struct Fixture {
    std::shared_ptr<Control> control = std::make_shared<Control>();
    std::shared_ptr<Publisher> publisher = std::make_shared<Publisher>();
    MediaCastSession session{control, publisher, std::make_shared<Catalog>()};
    Renderer renderer{"fixture", "TV", "127.0.0.1", std::make_shared<RendererRoute>()};
    uint64_t add(Kind kind = Kind::Video) {
        session.addFiles({"first", "second"}, kind);
        REQUIRE(until([&] { auto s = session.snapshot(); return (kind == Kind::Video ? s.videos : s.images).size() == 2; }));
        auto s = session.snapshot(); return (kind == Kind::Video ? s.videos : s.images).front().id;
    }
};
}
TEST_CASE("Range uses 64-bit offsets and RFC response distinctions") {
    constexpr uint64_t size = 5ULL * 1024 * 1024 * 1024;
    auto range = byteRange("bytes=4294967296-4294967300", size);
    REQUIRE(range.status == 206); REQUIRE(range.first == 4294967296ULL); REQUIRE(range.length == 5);
    REQUIRE(byteRange("bytes=-6", 10).first == 4);
    REQUIRE(byteRange("bytes=8-", 10).length == 2);
    REQUIRE(byteRange("bytes=8-99", 10).length == 2);
    REQUIRE(byteRange("bytes=10-", 10).status == 416);
    REQUIRE(byteRange("bytes=9-2", 10).status == 416);
    REQUIRE(byteRange("bytes=-0", 10).status == 416);
    REQUIRE(byteRange("bytes=18446744073709551616-", 10).status == 416);
    REQUIRE(byteRange("bytes=0-1,4-5", 10).status == 200);
    REQUIRE(byteRange("", 10).length == 10);
}
TEST_CASE("Media replacement keeps lists and releases leases on stop") {
    Fixture f; auto first = f.add(); f.session.start(f.renderer, first);
    REQUIRE(until([&] { return f.session.snapshot().state == State::Playing; }));
    f.session.next(1);
    REQUIRE(until([&] { return f.session.snapshot().currentId != first && f.session.snapshot().state == State::Playing; }));
    REQUIRE(f.control->sets == 2);
    f.session.remove(f.session.snapshot().currentId);
    f.session.stop();
    REQUIRE(until([&] { return f.session.snapshot().state == State::Idle && f.publisher->alive == 0; }));
    REQUIRE(f.session.snapshot().videos.size() == 2);
}
TEST_CASE("Late query cannot resurrect a cancelled session") {
    Fixture f; auto first = f.add(); f.control->blocked = true; f.session.start(f.renderer, first);
    bool entered = until([&] { return f.control->entered.load(); });
    f.session.stop();
    auto stopping = f.session.snapshot().state;
    f.control->blocked = false;
    REQUIRE(entered); REQUIRE(stopping == State::Stopping);
    REQUIRE(until([&] { return f.session.snapshot().state == State::Idle; }));
    REQUIRE(f.publisher->alive == 0);
}
TEST_CASE("Receiver errors revoke published resources and allow retry") {
    Fixture f; auto first = f.add(); f.control->reject = true; f.session.start(f.renderer, first);
    REQUIRE(until([&] { return f.session.snapshot().state == State::Failed; }));
    REQUIRE(f.publisher->alive == 0); REQUIRE(f.session.snapshot().errorCode == ErrorCode::Unsupported);
    f.control->reject = false; f.session.start(f.renderer, first);
    REQUIRE(until([&] { return f.session.snapshot().state == State::Playing; }));
}
TEST_CASE("Cancelling after SetURI acceptance still stops the partial remote session") {
    Fixture f; auto first = f.add(); f.control->blockedSet = true;
    f.session.start(f.renderer, first);
    auto accepted = until([&] { return f.control->enteredSet.load(); });
    f.session.stop();
    f.control->blockedSet = false;
    REQUIRE(accepted);
    REQUIRE(until([&] { return f.session.snapshot().state == State::Idle; }));
    REQUIRE(f.control->stops == 1);
    REQUIRE(f.publisher->alive == 0);
}
TEST_CASE("Image slideshow pause does not send transport Pause") {
    Fixture f; auto first = f.add(Kind::Image); f.session.start(f.renderer, first);
    REQUIRE(until([&] { return f.session.snapshot().state == State::Playing; }));
    f.session.slideshow(true, 3, false);
    REQUIRE(until([&] { return f.session.snapshot().slideshow; }));
    REQUIRE(until([&] { return f.session.snapshot().currentId != first; }, 6000));
    f.session.slideshow(false, 3, false);
    REQUIRE(until([&] { return !f.session.snapshot().slideshow; }));
    REQUIRE(f.control->pauses == 0);
}
TEST_CASE("Another controller taking the URI ends local control without stopping it") {
    Fixture f; auto first = f.add(); f.session.start(f.renderer, first);
    REQUIRE(until([&] { return f.session.snapshot().state == State::Playing; }));
    { std::lock_guard lock(f.control->mutex); f.control->remote.uri = "http://other/movie.mp4"; }
    REQUIRE(until([&] { return f.session.snapshot().state == State::Failed; }));
    REQUIRE(f.session.snapshot().errorCode == ErrorCode::Replaced); REQUIRE(f.control->stops == 0); REQUIRE(f.publisher->alive == 0);
    f.session.stop(); // Shell shutdown/lifecycle may call Stop again after takeover.
    REQUIRE(until([&] { return f.session.snapshot().state == State::Idle; }));
    REQUIRE(f.control->stops == 0);
}
