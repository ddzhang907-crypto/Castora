#pragma once
#include "xcast/session.h"
#include <filesystem>

namespace xcast::linux_sender {
struct Display {
    std::string id, name;
    int x{}, y{}, width{}, height{};
    bool portal{};
};
struct Options {
    Device receiver;
    Display display;
    bool audio{true};
    // Auto validates actual output, trying VA-API, NVENC, then software at startup.
    std::string encoder{"auto"};
    int maxHeight{2160}, maxFps{60};
};
Micros now();
uint64_t ntpNow();
uint32_t random32();
void waitFor(Micros microseconds);
std::string installationId();
std::filesystem::path logPath();
void log(const std::string &message);
void initializeMedia();
std::vector<Display> displays();
class Discovery {
  public:
    Discovery();
    ~Discovery();
    Discovery(const Discovery &) = delete;
    std::vector<Device> devices() const;
    std::string error() const;
    void refresh();
  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
class LinuxSender {
  public:
    void start(Options options);
    void stop() { runtime_.stop(); }
    void mute(bool value) { runtime_.mute(value); }
    SessionSnapshot snapshot() const { return runtime_.snapshot(); }
    SessionDiagnostics diagnostics() const { return runtime_.diagnostics(); }
  private:
    SessionRuntime runtime_;
};
// A probe encodes a real IDR and validates the negotiated SPS/PPS, then releases capture.
Json probe(const Options &options, std::atomic_bool &cancelled);
Json snapshotJson(const SessionSnapshot &snapshot, const SessionDiagnostics &diagnostics);
} // namespace xcast::linux_sender
