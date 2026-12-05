#pragma once
#include "xcast/core.h"
#include <atomic>

namespace xcast {
// Platform-independent session I/O. Implementations own their sockets and cancellation.
class ControlChannel {
  public:
    virtual ~ControlChannel() = default;
    virtual Message request(const std::string &type, const Json &body = {},
                            std::optional<std::string> session = {}, int timeoutMs = 60000,
                            bool optional = false) = 0;
    virtual void close() = 0;
    virtual bool alive() const = 0;
};
class FeedbackTransport : public DatagramTransport {
  public:
    virtual uint16_t port() const = 0;
    virtual void connect(const std::string &host, uint16_t port) = 0;
    virtual std::optional<Bytes> receive() = 0;
};
struct SessionDiagnostics {
    std::string captureBackend, captureReason, encoder;
    std::string encoderReason;
    std::optional<bool> hardwareEncoding;
};
struct SessionOptions {
    Device receiver;
    int width{}, height{};
    bool audio{true};
    std::string name;
    // Platform opt-in until each sender has validated the bounded local-queue policy.
    bool boundedLocalQueue{};
};
// Created, refreshed and destroyed on the dedicated sender thread, including restarts.
class SendThreadContext {
  public:
    virtual ~SendThreadContext() = default;
    virtual void refresh(Micros now) = 0;
};
class SessionPlatform {
  public:
    virtual ~SessionPlatform() = default;
    // Thread-affine platform initialization must outlive media and sockets.
    virtual std::shared_ptr<void> enter() { return {}; }
    virtual std::unique_ptr<SendThreadContext> enterSendThread() { return {}; }
    virtual std::unique_ptr<MediaPipeline> media(std::atomic_bool &cancelled) = 0;
    virtual SessionDiagnostics diagnostics() const = 0;
    virtual Device route(Device receiver) = 0;
    virtual std::unique_ptr<ControlChannel> control(const Device &, std::atomic_bool &) = 0;
    virtual std::unique_ptr<FeedbackTransport> datagrams(const std::string &local) = 0;
    virtual void validate(const Device &) = 0;
    virtual Micros now() const = 0;
    virtual uint64_t ntpNow() const = 0;
    virtual uint32_t random32() const = 0;
    virtual void waitFor(Micros microseconds) const = 0;
    virtual std::string installationId() const = 0;
    virtual void log(const std::string &) const = 0;
};
class SessionRuntime {
  public:
    SessionRuntime();
    ~SessionRuntime();
    SessionRuntime(const SessionRuntime &) = delete;
    void start(SessionOptions options, std::shared_ptr<SessionPlatform> platform);
    void stop();
    void mute(bool value);
    SessionSnapshot snapshot() const;
    SessionDiagnostics diagnostics() const;
  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace xcast
