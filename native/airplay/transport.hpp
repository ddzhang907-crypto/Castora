#pragma once
#include "../net/socket.hpp"
#include "airplay.hpp"
#include "plist.hpp"
#include "tracks.hpp"
#include "music.hpp"
#include "remote_command.hpp"
#include "dacp.hpp"
#include "fairplay.hpp"

namespace castora::airplay {
class Transport {
  public:
    explicit Transport(std::string ip) : ip_(std::move(ip)) {}
    Reply request(const Request &r, net::Socket control, const std::string &peer, const LiveBackend &live,
                  const RecordKeys & = {}, const FairPlay * = nullptr, const std::string &shared = {}, const Crypto & = {});
    void watch(fd_set &reads, net::Socket &top) const;
    void poll(const LiveBackend &live, const Crypto &crypto);
    void disconnected(net::Socket control, const LiveBackend &live);
    bool owns(net::Socket control) const { return owner_ == control && control != net::invalid; }
    bool playingAudioOnly() const { return tracks_.recording && tracks_.audio() && !tracks_.mirror(); }
    void yieldAudio() { tracks_.yieldAudio(); }
    bool receiving(net::Socket control) const { return owns(control) && tracks_.receiving(); }
    void identifyRemote(const Request &r, net::Socket control, const std::string &peer) {
        if (owns(control) || control == announcer_) dacp_.identify(r, peer);
    }
    Bytes remoteQuery() { return tracks_.audio() && !tracks_.mirror() ? dacp_.query() : Bytes{}; }
    void remoteAnnouncement(const Bytes &packet, const std::string &peer) { dacp_.discovered(packet, peer); }

  private:
    std::string ip_;
    net::Socket owner_ = net::invalid;
    net::Socket announcer_ = net::invalid;
    plist::Value announced_;
    net::Fd eventListener_, event_, timing_;
    sockaddr_in sender_{};
    std::string session_;
    uint16_t eventPort_ = 0, clockPort_ = 0;
    Time::time_point nextTiming_{};
    std::array<char, 32> timingRequest_{};
    Tracks tracks_;
    Music music_;
    RemoteCommand remote_;
    Dacp dacp_;
    RecordKeys eventKeys_;
    bool secureEventUsed_=false;
    Reply setup(const plist::Value &body, net::Socket control, const std::string &peer,
                const LiveBackend &live, const FairPlay * = nullptr, const std::string &shared = {}, const Crypto & = {});
    void reset(const LiveBackend &live);
};
} // namespace castora::airplay
