#include "platform.h"
#include "video_input.h"
#include "xcast/session.h"
#include <algorithm>

namespace xcast::windows {
namespace {
class WindowsPlatform final : public SessionPlatform {
    Options options_;
    SessionDiagnostics diagnostics_;
  public:
    explicit WindowsPlatform(Options options) : options_(std::move(options)) {}
    std::shared_ptr<void> enter() override { return std::make_shared<ComScope>(); }
    std::unique_ptr<MediaPipeline> media(std::atomic_bool &) override {
        if (options_.display.hdr)
            throw std::runtime_error("请先关闭所选显示器的 HDR，再开始投屏。");
        auto capture = chooseCapture(options_.captureBackend);
        diagnostics_ = {capture.backend, capture.reason, ""};
        return createMedia(options_.display, capture.backend);
    }
    SessionDiagnostics diagnostics() const override { return diagnostics_; }
    Device route(Device receiver) override {
        if (receiver.localAddress.empty()) {
            auto remote = endpoint(receiver.address, receiver.port);
            for (auto &a : interfaces())
                if (sameSubnet(a.ipv4, a.prefix, ntohl(remote.sin_addr.s_addr))) {
                    receiver.localAddress = a.address;
                    break;
                }
        }
        return receiver;
    }
    std::unique_ptr<ControlChannel> control(const Device &receiver, std::atomic_bool &cancel) override {
        return std::make_unique<ControlConnection>(receiver, cancel);
    }
    std::unique_ptr<FeedbackTransport> datagrams(const std::string &local) override {
        return std::make_unique<UdpConnection>(local);
    }
    void validate(const Device &receiver) override {
        auto networks = interfaces();
        if (std::none_of(networks.begin(), networks.end(), [&](const auto &network) {
                return network.address == receiver.localAddress;
            }))
            throw std::runtime_error("局域网连接已断开，请重新连接后投屏。");
        auto available = displays();
        if (std::none_of(available.begin(), available.end(), [&](const auto &d) {
                return d.handle == options_.display.handle && d.width == options_.display.width &&
                       d.height == options_.display.height;
            }))
            throw std::runtime_error("显示器或显示模式已改变，请重新选择后投屏。");
    }
    Micros now() const override { return windows::now(); }
    uint64_t ntpNow() const override { return windows::ntpNow(); }
    uint32_t random32() const override { return windows::random32(); }
    void waitFor(Micros us) const override { windows::waitFor(us); }
    std::string installationId() const override { return windows::installationId(); }
    void log(const std::string &text) const override { windows::log(text); }
};
}
struct SessionWorker::Impl { SessionRuntime runtime; };
SessionWorker::SessionWorker() : impl_(std::make_unique<Impl>()) {}
SessionWorker::~SessionWorker() = default;
void SessionWorker::start(Options options) {
    auto platform = std::make_shared<WindowsPlatform>(options);
    impl_->runtime.start({options.receiver, options.display.width, options.display.height,
                          options.audio, "Castora Windows", true}, std::move(platform));
}
void SessionWorker::stop() { impl_->runtime.stop(); }
void SessionWorker::mute(bool value) { impl_->runtime.mute(value); }
SessionSnapshot SessionWorker::snapshot() const { return impl_->runtime.snapshot(); }
Diagnostics SessionWorker::diagnostics() const {
    auto d = impl_->runtime.diagnostics();
    return {d.captureBackend, d.captureReason, d.encoder};
}
} // namespace xcast::windows
