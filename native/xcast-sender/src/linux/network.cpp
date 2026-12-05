#include "platform.h"
#include <algorithm>
#include <cerrno>
#include <netinet/tcp.h>

namespace xcast::linux_sender {
struct Discovery::Impl {
    std::atomic_bool requested{};
    mutable std::mutex mutex;
    DeviceDirectory directory;
    std::string failure;
    std::jthread worker;
    struct Listener {
        Socket socket;
        Interface adapter;
    };
    Impl() : worker([this](std::stop_token token) { run(token); }) {}
    void run(std::stop_token token) {
        std::vector<Listener> listeners;
        Micros refresh = 0, query = 0;
        std::vector<std::string> signature;
        while (!token.stop_requested()) {
            try {
                auto current = now();
                if (requested.exchange(false))
                    refresh = query = 0;
                if (current >= refresh) {
                    auto adapters = interfaces();
                    std::vector<std::string> next;
                    for (auto &a : adapters)
                        next.push_back(a.address + "/" + std::to_string(a.prefix));
                    if (next != signature || listeners.empty()) {
                        listeners.clear();
                        signature = next;
                        {
                            std::lock_guard lock(mutex);
                            directory = DeviceDirectory{};
                        }
                        for (auto &a : adapters) {
                            Socket socket(::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
                            if (socket.get() == -1)
                                continue;
                            int reuse = 1;
                            setsockopt(socket.get(), SOL_SOCKET, SO_REUSEADDR,
                                       reinterpret_cast<char *>(&reuse), sizeof(reuse));
                            auto bound = endpoint("0.0.0.0", discoveryPort);
                            if (bind(socket.get(), reinterpret_cast<sockaddr *>(&bound), sizeof(bound)))
                                continue;
                            ip_mreq membership{};
                            membership.imr_multiaddr = endpoint(discoveryGroup, 0).sin_addr;
                            membership.imr_interface = endpoint(a.address, 0).sin_addr;
                            if (setsockopt(socket.get(), IPPROTO_IP, IP_ADD_MEMBERSHIP,
                                           reinterpret_cast<char *>(&membership), sizeof(membership)))
                                continue;
                            setsockopt(socket.get(), IPPROTO_IP, IP_MULTICAST_IF,
                                       reinterpret_cast<char *>(&membership.imr_interface), sizeof(in_addr));
                            int ttl = 1;
                            setsockopt(socket.get(), IPPROTO_IP, IP_MULTICAST_TTL,
                                       reinterpret_cast<char *>(&ttl), sizeof(ttl));
                            int all = 0;
                            setsockopt(socket.get(), IPPROTO_IP, IP_MULTICAST_ALL, &all, sizeof(all));
                            nonblocking(socket.get());
                            listeners.push_back({std::move(socket), a});
                        }
                        query = 0;
                    }
                    refresh = current + 3000000;
                    std::lock_guard lock(mutex);
                    failure = listeners.empty() ? "没有可用的局域网接口；请连接 Wi-Fi 或有线网络。" : "";
                }
                if (current >= query) {
                    auto packet = discoveryQuery();
                    auto group = endpoint(discoveryGroup, discoveryPort);
                    for (auto &l : listeners)
                        sendto(l.socket.get(), reinterpret_cast<const char *>(packet.data()),
                               int(packet.size()), 0, reinterpret_cast<sockaddr *>(&group), sizeof(group));
                    query = current + 2000000;
                }
                for (auto &l : listeners) {
                    for (int count = 0; count < 32; ++count) {
                        std::array<uint8_t, 1201> bytes{};
                        sockaddr_in source{};
                        socklen_t size = sizeof(source);
                        int n = recvfrom(l.socket.get(), reinterpret_cast<char *>(bytes.data()),
                                         int(bytes.size()), 0, reinterpret_cast<sockaddr *>(&source), &size);
                        if (n == -1)
                            break;
                        if (source.sin_port != htons(discoveryPort) ||
                            !sameSubnet(l.adapter.ipv4, l.adapter.prefix, ntohl(source.sin_addr.s_addr)))
                            continue;
                        auto message = decodeAnnouncement(std::span(bytes.data(), size_t(n)));
                        if (!message)
                            continue;
                        char address[INET_ADDRSTRLEN];
                        inet_ntop(AF_INET, &source.sin_addr, address, sizeof(address));
                        std::lock_guard lock(mutex);
                        directory.update(*message, address, l.adapter.address, current);
                    }
                }
                {
                    std::lock_guard lock(mutex);
                    directory.expire(current);
                }
            } catch (const std::exception &e) {
                std::lock_guard lock(mutex);
                failure = e.what();
                refresh = 0;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
    }
};
Discovery::Discovery() : impl_(std::make_unique<Impl>()) {}
Discovery::~Discovery() = default;
void Discovery::refresh() {
    impl_->requested = true;
}
std::vector<Device> Discovery::devices() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->directory.devices();
}
std::string Discovery::error() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->failure;
}
ControlConnection::ControlConnection(const Device &receiver, std::atomic_bool &cancel) : cancelled_(cancel) {
    auto adapters = interfaces();
    auto remote = endpoint(receiver.address, receiver.port);
    auto local = std::find_if(adapters.begin(), adapters.end(), [&](auto &a) {
        return (receiver.localAddress.empty() || receiver.localAddress == a.address) &&
               sameSubnet(a.ipv4, a.prefix, ntohl(remote.sin_addr.s_addr));
    });
    if (local == adapters.end())
        throw std::runtime_error("Receiver is outside the selected direct LAN");
    socket_ = Socket(::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP));
    if (socket_.get() == -1)
        throw std::runtime_error("Cannot create control socket");
    auto bound = endpoint(local->address, 0);
    if (bind(socket_.get(), reinterpret_cast<sockaddr *>(&bound), sizeof(bound)))
        throw std::runtime_error("Cannot bind selected LAN");
    int yes = 1;
    setsockopt(socket_.get(), IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<char *>(&yes), sizeof(yes));
    nonblocking(socket_.get());
    int result = ::connect(socket_.get(), reinterpret_cast<sockaddr *>(&remote), sizeof(remote));
    if (result && errno != EINPROGRESS)
        throw std::runtime_error("Control connect failed");
    auto deadline = now() + 5000000;
    while (result) {
        if (cancelled_ || now() >= deadline)
            throw std::runtime_error("Control connect cancelled or timed out");
        pollfd fd{socket_.get(), POLLOUT, 0};
        if (poll(&fd, 1, 50) > 0) {
            int error = 0; socklen_t n = sizeof(error);
            getsockopt(socket_.get(), SOL_SOCKET, SO_ERROR, reinterpret_cast<char *>(&error), &n);
            if (error)
                throw std::runtime_error("Receiver refused connection");
            break;
        }
    }
    helloDeadline_ = now() + 5000000;
    reader_ = std::jthread([this](auto token) { read(token); });
}
ControlConnection::~ControlConnection() {
    close();
    reader_.request_stop();
    if (reader_.joinable())
        reader_.join();
}
void ControlConnection::close() {
    failed_ = true;
    socket_.shutdown();
}
ControlHealth ControlConnection::health() const {
    auto received = received_.load();
    return received ? ControlIdle{received}.state(now()) : ControlHealth::Healthy;
}
namespace {
std::string responseType(const std::string &t) {
    if (t == "HELLO")
        return "CAPS";
    if (t == "CONFIG")
        return "READY";
    if (t == "START")
        return "STARTED";
    if (t == "STOP")
        return "STOPPED";
    if (t == "PING")
        return "PONG";
    if (t == "UPDATE_TRACKS")
        return "TRACKS_READY";
    if (t == "FEC_STATE")
        return "FEC_READY";
    if (t == "TRANSPORT_BUDGET")
        return "TRANSPORT_READY";
    throw std::runtime_error("Unknown request");
}
} // namespace
Message ControlConnection::request(const std::string &type, const Json &body,
                                   std::optional<std::string> session, int timeoutMs, bool optional) {
    auto pending = std::make_shared<Pending>();
    pending->type = type;
    pending->session = session;
    auto future = pending->promise.get_future();
    // Allocate IDs in wire order, including concurrent heartbeat/track requests.
    std::unique_lock writeLock(writeMutex_);
    int64_t id;
    {
        std::lock_guard lock(pendingMutex_);
        if (pending_.size() >= 16)
            throw std::runtime_error("Too many pending requests");
        id = ++nextId_;
        pending_[id] = pending;
    }
    bool partialWrite = false;
    try {
        auto bytes = encodeControl({type, id, session, body.is_null() ? Json::object() : body});
        auto deadline = now() + int64_t(timeoutMs) * 1000;
        {
            size_t p = 0;
            while (p < bytes.size()) {
                if (failed_ || (cancelled_ && type != "STOP") || now() >= deadline)
                    throw std::runtime_error("Control write cancelled or timed out");
                int n = ::send(socket_.get(), reinterpret_cast<const char *>(bytes.data() + p),
                               int(bytes.size() - p), MSG_NOSIGNAL);
                if (n > 0) {
                    p += n;
                    partialWrite = p != bytes.size();
                    continue;
                }
                if (n == -1 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
                    pollfd fd{socket_.get(), POLLOUT, 0};
                    poll(&fd, 1, 20);
                    continue;
                }
                throw std::runtime_error("Control write failed");
            }
        }
        writeLock.unlock();
        while (future.wait_for(std::chrono::milliseconds(20)) != std::future_status::ready) {
            if (failed_ || (cancelled_ && type != "STOP") || now() >= deadline)
                throw std::runtime_error("Control response timed out: " + type);
        }
        auto result = future.get();
        {
            std::lock_guard lock(pendingMutex_);
            pending_.erase(id);
        }
        if (result.type == "ERROR")
            throw std::runtime_error("Receiver: " + result.body.value("code", std::string("ERROR")));
        return result;
    } catch (...) {
        std::lock_guard lock(pendingMutex_);
        pending_.erase(id);
        if (!partialWrite && (optional || cancelled_)) {
            late_[id] = {type, session};
            while (late_.size() > 32)
                late_.erase(late_.begin());
        } else
            close();
        throw;
    }
}
void ControlConnection::read(std::stop_token token) {
    try {
        ControlFramer frames;
        std::array<uint8_t, 8192> bytes;
        while (!token.stop_requested() && !failed_) {
            if ((!received_ && now() >= helloDeadline_) || health() == ControlHealth::Expired)
                throw std::runtime_error("Control idle timeout");
            pollfd fd{socket_.get(), POLLIN, 0};
            int ready = poll(&fd, 1, 50);
            if (ready < 0 && errno == EINTR) continue;
            if (ready < 0)
                throw std::runtime_error("Control poll failed");
            if (!ready)
                continue;
            int n = recv(socket_.get(), reinterpret_cast<char *>(bytes.data()), int(bytes.size()), 0);
            if (n == 0) {
                frames.eof();
                throw std::runtime_error("Receiver disconnected");
            }
            if (n < 0) {
                if ((errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR))
                    continue;
                throw std::runtime_error("Control read failed");
            }
            for (auto &message : frames.feed(std::span(bytes.data(), size_t(n)))) {
                if (message.version != 1 || message.id <= 0)
                    throw std::runtime_error("Invalid control response");
                std::lock_guard lock(pendingMutex_);
                auto it = pending_.find(message.id);
                std::string type;
                std::optional<std::string> session;
                if (it != pending_.end()) {
                    type = it->second->type;
                    session = it->second->session;
                } else {
                    auto old = late_.find(message.id);
                    if (old == late_.end())
                        throw std::runtime_error("Unexpected control response ID");
                    type = old->second.first;
                    session = old->second.second;
                }
                if ((type != "HELLO" && session != message.session) ||
                    (message.type != responseType(type) && message.type != "ERROR"))
                    throw std::runtime_error("Control response identity mismatch");
                received_ = now();
                if (it != pending_.end()) {
                    it->second->promise.set_value(std::move(message));
                    pending_.erase(it);
                }
            }
        }
    } catch (const std::exception &e) {
        log(e.what());
        close();
        std::lock_guard lock(pendingMutex_);
        for (auto &[_, p] : pending_)
            try {
                p->promise.set_exception(std::make_exception_ptr(std::runtime_error(e.what())));
            } catch (...) {
            }
        pending_.clear();
    }
}
UdpConnection::UdpConnection(const std::string &local) {
    socket_ = Socket(::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
    if (socket_.get() == -1)
        throw std::runtime_error("Cannot create media socket");
    auto address = endpoint(local, 0);
    if (bind(socket_.get(), reinterpret_cast<sockaddr *>(&address), sizeof(address)))
        throw std::runtime_error("Cannot bind media socket");
    socklen_t length = sizeof(address);
    getsockname(socket_.get(), reinterpret_cast<sockaddr *>(&address), &length);
    port_ = ntohs(address.sin_port);
    nonblocking(socket_.get());
}
void UdpConnection::connect(const std::string &host, uint16_t port) {
    auto address = endpoint(host, port);
    if (::connect(socket_.get(), reinterpret_cast<sockaddr *>(&address), sizeof(address)))
        throw std::runtime_error("Cannot connect media endpoint");
}
bool UdpConnection::send(std::span<const uint8_t> b) {
    return ::send(socket_.get(), reinterpret_cast<const char *>(b.data()), int(b.size()), MSG_NOSIGNAL) == int(b.size());
}
std::optional<Bytes> UdpConnection::receive() {
    Bytes b(1201);
    int n = recv(socket_.get(), reinterpret_cast<char *>(b.data()), int(b.size()), 0);
    if (n < 0)
        return std::nullopt;
    b.resize(n);
    return b;
}
} // namespace xcast::linux_sender
