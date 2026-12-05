#pragma once
#include "../net/socket.hpp"
#include "airplay.hpp"
#include "plist.hpp"
namespace castora::airplay {
net::Fd endpoint(const std::string &ip, int type, uint16_t &port);
class Tracks {
  public:
    Reply configure(const plist::Value &streams, const std::string &ip, const LiveBackend &live,
                    bool secure=false, const Crypto & = {});
    bool setMediaKey(const std::string &keyIv);
    bool hasMediaKey() const { return !mediaKeyIv_.empty(); }
    bool mirror() const { return mirrorListen_.s != net::invalid; }
    bool audio() const { return audio_.s != net::invalid; }
    bool any() const { return mirror() || audio(); }
    int rate() const { return rate_; }
    bool receiving() const { return lastMedia_!=Time::time_point{} && Time::now()-lastMedia_<std::chrono::seconds(30); }
    int start(const LiveBackend &live);
    void yieldAudio();
    void stop(const LiveBackend &live);
    void remove(uint64_t type, const LiveBackend &live);
    void flush(const LiveBackend &live);
    void watch(fd_set &reads, net::Socket &top) const;
    bool poll(const sockaddr_in &peer, const LiveBackend &live, const Crypto & = {});
    bool recording = false;

  private:
    net::Fd mirrorListen_, mirror_, audio_, audioControl_;
    uint16_t mirrorPort_ = 0, audioPort_ = 0, audioControlPort_ = 0, expectedSeq_ = 0;
    uint64_t mirrorId_ = 0;
    uint32_t lastRtp_ = 0;
    uint64_t extendedRtp_ = 0;
    bool haveRtp_ = false;
    uint16_t resendPort_=0,requestSeq_=0;
    int payloadType_=96;
    std::map<uint16_t,std::string> reorder_;
    size_t reorderBytes_=0;
    Time::time_point gapSince_{},lastMedia_{};
    int ct_ = 0, rate_ = 44100, channels_ = 2, samplesPerFrame_ = 352, nalWidth_ = 4;
    bool audioYielded_ = false;
    std::string records_, config_;
    std::string audioKey_;
    std::string mediaKeyIv_, mirrorKeyIv_;
    uint64_t videoOffset_ = 0;
    bool videoIn(const char *, size_t, const LiveBackend &, const Crypto &);
    bool audioIn(char *, size_t, const LiveBackend &);
    bool enqueue(const sockaddr_in &,char *,size_t,const LiveBackend &,const Crypto &);
    bool drainAudio(const LiveBackend &);
};
} // namespace castora::airplay
