#pragma once
#include "../net/socket.hpp"
#include "airplay.hpp"
#include "music.hpp"
namespace castora::airplay {
struct DacpStatus {
    int state;
    int64_t position = -1, duration = -1;
};
std::optional<DacpStatus> dacp_status(const std::string &body);
Bytes dacp_query(const std::string &identifier);
// Only a record matching the DACP identifier on the active sender is eligible.
std::optional<std::pair<uint16_t, uint32_t>> dacp_srv(const Bytes &, const std::string &identifier);
class Dacp {
  public:
    void identify(const Request &, const std::string &peer);
    Bytes query();
    void discovered(const Bytes &, const std::string &peer);
    void poll(const LiveBackend &, Music &);
    void reset(const LiveBackend &);

  private:
    enum class Operation { Status, CheckPause, CheckResume, Pause, Resume };
    bool begin(Operation);
    void finish(const LiveBackend &, Music &);
    void fail(const LiveBackend &);
    std::string id_, token_, peer_, request_, answer_;
    uint16_t port_ = 0;
    net::Fd socket_;
    size_t sent_ = 0;
    Time::time_point expires_{}, nextQuery_{}, nextStatus_{}, nextProbe_{}, deadline_{};
    Operation operation_ = Operation::Status;
    std::optional<MusicCommand> command_;
    uint64_t queryTrack_ = 0;
    bool controls_ = false, capabilitySent_ = false;
    int reportedState_ = 0;
    std::optional<DacpStatus> state_;
};
} // namespace castora::airplay
