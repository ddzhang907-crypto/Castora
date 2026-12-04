#pragma once
#include <chrono>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <optional>
#include <string>
#include <vector>

namespace castora::dlna {
using Time = std::chrono::steady_clock;
using Fields = std::map<std::string, std::string>;
using Values = std::vector<std::pair<std::string, std::string>>;
constexpr size_t header_limit = 8192, body_limit = 65536;
const std::string device_type = "urn:schemas-upnp-org:device:MediaRenderer:1";

enum class Service { Transport, Rendering, Connection };
std::string type(Service service);
std::string path(Service service);
std::string device_xml(const std::string &name, const std::string &uuid);
std::string service_xml(Service service);
std::string xml(const std::string &text);
std::string lower(std::string text);
std::string sink_formats();

struct Http {
    std::string method, target, body;
    Fields headers;
};
struct Response {
    int code;
    std::string body;
    Fields headers{};
};
// 0 means incomplete, 200 means one complete request, other values are HTTP errors.
int parse_http(const std::string &bytes, Http &request, bool datagram = false);
std::string serialize(const Response &response);
std::optional<std::string> search_target(const Http &request, const std::vector<std::string> &targets);

enum class Action { Load, Play, Pause, Stop, Seek, Volume, Mute };
struct Command {
    Action action;
    std::string uri, mime, title, artist;
    int64_t value = 0;
};
enum class State { Empty, Stopped, Buffering, Playing, Paused, Error, Ended };
struct Playback {
    State state = State::Empty;
    int64_t duration = -1, position = 0;
    int volume = 100;
    bool muted = false, seekable = false;
};
struct Backend {
    std::function<int(const Command &)> command; // 0 or a UPnP action error
    std::function<Playback()> playback;
};
class Renderer {
  public:
    Renderer(std::string name, std::string uuid);
    Response control(const Http &, const std::string &peer, Backend &);
    std::string changes(Service service, const Playback &, const std::string &peer) const;
    void refresh(const Playback &);
    const std::string name, uuid;
    uint64_t revision = 0;

  private:
    std::string owner, uri, metadata, mime;
    bool retained = false;
    Time::time_point expires{};
    int invoke(Service, const std::string &action, const Fields &args, const std::string &peer, Backend &,
               Values &result);
};
class Server {
  public:
    Server(const std::string &address, int prefix, std::string name, std::string uuid);
    ~Server();
    Server(const Server &) = delete;
    Server &operator=(const Server &) = delete;
    int port() const;
    void pump(Backend &backend, int wait_ms);

  private:
    struct Impl;
    std::unique_ptr<Impl> impl;
};
} // namespace castora::dlna
