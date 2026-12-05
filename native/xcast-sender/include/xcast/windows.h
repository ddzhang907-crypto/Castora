#pragma once
#include "xcast/core.h"
#include <atomic>
#include <filesystem>
#include <thread>

namespace xcast::windows {
// Keep one instance on the application thread until all senders have stopped.
class PlatformLifetime {
  public:
    // Shell dialogs need STA on the window thread; capture/CLI retain MTA.
    explicit PlatformLifetime(bool windowThread = false);
    ~PlatformLifetime();
    PlatformLifetime(const PlatformLifetime &) = delete;
    PlatformLifetime &operator=(const PlatformLifetime &) = delete;

  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
struct Display {
    uintptr_t handle{};
    std::string name;
    int width{}, height{};
    bool primary{}, hdr{};
};
struct Options {
    Device receiver;
    Display display;
    bool audio{true};
    std::string captureBackend{"auto"};
};
struct Diagnostics {
    std::string captureBackend, captureReason, encoder;
};
Micros now();
std::vector<Display> displays();
std::string utf8(const std::wstring &text);
std::wstring wide(const std::string &text);
std::string errorText(long result);
std::string installationId();
std::filesystem::path logPath();
void log(const std::string &message);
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
class WindowsSender {
  public:
    WindowsSender();
    ~WindowsSender();
    WindowsSender(const WindowsSender &) = delete;
    void start(Options options);
    void stop();
    void mute(bool value);
    SessionSnapshot snapshot() const;
    Diagnostics diagnostics() const;

  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
Json probe(const Display &display, const std::string &backend = "auto");
// Private child-process entry point; input/output are inherited anonymous pipes.
int runSessionWorker();
} // namespace xcast::windows
