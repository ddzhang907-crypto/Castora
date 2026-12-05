#pragma once
#include "xcast/linux.h"
#include <arpa/inet.h>
#include <condition_variable>
#include <future>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>

namespace xcast::linux_sender {
class Socket {
    int value_{-1};
  public:
    Socket() = default;
    explicit Socket(int value) : value_(value) {}
    ~Socket() { if (value_ >= 0) ::close(value_); }
    Socket(const Socket &) = delete;
    Socket &operator=(const Socket &) = delete;
    Socket(Socket &&other) noexcept : value_(std::exchange(other.value_, -1)) {}
    Socket &operator=(Socket &&other) noexcept {
        if (this != &other) {
            if (value_ >= 0) ::close(value_);
            value_ = std::exchange(other.value_, -1);
        }
        return *this;
    }
    int get() const { return value_; }
    // Shutdown wakes I/O; the descriptor stays owned until all I/O threads join.
    void shutdown() { if (value_ >= 0) ::shutdown(value_, SHUT_RDWR); }
};
struct Interface {
    std::string address;
    uint32_t ipv4{};
    unsigned prefix{}, index{};
};
std::vector<Interface> interfaces();
Device route(Device receiver);
sockaddr_in endpoint(const std::string &address, uint16_t port);
void nonblocking(int socket);
class ControlConnection final : public ControlChannel {
  public:
    ControlConnection(const Device &, std::atomic_bool &);
    ~ControlConnection() override;
    Message request(const std::string &, const Json & = {}, std::optional<std::string> = {},
                    int timeoutMs = 60000, bool optional = false) override;
    void close() override;
    bool alive() const override { return !failed_.load(); }
    ControlHealth health() const;
  private:
    Socket socket_;
    std::atomic_bool &cancelled_;
    std::atomic_bool failed_{};
    std::atomic<Micros> received_{}, helloDeadline_{};
    std::mutex writeMutex_, pendingMutex_;
    struct Pending {
        std::string type;
        std::optional<std::string> session;
        std::promise<Message> promise;
    };
    std::map<int64_t, std::shared_ptr<Pending>> pending_;
    std::map<int64_t, std::pair<std::string, std::optional<std::string>>> late_;
    int64_t nextId_{};
    std::jthread reader_;
    void read(std::stop_token);
};
class UdpConnection final : public FeedbackTransport {
    Socket socket_;
    uint16_t port_{};
  public:
    explicit UdpConnection(const std::string &local);
    void connect(const std::string &, uint16_t) override;
    bool send(std::span<const uint8_t>) override;
    std::optional<Bytes> receive() override;
    uint16_t port() const override { return port_; }
};
std::unique_ptr<MediaPipeline> createMedia(const Options &, std::atomic_bool &cancelled);
} // namespace xcast::linux_sender
