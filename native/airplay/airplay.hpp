#pragma once
#include "../media/backend.hpp"
#include <array>
#include <chrono>
#include <cstdint>
#include <deque>
#include <map>
#include <memory>
#include <optional>
#include <string>
#include <vector>

namespace castora::airplay {
using Bytes = std::vector<uint8_t>;
using Time = std::chrono::steady_clock;
struct DiscoveryProfile {
    uint32_t features;
    const char *model, *source_version;
    bool has_raop() const { return (features & (1u << 30)) != 0; }
};
inline constexpr DiscoveryProfile video_profile{0x11, "Castora1,1", "1.0"};
// Legacy sender discovery contract for interoperability testing until the mirror transport is ready.
inline constexpr DiscoveryProfile mirror_discovery_profile{0x527FFFF7, "AppleTV3,2", "220.68"};
enum class Service { AirPlay, Raop };
struct Identity {
    std::string name, raop_name, host, device_id, pairing_id, public_key;
    std::array<uint8_t, 4> address;
    uint16_t port;
    DiscoveryProfile profile;
    Identity numbered(unsigned number) const;
};
Identity identity(std::string name, const std::string &uuid, const std::string &ip, int port,
                  const std::string &public_key);
Bytes discovery_txt(const Identity &, Service);
std::string info_plist(const Identity &);
enum class DnsRoute { Ignore, Unicast, Multicast, Conflict };
struct DnsReply {
    DnsRoute route = DnsRoute::Ignore;
    Bytes packet;
};
DnsReply answer(const Bytes &, const Identity &, bool legacy);
Bytes announcement(const Identity &, bool goodbye = false);
Bytes probe(const Identity &);
struct Request {
    std::string method, path, version, body;
    std::map<std::string, std::string> headers;
    std::string header(const std::string &key) const;
};
// Returns 0 for incomplete, 200 for one complete message, otherwise the HTTP status to return.
int read_request(const std::string &, Request &, size_t &consumed);
struct Selection {
    std::string url;
    double start = 0;
    std::string session, item;
    bool seconds = false;
    std::optional<bool> youtube;
};
std::optional<Selection> selection(const Request &);
struct Reply {
    int code = 200;
    std::string body, type;
    bool reverse = false;
    std::string headers;
    const char *traceStage = nullptr;
};
// Platform crypto operates on bytes only. Connection state and the signed transcript belong to C++.
enum class Primitive { Agree, Sign, Verify, Sha512, AesCtr, Random, SrpPublic, SrpShared, Mac512, Seal, Open, AesCbc };
using Crypto = std::function<std::string(Primitive, const std::string &, const std::string &)>;
using StageTrace = std::function<void(const char *, int)>;
enum class SampleFormat { AvcConfig, Avc, Pcm16, AacLc, AacEld };
struct MusicCommand {
    uint64_t id, revision;
    int64_t position;
    enum Kind { Seek, Pause, Resume } kind = Seek;
};
struct LiveBackend {
    std::function<int(bool)> open;
    std::function<int(const media::Command &)> replaceAudio;
    std::function<bool(SampleFormat,const char *,size_t,int64_t,int,int)> sample;
    std::function<bool()> active;
    std::function<void()> stop, flush;
    std::function<void(const std::string &, const std::string &, const std::optional<std::string> &)> metadata;
    std::function<void(int64_t, int64_t, bool, uint64_t)> progress;
    std::function<void(double)> volume;
    std::function<std::optional<MusicCommand>(bool seek)> command;
    std::function<void(uint64_t,bool)> ack;
    std::function<void(bool controls, int state)> remoteStatus;
};
struct ResourceRead {
    uint64_t id;
    std::string uri, range;
};
struct ResourceBackend {
    std::function<std::optional<ResourceRead>()> take;
    std::function<int(uint64_t, const std::string &, int, const std::string &, const std::string &)> deliver;
    std::function<void()> retry;
};
class AdSkip {
  public:
    void reset(bool enabled = false, std::string root = {});
    std::optional<ResourceRead> take(const ResourceBackend &, Time::time_point now = Time::now());
    std::optional<int> deliver(uint64_t id, const std::string &url, int code, const std::string &range,
                               const std::string &data, const ResourceBackend &, Time::time_point now = Time::now());
    void poll(const ResourceBackend &, Time::time_point now = Time::now());
    int64_t position(Time::time_point now = Time::now()) const;
  private:
    void inspect(const std::string &url, const std::string &data, const ResourceBackend &, Time::time_point);
    void finish(const ResourceBackend &, bool useRefreshed);
    void fetch(std::string url);
    std::string root_, original_, refreshed_;
    std::optional<ResourceRead> held_, request_;
    std::deque<std::pair<uint64_t, std::string>> completed_;
    uint64_t next_ = uint64_t(1) << 62;
    int originalCode_ = 0;
    unsigned attempts_ = 0;
    bool enabled_ = false, sent_ = false, skipping_ = false;
    Time::time_point deadline_{}, started_{};
};
class Pairing {
  public:
    Reply handle(const Request &, const Identity &, const Crypto &);
    bool pending() const { return awaitingFreshChallenge_ || !cipher_.empty(); }
    bool verified() const { return verified_; }
    std::string shared() const { return verified_ ? shared_ : std::string{}; }

  private:
    std::string cipher_, transcript_, peer_, shared_;
    bool verified_ = false, keyFetched_ = false, awaitingFreshChallenge_ = false;
};
class Control {
  public:
    explicit Control(Identity id, bool skipYoutubeAds = false) : identity_(std::move(id)), skipYoutubeAds_(skipYoutubeAds) {}
    void renamed(const Identity &id) { identity_ = id; }
    Reply serve(const Request &, const std::string &peer, media::Backend &, const ResourceBackend & = {});
    void tick(media::Backend &, const ResourceBackend & = {});
    std::string event(const std::string &owner) const;
    std::string resourceEvent(const std::string &owner, const ResourceBackend &);
    std::string itemEvent(const std::string &owner);
    void reverseLost(const std::string &who,const ResourceBackend &r) { if(who==owner_ && r.retry)r.retry(); }
    static std::string client(const Request &, const std::string &peer);

  private:
    Identity identity_;
    std::string owner_, uri_, item_, previous_;
    double initial_ = 0;
    bool seconds_ = false;
    uint64_t playerId_ = 1;
    std::deque<std::pair<std::string,std::string>> notices_;
    std::map<std::string,std::string> properties_;
    bool itemEnded_=false;
    const bool skipYoutubeAds_;
    bool youtube_ = false;
    AdSkip ads_;
    void notice(const std::string &field,const std::string &value,const std::string &reason = {});
    media::Playback snapshot_;
};
class Server {
  public:
    Server(const std::string &ip, int prefix, std::string name, const std::string &uuid,
           const std::string &public_key, bool skipYoutubeAds = false);
    ~Server();
    int port() const;
    bool ready() const;
    void pump(media::Backend &, int timeout, const Crypto &crypto = {}, const StageTrace &trace = {},
              const LiveBackend &live = {}, const ResourceBackend &resources = {});

  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace castora::airplay
