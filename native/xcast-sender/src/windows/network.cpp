#include "platform.h"
#include <algorithm>
#include <bcrypt.h>
#include <fstream>
#include <iomanip>
#include <iphlpapi.h>
#include <sstream>

namespace xcast::windows {
void waitFor(Micros microseconds) {
    thread_local Handle timer{[] {
        auto value = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
                                            TIMER_MODIFY_STATE | SYNCHRONIZE);
        return value ? value : CreateWaitableTimerW(nullptr, FALSE, nullptr);
    }()};
    LARGE_INTEGER due{};
    due.QuadPart = -std::clamp<Micros>(microseconds, 1, 20000) * 10;
    if (timer.value && SetWaitableTimerEx(timer, &due, 0, nullptr, nullptr, nullptr, 0))
        WaitForSingleObject(timer, 25);
    else
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
}
Micros now() {
    static auto frequency = []() {
        LARGE_INTEGER v;
        QueryPerformanceFrequency(&v);
        return v.QuadPart;
    }();
    LARGE_INTEGER v;
    QueryPerformanceCounter(&v);
    return v.QuadPart / frequency * 1000000 + (v.QuadPart % frequency) * 1000000 / frequency;
}
uint64_t ntpNow() {
    FILETIME ft;
    GetSystemTimeAsFileTime(&ft);
    uint64_t ticks = (uint64_t(ft.dwHighDateTime) << 32) | ft.dwLowDateTime;
    uint64_t seconds = ticks / 10000000 - 9435484800ULL;
    return (seconds << 32) | ((ticks % 10000000) << 32) / 10000000;
}
std::string utf8(const std::wstring &s) {
    if (s.empty())
        return {};
    int n = WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, s.data(), int(s.size()), nullptr, 0, nullptr,
                                nullptr);
    if (!n)
        throw std::runtime_error("Invalid UTF-16");
    std::string out(n, 0);
    WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, s.data(), int(s.size()), out.data(), n, nullptr,
                        nullptr);
    return out;
}
std::wstring wide(const std::string &s) {
    if (s.empty())
        return {};
    int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, s.data(), int(s.size()), nullptr, 0);
    if (!n)
        throw std::runtime_error("Invalid UTF-8");
    std::wstring out(n, 0);
    MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, s.data(), int(s.size()), out.data(), n);
    return out;
}
std::string errorText(long hr) {
    std::ostringstream s;
    s << "0x" << std::hex << uint32_t(hr);
    wchar_t *buffer = nullptr;
    auto n = FormatMessageW(FORMAT_MESSAGE_ALLOCATE_BUFFER | FORMAT_MESSAGE_FROM_SYSTEM |
                                FORMAT_MESSAGE_IGNORE_INSERTS,
                            nullptr, DWORD(hr), 0, reinterpret_cast<wchar_t *>(&buffer), 0, nullptr);
    if (n) {
        s << " " << utf8(std::wstring(buffer, n));
        LocalFree(buffer);
    }
    return s.str();
}
uint32_t random32() {
    uint32_t value = 0;
    while (!value)
        check(BCryptGenRandom(nullptr, reinterpret_cast<PUCHAR>(&value), sizeof(value),
                              BCRYPT_USE_SYSTEM_PREFERRED_RNG),
              "Random source");
    return value;
}
std::filesystem::path logPath() {
    wchar_t path[32768];
    DWORD n = GetEnvironmentVariableW(L"LOCALAPPDATA", path, 32768);
    if (!n || n >= 32768)
        throw std::runtime_error("LOCALAPPDATA unavailable");
    auto dir = std::filesystem::path(path) / L"XCastSender";
    std::filesystem::create_directories(dir);
    return dir / L"sender.log";
}
void log(const std::string &text) {
    static std::mutex mutex;
    std::lock_guard lock(mutex);
    try {
        auto p = logPath();
        if (std::filesystem::exists(p) && std::filesystem::file_size(p) > 4 * 1024 * 1024) {
            auto previous = p;
            previous += L".previous";
            std::error_code e;
            std::filesystem::remove(previous, e);
            std::filesystem::rename(p, previous, e);
        }
        std::ofstream out(p, std::ios::app);
        out << now() << " " << text << '\n';
    } catch (...) {
    }
    OutputDebugStringW((wide(text) + L"\n").c_str());
}
std::string installationId() {
    auto path = logPath().parent_path() / L"installation-id";
    std::ifstream input(path);
    std::string s;
    input >> s;
    if (s.size() == 36)
        return s;
    GUID id;
    check(CoCreateGuid(&id), "Create installation ID");
    wchar_t buffer[40];
    StringFromGUID2(id, buffer, 40);
    s = utf8(std::wstring(buffer + 1, 36));
    std::ofstream(path) << s;
    return s;
}
void winsock() {
    static auto init = []() {
        WSADATA data;
        if (WSAStartup(MAKEWORD(2, 2), &data))
            throw std::runtime_error("Winsock initialization failed");
        return true;
    }();
    (void)init;
}
sockaddr_in endpoint(const std::string &host, uint16_t port) {
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    if (InetPtonA(AF_INET, host.c_str(), &address.sin_addr) != 1)
        throw std::runtime_error("Invalid IPv4 endpoint");
    return address;
}
void nonblocking(SOCKET s) {
    u_long mode = 1;
    if (ioctlsocket(s, FIONBIO, &mode))
        throw std::runtime_error("Cannot configure socket");
}
std::vector<Interface> interfaces() {
    winsock();
    ULONG bytes = 16384;
    std::vector<uint8_t> storage(bytes);
    auto *first = reinterpret_cast<IP_ADAPTER_ADDRESSES *>(storage.data());
    auto result = GetAdaptersAddresses(
        AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER, nullptr, first,
        &bytes);
    if (result == ERROR_BUFFER_OVERFLOW) {
        storage.resize(bytes);
        first = reinterpret_cast<IP_ADAPTER_ADDRESSES *>(storage.data());
        result = GetAdaptersAddresses(
            AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER, nullptr,
            first, &bytes);
    }
    if (result != NO_ERROR)
        throw std::runtime_error("Cannot enumerate LAN adapters");
    std::vector<Interface> out;
    for (auto *a = first; a; a = a->Next) {
        if (a->OperStatus != IfOperStatusUp ||
            (a->IfType != IF_TYPE_ETHERNET_CSMACD && a->IfType != IF_TYPE_IEEE80211))
            continue;
        for (auto *u = a->FirstUnicastAddress; u; u = u->Next) {
            if (u->Address.lpSockaddr->sa_family != AF_INET || u->OnLinkPrefixLength < 1 ||
                u->OnLinkPrefixLength > 32)
                continue;
            auto address = reinterpret_cast<sockaddr_in *>(u->Address.lpSockaddr)->sin_addr;
            auto ip = ntohl(address.s_addr);
            if ((ip >> 24) == 127 || (ip >> 16) == 0xa9fe || (ip >> 24) == 0 || (ip >> 24) >= 224)
                continue;
            char text[INET_ADDRSTRLEN];
            InetNtopA(AF_INET, &address, text, sizeof(text));
            out.push_back({text, ip, u->OnLinkPrefixLength, a->IfIndex});
        }
    }
    return out;
}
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
                    if (next != signature) {
                        listeners.clear();
                        signature = next;
                        {
                            std::lock_guard lock(mutex);
                            directory = DeviceDirectory{};
                        }
                        for (auto &a : adapters) {
                            Socket socket(::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
                            if (socket.get() == INVALID_SOCKET)
                                continue;
                            BOOL reuse = TRUE;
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
                            DWORD ttl = 1;
                            setsockopt(socket.get(), IPPROTO_IP, IP_MULTICAST_TTL,
                                       reinterpret_cast<char *>(&ttl), sizeof(ttl));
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
                        int size = sizeof(source);
                        int n = recvfrom(l.socket.get(), reinterpret_cast<char *>(bytes.data()),
                                         int(bytes.size()), 0, reinterpret_cast<sockaddr *>(&source), &size);
                        if (n == SOCKET_ERROR)
                            break;
                        if (source.sin_port != htons(discoveryPort) ||
                            !sameSubnet(l.adapter.ipv4, l.adapter.prefix, ntohl(source.sin_addr.s_addr)))
                            continue;
                        auto message = decodeAnnouncement(std::span(bytes.data(), size_t(n)));
                        if (!message)
                            continue;
                        char address[INET_ADDRSTRLEN];
                        InetNtopA(AF_INET, &source.sin_addr, address, sizeof(address));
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
    winsock();
    auto adapters = interfaces();
    auto remote = endpoint(receiver.address, receiver.port);
    auto local = std::find_if(adapters.begin(), adapters.end(), [&](auto &a) {
        return (receiver.localAddress.empty() || receiver.localAddress == a.address) &&
               sameSubnet(a.ipv4, a.prefix, ntohl(remote.sin_addr.s_addr));
    });
    if (local == adapters.end())
        throw std::runtime_error("Receiver is outside the selected direct LAN");
    socket_ = Socket(::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP));
    if (socket_.get() == INVALID_SOCKET)
        throw std::runtime_error("Cannot create control socket");
    auto bound = endpoint(local->address, 0);
    if (bind(socket_.get(), reinterpret_cast<sockaddr *>(&bound), sizeof(bound)))
        throw std::runtime_error("Cannot bind selected LAN");
    BOOL yes = TRUE;
    setsockopt(socket_.get(), IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<char *>(&yes), sizeof(yes));
    nonblocking(socket_.get());
    int result = ::connect(socket_.get(), reinterpret_cast<sockaddr *>(&remote), sizeof(remote));
    if (result && WSAGetLastError() != WSAEWOULDBLOCK)
        throw std::runtime_error("Control connect failed");
    auto deadline = now() + 5000000;
    while (result) {
        if (cancelled_ || now() >= deadline)
            throw std::runtime_error("Control connect cancelled or timed out");
        WSAPOLLFD fd{socket_.get(), POLLOUT, 0};
        if (WSAPoll(&fd, 1, 50) > 0) {
            int error = 0, n = sizeof(error);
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
    socket_.close();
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
                               int(bytes.size() - p), 0);
                if (n > 0) {
                    p += n;
                    partialWrite = p != bytes.size();
                    continue;
                }
                if (n == SOCKET_ERROR && WSAGetLastError() == WSAEWOULDBLOCK) {
                    WSAPOLLFD fd{socket_.get(), POLLOUT, 0};
                    WSAPoll(&fd, 1, 20);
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
            WSAPOLLFD fd{socket_.get(), POLLIN, 0};
            int ready = WSAPoll(&fd, 1, 50);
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
                if (WSAGetLastError() == WSAEWOULDBLOCK)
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
    winsock();
    socket_ = Socket(::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP));
    if (socket_.get() == INVALID_SOCKET)
        throw std::runtime_error("Cannot create media socket");
    auto address = endpoint(local, 0);
    if (bind(socket_.get(), reinterpret_cast<sockaddr *>(&address), sizeof(address)))
        throw std::runtime_error("Cannot bind media socket");
    int length = sizeof(address);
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
    return ::send(socket_.get(), reinterpret_cast<const char *>(b.data()), int(b.size()), 0) == int(b.size());
}
std::optional<Bytes> UdpConnection::receive() {
    Bytes b(1201);
    int n = recv(socket_.get(), reinterpret_cast<char *>(b.data()), int(b.size()), 0);
    if (n < 0)
        return std::nullopt;
    b.resize(n);
    return b;
}
} // namespace xcast::windows
