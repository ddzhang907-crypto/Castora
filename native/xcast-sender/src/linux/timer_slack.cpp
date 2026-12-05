#include "timer_slack.h"
#include <cerrno>
#include <sys/prctl.h>
#include <system_error>

namespace xcast::linux_sender {
SenderTimerSlack::SenderTimerSlack(Log log)
    : SenderTimerSlack([]() -> long {
        auto value = prctl(PR_GET_TIMERSLACK, 0UL, 0UL, 0UL, 0UL);
        if (value < 0) throw std::system_error(errno, std::generic_category(), "PR_GET_TIMERSLACK");
        return value;
    }, [](unsigned long value) {
        if (prctl(PR_SET_TIMERSLACK, value, 0UL, 0UL, 0UL) < 0)
            throw std::system_error(errno, std::generic_category(), "PR_SET_TIMERSLACK");
    }, std::move(log)) {}

SenderTimerSlack::SenderTimerSlack(Read read, Write write, Log log)
    : read_(std::move(read)), write_(std::move(write)), log_(std::move(log)) {}

void SenderTimerSlack::report(const std::string &message) noexcept {
    try { if (log_) log_("event=sender_timer_slack " + message); } catch (...) {}
}

void SenderTimerSlack::refresh(Micros now) noexcept {
    if (disabled_ || now < nextCheck_) return;
    nextCheck_ = now + 200000;
    try {
        auto before = read_();
        if (before <= 0) throw std::runtime_error("Invalid timer slack");
        if (!original_) original_ = static_cast<unsigned long>(before);
        if (static_cast<unsigned long>(before) > maximumNs) {
            write_(maximumNs);
            adjusted_ = true;
            auto applied = read_();
            if (applied != static_cast<long>(maximumNs))
                throw std::runtime_error("Timer slack update not accepted");
            report("previousNs=" + std::to_string(before) + " appliedNs=" + std::to_string(applied));
        }
    } catch (const std::exception &error) {
        disabled_ = true;
        report("unavailable=" + std::string(error.what()));
    } catch (...) {
        disabled_ = true;
        report("unavailable=unknown");
    }
}

SenderTimerSlack::~SenderTimerSlack() {
    if (!original_ || !adjusted_) return;
    try {
        // Preserve any newer external setting instead of overwriting it on shutdown.
        if (read_() == static_cast<long>(maximumNs)) write_(*original_);
    } catch (...) {}
}
} // namespace xcast::linux_sender
