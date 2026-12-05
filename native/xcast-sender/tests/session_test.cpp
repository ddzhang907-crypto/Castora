#include "xcast/session.h"
#include <catch2/catch_test_macros.hpp>
#include <chrono>
#include <thread>

using namespace xcast;
namespace {
Micros monotonic() {
    return std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}
template<class Predicate> bool eventually(Predicate predicate) {
    auto deadline = monotonic() + 3000000;
    do {
        if (predicate()) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    } while (monotonic() < deadline);
    return false;
}
Capabilities capabilities() { return {{{"test", 1280, 720, 30, 500000, 8000000, 66, 31}}, true, true}; }
struct State {
    std::atomic<int> videoStarts{}, videoStops{}, audioStarts{}, audioStops{}, liveMedia{}, liveControl{}, liveUdp{};
    std::atomic<int> packets{}, premature{}, starts{}, stops{}, updates{}, nextId{10};
    std::atomic<int> boundedQueueStarts{};
    std::atomic<int> contextStarts{}, contextStops{}, contextRefreshes{}, liveContexts{};
    std::atomic_bool wrongContextThread{}, failSend{};
    std::atomic_bool streaming{}, rejectConfig{}, routeFailure{}, cancelledDuringPrepare{};
    bool tracks{true};
    std::optional<EncodingDiagnostics> encoding;
    mutable std::mutex mutex;
    std::vector<Json> configs;
    std::thread::id sessionThread;
    std::thread::id sendThread;
};
class ThreadContext final : public SendThreadContext {
    std::shared_ptr<State> state_;
    const std::thread::id thread_{std::this_thread::get_id()};
  public:
    explicit ThreadContext(std::shared_ptr<State> state) : state_(std::move(state)) {
        if (thread_ == state_->sessionThread) state_->wrongContextThread = true;
        state_->sendThread = thread_;
        ++state_->contextStarts; ++state_->liveContexts;
    }
    ~ThreadContext() override {
        if (thread_ != std::this_thread::get_id()) state_->wrongContextThread = true;
        ++state_->contextStops; --state_->liveContexts;
    }
    void refresh(Micros) override {
        if (thread_ != std::this_thread::get_id()) state_->wrongContextThread = true;
        ++state_->contextRefreshes;
    }
};
class Media final : public MediaPipeline {
    std::shared_ptr<State> state_;
    std::atomic_bool &cancelled_;
    Output output_;
    std::jthread thread_;
    uint32_t generation_{};
    bool audio_{};
  public:
    Media(std::shared_ptr<State> state, std::atomic_bool &cancel) : state_(state), cancelled_(cancel) { ++state_->liveMedia; }
    ~Media() override { stopVideo(); stopAudio(); --state_->liveMedia; }
    Capabilities capabilities() override { return ::capabilities(); }
    AvcFormat prepareVideo(const Selection &, uint32_t generation, Output output) override {
        stopVideo(); output_ = output; generation_ = generation;
        while (state_->cancelledDuringPrepare && !cancelled_)
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        if (cancelled_) throw std::runtime_error("cancelled during prepare");
        // Priming must be discarded when CONFIG/START completes.
        output_({Track::Video, generation_, monotonic(), monotonic(), true, {0, 0, 0, 1, 0x65, 0x01}, {}});
        return {{0x67, 66, 0, 31}, {0x68, 0}};
    }
    void startVideo() override {
        ++state_->videoStarts;
        thread_ = std::jthread([this](std::stop_token token) {
            while (!token.stop_requested() && !cancelled_) {
                auto at = monotonic();
                output_({Track::Video, generation_, at, at, true, {0, 0, 0, 1, 0x65, 0x01}, {}});
                std::this_thread::sleep_for(std::chrono::milliseconds(33));
            }
        });
    }
    void stopVideo() override {
        if (thread_.joinable()) { thread_.request_stop(); thread_.join(); ++state_->videoStops; }
    }
    void bitrate(int) override {}
    void requestIdr() override {}
    bool startAudio(bool, uint32_t, Output) override { audio_ = true; ++state_->audioStarts; return true; }
    void stopAudio() override { if (audio_) { audio_ = false; ++state_->audioStops; } }
    std::string videoFailure() const override { return {}; }
    bool audioHealthy() const override { return audio_; }
    std::optional<EncodingDiagnostics> encodingDiagnostics() const override { return state_->encoding; }
};
class Control final : public ControlChannel {
    std::shared_ptr<State> state_;
    bool alive_{true};
  public:
    explicit Control(std::shared_ptr<State> state) : state_(state) { ++state_->liveControl; }
    ~Control() override { --state_->liveControl; }
    Message request(const std::string &type, const Json &body, std::optional<std::string> session, int, bool) override {
        if (type == "HELLO") {
            Json features = {"negotiation", "realtimeV2", "adaptiveBitrate"};
            if (state_->tracks) features.push_back("trackUpdates");
            return {"CAPS", 1, "session", {{"role", "receiver"}, {"deviceId", "receiver"},
                {"videoMirror", true}, {"playbackAudio", true}, {"features", features},
                {"media", capabilitiesJson(capabilities())}}};
        }
        if (type == "CONFIG" || type == "UPDATE_TRACKS") {
            if (state_->rejectConfig) throw std::runtime_error("CONFIG rejected");
            { std::lock_guard lock(state_->mutex); state_->configs.push_back(body); }
            if (type == "UPDATE_TRACKS") ++state_->updates;
            return {type == "CONFIG" ? "READY" : "TRACKS_READY", 2, session,
                {{"config", body}, {"udpPort", 40000}, {"feedbackSsrc", 0xdeadbeef}}};
        }
        if (type == "START") { state_->streaming = true; ++state_->starts; return {"STARTED", 3, session, body}; }
        if (type == "STOP") { state_->streaming = false; ++state_->stops; return {"STOPPED", 4, session, body}; }
        return {"PONG", 5, session, body};
    }
    void close() override { alive_ = false; }
    bool alive() const override { return alive_; }
};
class Udp final : public FeedbackTransport {
    std::shared_ptr<State> state_;
  public:
    explicit Udp(std::shared_ptr<State> state) : state_(state) { ++state_->liveUdp; }
    ~Udp() override { --state_->liveUdp; }
    uint16_t port() const override { return 40001; }
    void connect(const std::string &, uint16_t) override {}
    bool send(std::span<const uint8_t>) override {
        if (state_->liveContexts != 1 || state_->sendThread != std::this_thread::get_id())
            state_->wrongContextThread = true;
        if (state_->failSend) throw std::runtime_error("test transport failure");
        ++state_->packets;
        if (!state_->streaming) ++state_->premature;
        return true;
    }
    std::optional<Bytes> receive() override { return {}; }
};
class Platform final : public SessionPlatform {
  public:
    std::shared_ptr<State> state{std::make_shared<State>()};
    std::shared_ptr<void> enter() override { state->sessionThread = std::this_thread::get_id(); return {}; }
    std::unique_ptr<SendThreadContext> enterSendThread() override { return std::make_unique<ThreadContext>(state); }
    std::unique_ptr<MediaPipeline> media(std::atomic_bool &cancel) override { return std::make_unique<Media>(state, cancel); }
    SessionDiagnostics diagnostics() const override { return {"test", "test platform", "test"}; }
    Device route(Device receiver) override {
        if (state->routeFailure) throw std::runtime_error("not a direct subnet");
        return receiver;
    }
    std::unique_ptr<ControlChannel> control(const Device &, std::atomic_bool &) override { return std::make_unique<Control>(state); }
    std::unique_ptr<FeedbackTransport> datagrams(const std::string &) override { return std::make_unique<Udp>(state); }
    void validate(const Device &) override {}
    Micros now() const override { return monotonic(); }
    uint64_t ntpNow() const override { return uint64_t(4000000000) << 32; }
    uint32_t random32() const override { return ++state->nextId; }
    void waitFor(Micros us) const override { std::this_thread::sleep_for(std::chrono::microseconds(std::min<Micros>(us, 1000))); }
    std::string installationId() const override { return "test-sender"; }
    void log(const std::string &text) const override {
        if (text.starts_with("transport localQueueLimitUs=500000")) ++state->boundedQueueStarts;
    }
};
SessionOptions options() { return {{"receiver", "test receiver", "192.168.1.2", "192.168.1.1", 40000}, 1280, 720, true, "test sender"}; }
}
TEST_CASE("Session sends only after START and cleans up across repeated sessions", "[session]") {
    auto platform = std::make_shared<Platform>();
    auto &s = *platform->state;
    SessionRuntime runtime;
    for (int cycle = 0; cycle < 5; ++cycle) {
        runtime.start(options(), platform);
        REQUIRE(eventually([&] { return runtime.snapshot().state == SessionState::Streaming; }));
        REQUIRE(eventually([&] { return s.packets > cycle; }));
        runtime.stop();
        REQUIRE(eventually([&] { return runtime.snapshot().state == SessionState::Idle; }));
        REQUIRE(s.liveMedia == 0); REQUIRE(s.liveControl == 0); REQUIRE(s.liveUdp == 0);
    }
    REQUIRE(s.premature == 0); REQUIRE(s.starts == 5); REQUIRE(s.stops == 5);
    REQUIRE(s.audioStarts == s.audioStops); REQUIRE(s.videoStarts == s.videoStops);
    CHECK(s.contextStarts == 5); CHECK(s.contextStops == 5); CHECK(s.liveContexts == 0);
    CHECK(s.contextRefreshes > 0); CHECK_FALSE(s.wrongContextThread);
}
TEST_CASE("Muting with track updates preserves video identity", "[session]") {
    auto p = std::make_shared<Platform>();
    SessionRuntime r; r.start(options(), p);
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Streaming; }));
    r.mute(true);
    REQUIRE(eventually([&] { return r.snapshot().muted && !r.snapshot().audio; }));
    r.mute(false);
    REQUIRE(eventually([&] { return !r.snapshot().muted && r.snapshot().audio; }));
    r.stop(); REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Idle; }));
    std::lock_guard lock(p->state->mutex);
    REQUIRE(p->state->configs.size() == 3);
    auto &c = p->state->configs;
    CHECK(c[0]["video"] == c[1]["video"]); CHECK(c[1]["video"] == c[2]["video"]);
    CHECK_FALSE(c[1].contains("audio")); CHECK(c[0]["audio"]["ssrc"] != c[2]["audio"]["ssrc"]);
    CHECK(p->state->starts == 1); CHECK(p->state->updates == 2);
}
TEST_CASE("Session reports actual fallback encoder through start and track updates", "[session]") {
    auto p = std::make_shared<Platform>();
    p->state->encoding = EncodingDiagnostics{"x264enc", "VA device unavailable; software selected", false};
    SessionRuntime r; r.start(options(), p);
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Streaming; }));
    CHECK(r.diagnostics().encoder == "x264enc");
    CHECK(r.diagnostics().encoderReason == p->state->encoding->reason);
    CHECK(r.diagnostics().hardwareEncoding == std::optional<bool>(false));
    r.mute(true);
    REQUIRE(eventually([&] { return p->state->updates > 0 && !r.snapshot().audio; }));
    CHECK(r.diagnostics().encoder == "x264enc");
    r.stop();
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Idle; }));
}
TEST_CASE("Legacy mute rebuilds through CONFIG START", "[session]") {
    auto p = std::make_shared<Platform>(); p->state->tracks = false;
    SessionRuntime r; r.start(options(), p);
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Streaming; }));
    r.mute(true);
    REQUIRE(eventually([&] { return r.snapshot().muted && !r.snapshot().audio; }));
    r.stop(); REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Idle; }));
    CHECK(p->state->starts == 2); CHECK(p->state->updates == 0);
}
TEST_CASE("Bounded local queue opt-in survives worker restart without changing wire configuration", "[session]") {
    auto p = std::make_shared<Platform>(); p->state->tracks = false;
    auto selected = options(); selected.boundedLocalQueue = true;
    SessionRuntime r; r.start(selected, p);
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Streaming && p->state->packets > 0; }));
    CHECK(p->state->boundedQueueStarts == 1);
    r.mute(true);
    REQUIRE(eventually([&] { return r.snapshot().muted && p->state->boundedQueueStarts == 2; }));
    r.stop();
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Idle; }));
    CHECK(p->state->liveMedia == 0); CHECK(p->state->liveControl == 0); CHECK(p->state->liveUdp == 0);
    CHECK(p->state->premature == 0);
    CHECK(p->state->contextStarts == 2); CHECK(p->state->contextStops == 2);
    CHECK(p->state->liveContexts == 0); CHECK_FALSE(p->state->wrongContextThread);
    std::lock_guard lock(p->state->mutex);
    REQUIRE(p->state->configs.size() == 2);
    for (const auto& config : p->state->configs) {
        CHECK_FALSE(config.contains("boundedLocalQueue"));
        CHECK_FALSE(config.contains("adaptiveTransport")); // Old receiver still uses its original protocol.
    }
}
TEST_CASE("Rejected configuration does not start capture output or leak resources", "[session]") {
    auto p = std::make_shared<Platform>(); p->state->rejectConfig = true;
    SessionRuntime r; r.start(options(), p);
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Failed; }));
    CHECK(r.snapshot().error == "CONFIG rejected"); CHECK(p->state->videoStarts == 0);
    CHECK(p->state->packets == 0); CHECK(p->state->liveMedia == 0);
    CHECK(p->state->liveControl == 0); CHECK(p->state->liveUdp == 0);
    CHECK(p->state->contextStarts == 0);
}
TEST_CASE("Transport exceptions release the sender thread context on its owning thread", "[session]") {
    auto p = std::make_shared<Platform>(); p->state->failSend = true;
    SessionRuntime r; r.start(options(), p);
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Failed; }));
    CHECK(r.snapshot().error == "test transport failure");
    CHECK(p->state->contextStarts == 1); CHECK(p->state->contextStops == 1);
    CHECK(p->state->liveContexts == 0); CHECK_FALSE(p->state->wrongContextThread);
}
TEST_CASE("Cancellation interrupts media preparation", "[session]") {
    auto p = std::make_shared<Platform>(); p->state->cancelledDuringPrepare = true;
    SessionRuntime r; r.start(options(), p);
    REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Preparing; }));
    r.stop(); REQUIRE(eventually([&] { return r.snapshot().state == SessionState::Idle; }));
    CHECK(p->state->liveMedia == 0); CHECK(p->state->packets == 0);
}
