#pragma once
#include "../net/socket.hpp"
#include "airplay.hpp"
namespace castora::airplay {
// One outstanding command on the sender's negotiated event TCP channel.
class RemoteCommand {
  public:
    void poll(net::Fd &event, const LiveBackend &, uint64_t track, int64_t duration);
    void cancel(const LiveBackend &);

  private:
    uint32_t sequence_ = 0;
    std::optional<MusicCommand> pending_;
    std::string outgoing_, incoming_;
    size_t sent_ = 0;
    Time::time_point deadline_{};
};
} // namespace castora::airplay
