#pragma once
#include "xcast/windows.h"
#include "xcast/session.h"
#include <atomic>
#include <codecapi.h>
#include <condition_variable>
#include <d3d11.h>
#include <dxgi1_6.h>
#include <future>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mftransform.h>
#include <thread>
#include <windows.h>
#include <winsock2.h>
#include <wrl/client.h>
#include <ws2tcpip.h>

namespace xcast::windows {
using Microsoft::WRL::ComPtr;
inline void check(HRESULT hr, const char *action) {
    if (FAILED(hr))
        throw std::runtime_error(std::string(action) + ": " + errorText(hr));
}
struct ComScope {
    HRESULT result;
    explicit ComScope(DWORD model = COINIT_MULTITHREADED) : result(CoInitializeEx(nullptr, model)) {}
    ~ComScope() {
        if (SUCCEEDED(result))
            CoUninitialize();
    }
};
struct Handle {
    HANDLE value{};
    ~Handle() {
        if (value && value != INVALID_HANDLE_VALUE)
            CloseHandle(value);
    }
    operator HANDLE() const {
        return value;
    }
};
class Socket {
  public:
    Socket() = default;
    explicit Socket(SOCKET s) : value_(s) {}
    ~Socket() {
        close();
    }
    Socket(const Socket &) = delete;
    Socket &operator=(const Socket &) = delete;
    Socket(Socket &&s) noexcept : value_(s.value_.exchange(INVALID_SOCKET)) {}
    Socket &operator=(Socket &&s) noexcept {
        close();
        value_ = s.value_.exchange(INVALID_SOCKET);
        return *this;
    }
    SOCKET get() const {
        return value_.load();
    }
    void close() {
        auto s = value_.exchange(INVALID_SOCKET);
        if (s != INVALID_SOCKET) {
            shutdown(s, SD_BOTH);
            closesocket(s);
        }
    }

  private:
    std::atomic<SOCKET> value_{INVALID_SOCKET};
};
struct Interface {
    std::string address;
    uint32_t ipv4{};
    unsigned prefix{};
    uint32_t index{};
};
void winsock();
std::vector<Interface> interfaces();
sockaddr_in endpoint(const std::string &address, uint16_t port);
void nonblocking(SOCKET socket);
class ControlConnection : public ControlChannel {
  public:
    ControlConnection(const Device &receiver, std::atomic_bool &cancelled);
    ~ControlConnection();
    Message request(const std::string &type, const Json &body = {}, std::optional<std::string> session = {},
                    int timeoutMs = 60000, bool optional = false);
    void close();
    bool alive() const {
        return !failed_.load();
    }
    ControlHealth health() const;

  private:
    Socket socket_;
    std::atomic_bool &cancelled_;
    std::atomic_bool failed_{};
    std::atomic<Micros> received_{}, helloDeadline_{};
    std::jthread reader_;
    std::mutex writeMutex_, pendingMutex_;
    struct Pending {
        std::string type;
        std::optional<std::string> session;
        std::promise<Message> promise;
    };
    std::map<int64_t, std::shared_ptr<Pending>> pending_;
    std::map<int64_t, std::pair<std::string, std::optional<std::string>>> late_;
    int64_t nextId_{};
    void read(std::stop_token token);
};
class UdpConnection : public FeedbackTransport {
  public:
    explicit UdpConnection(const std::string &local);
    void connect(const std::string &host, uint16_t port);
    bool send(std::span<const uint8_t> bytes) override;
    std::optional<Bytes> receive();
    uint16_t port() const {
        return port_;
    }

  private:
    Socket socket_;
    uint16_t port_{};
};
std::unique_ptr<MediaPipeline> createMedia(const Display &display, const std::string &backend = "auto");
// Only the isolated session process uses the in-process runtime.
class SessionWorker {
  public:
    SessionWorker();
    ~SessionWorker();
    void start(Options options);
    void stop();
    void mute(bool value);
    SessionSnapshot snapshot() const;
    Diagnostics diagnostics() const;

  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
uint32_t random32();
uint64_t ntpNow();
// Per-thread high-resolution wait; never changes the machine-wide timer resolution.
void waitFor(Micros microseconds);
} // namespace xcast::windows
