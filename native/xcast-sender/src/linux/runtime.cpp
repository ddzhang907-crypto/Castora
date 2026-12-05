#include "platform.h"
#include "timer_slack.h"
#include <algorithm>

namespace xcast::linux_sender {
namespace {
class LinuxPlatform final : public SessionPlatform {
    Options options_;
    Micros suspendOffset_{};
    static Micros suspendOffset() {
        timespec time{};
        clock_gettime(CLOCK_BOOTTIME, &time);
        return Micros(time.tv_sec) * 1000000 + time.tv_nsec / 1000 - linux_sender::now();
    }
  public:
    explicit LinuxPlatform(Options options) : options_(std::move(options)), suspendOffset_(suspendOffset()) {}
    std::unique_ptr<SendThreadContext> enterSendThread() override {
        return std::make_unique<SenderTimerSlack>(linux_sender::log);
    }
    std::unique_ptr<MediaPipeline> media(std::atomic_bool &cancel) override { return createMedia(options_, cancel); }
    SessionDiagnostics diagnostics() const override {
        return {options_.display.portal ? "portal-pipewire" : options_.display.id == "test" ? "test-pattern" : "x11",
                options_.display.portal ? "系统授权的屏幕共享" : "本地画面采集", "", "等待编码器关键帧验证", {}};
    }
    Device route(Device receiver) override { return linux_sender::route(std::move(receiver)); }
    std::unique_ptr<ControlChannel> control(const Device &device, std::atomic_bool &cancel) override {
        return std::make_unique<ControlConnection>(device, cancel);
    }
    std::unique_ptr<FeedbackTransport> datagrams(const std::string &local) override {
        return std::make_unique<UdpConnection>(local);
    }
    void validate(const Device &device) override {
        linux_sender::route(device);
        if (std::abs(suspendOffset() - suspendOffset_) > 500000)
            throw std::runtime_error("系统已休眠，请重新开始投屏。");
        if (!options_.display.portal && options_.display.id != "test") {
            auto current = displays();
            auto &source = options_.display;
            if (std::none_of(current.begin(), current.end(), [&](const auto &d) {
                return d.id == source.id && d.x == source.x && d.y == source.y &&
                       d.width == source.width && d.height == source.height;
            })) throw std::runtime_error("屏幕或显示模式已改变，请重新开始投屏。");
        }
    }
    Micros now() const override { return linux_sender::now(); }
    uint64_t ntpNow() const override { return linux_sender::ntpNow(); }
    uint32_t random32() const override { return linux_sender::random32(); }
    void waitFor(Micros us) const override { linux_sender::waitFor(us); }
    std::string installationId() const override { return linux_sender::installationId(); }
    void log(const std::string &text) const override { linux_sender::log(text); }
};
}
void LinuxSender::start(Options options) {
    if ((options.maxHeight != 720 && options.maxHeight != 1080 && options.maxHeight != 2160) ||
        (options.maxFps != 30 && options.maxFps != 60))
        throw std::runtime_error("仅支持 720p/1080p/2160p 与 30/60fps 上限");
    auto platform = std::make_shared<LinuxPlatform>(options);
    runtime_.start({options.receiver, options.display.width, options.display.height,
                    options.audio, "Castora Linux", true}, std::move(platform));
}
} // namespace xcast::linux_sender
