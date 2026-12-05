#pragma once
#include "platform.h"

namespace xcast::linux_sender {
// Owns one user-authorized portal session and its PipeWire remote until capture stops.
class PortalCapture {
  public:
    explicit PortalCapture(std::atomic_bool &cancelled);
    ~PortalCapture();
    PortalCapture(const PortalCapture &) = delete;
    int fd() const;
    uint32_t node() const;
    std::string target() const;
    std::pair<int, int> size() const;
    bool closed();
  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace xcast::linux_sender
