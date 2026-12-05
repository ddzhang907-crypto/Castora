#pragma once
#include "xcast/session.h"
#include <functional>

namespace xcast::linux_sender {
// Owns only the calling sender thread's timer slack; never changes scheduling policy.
class SenderTimerSlack final : public SendThreadContext {
  public:
    using Read = std::function<long()>;
    using Write = std::function<void(unsigned long)>;
    using Log = std::function<void(const std::string &)>;
    static constexpr unsigned long maximumNs = 50000;
    explicit SenderTimerSlack(Log log);
    SenderTimerSlack(Read read, Write write, Log log);
    ~SenderTimerSlack() override;
    SenderTimerSlack(const SenderTimerSlack &) = delete;
    SenderTimerSlack &operator=(const SenderTimerSlack &) = delete;
    void refresh(Micros now) noexcept override;
  private:
    Read read_;
    Write write_;
    Log log_;
    std::optional<unsigned long> original_;
    Micros nextCheck_{};
    bool adjusted_{}, disabled_{};
    void report(const std::string &) noexcept;
};
} // namespace xcast::linux_sender
