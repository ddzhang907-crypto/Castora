#pragma once
#include <atomic>
#include <chrono>
#include <cstdint>
#include <filesystem>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace media_sender {
enum class Kind { Video, Image };
enum class State { Idle, Preparing, Playing, Paused, Stopped, Stopping, Failed };
enum class ErrorCode { None, File, Unsupported, Network, Receiver, Replaced, Busy, Cancelled };
struct Error : std::runtime_error {
    ErrorCode code;
    Error(ErrorCode value, const std::string &message) : std::runtime_error(message), code(value) {}
};
struct Cancellation {
    std::shared_ptr<std::atomic<uint64_t>> generation;
    uint64_t expected{};
    bool cancelled() const { return generation && generation->load() != expected; }
    void check() const { if (cancelled()) throw Error(ErrorCode::Cancelled, "Operation cancelled"); }
};
struct Thumbnail {
    int width{}, height{};
    std::vector<uint8_t> bgra;
};
struct MediaItem {
    uint64_t id{};
    Kind kind{};
    std::filesystem::path path;
    std::string title, mime;
    uint64_t bytes{};
    int64_t durationMs{-1};
    std::shared_ptr<const Thumbnail> thumbnail;
};
// Only the discovery/control adapter interprets this opaque route.
struct RendererRoute { virtual ~RendererRoute() = default; };
struct Renderer {
    std::string id, name, address;
    std::shared_ptr<const RendererRoute> route;
};
struct DiscoverySnapshot {
    std::vector<Renderer> devices;
    bool searching{};
    std::string error;
};
struct PublicationRoute { std::string localAddress, receiverAddress; };
struct MediaLease {
    std::string url;
    virtual ~MediaLease() = default;
};
struct RemoteState {
    State state{State::Stopped};
    std::string uri;
    int64_t positionMs{}, durationMs{-1};
    int volume{100};
    bool muted{}, canPause{}, canSeek{}, canVolume{}, canMute{};
};
class IRendererDiscovery {
  public:
    virtual ~IRendererDiscovery() = default;
    virtual void refresh() = 0;
    virtual DiscoverySnapshot snapshot() const = 0;
};
class IRendererControl {
  public:
    virtual ~IRendererControl() = default;
    virtual PublicationRoute route(const Renderer &) const = 0;
    virtual void setMedia(const Renderer &, const MediaItem &, const std::string &url, Cancellation) = 0;
    virtual void play(const Renderer &, Cancellation) = 0;
    virtual void pause(const Renderer &, Cancellation) = 0;
    virtual void stop(const Renderer &, Cancellation) = 0;
    virtual void seek(const Renderer &, int64_t milliseconds, Cancellation) = 0;
    virtual void volume(const Renderer &, int value, Cancellation) = 0;
    virtual void mute(const Renderer &, bool value, Cancellation) = 0;
    virtual RemoteState query(const Renderer &, Cancellation) = 0;
};
class IMediaCatalog {
  public:
    virtual ~IMediaCatalog() = default;
    virtual MediaItem inspect(const std::filesystem::path &, Kind, Cancellation) = 0;
};
class IMediaPublisher {
  public:
    virtual ~IMediaPublisher() = default;
    virtual std::shared_ptr<MediaLease> publish(const MediaItem &, const PublicationRoute &, Cancellation) = 0;
};
struct MediaCastSnapshot {
    uint64_t revision{}, currentId{};
    State state{State::Idle};
    Kind kind{Kind::Video};
    std::vector<MediaItem> videos, images;
    Renderer renderer;
    RemoteState remote;
    ErrorCode errorCode{ErrorCode::None};
    std::string error, importError;
    bool importing{}, slideshow{}, loop{};
    int intervalSeconds{5};
    bool active() const { return state != State::Idle && state != State::Failed; }
};
// Owns one serial command worker; public methods never perform network/file I/O.
class MediaCastSession {
  public:
    MediaCastSession(std::shared_ptr<IRendererControl>, std::shared_ptr<IMediaPublisher>,
                     std::shared_ptr<IMediaCatalog>);
    ~MediaCastSession();
    MediaCastSession(const MediaCastSession &) = delete;
    MediaCastSnapshot snapshot() const;
    void addFiles(std::vector<std::filesystem::path>, Kind);
    void remove(uint64_t id);
    void start(Renderer, uint64_t itemId);
    void next(int direction);
    void playPause();
    void seek(int64_t milliseconds);
    void volume(int value);
    void mute(bool value);
    void slideshow(bool enabled, int seconds, bool loop);
    void stop();
  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace media_sender
