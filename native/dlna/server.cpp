#include "protocol.hpp"
#include <algorithm>
#include <array>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <random>
#include <sstream>
#include <stdexcept>
#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
using Socket = SOCKET;
using Length = int;
static constexpr Socket invalid = INVALID_SOCKET;
static void close_fd(Socket s) { closesocket(s); }
static bool again() {
    auto e = WSAGetLastError();
    return e == WSAEWOULDBLOCK || e == WSAEINPROGRESS;
}
static bool nonblock(Socket s) {
    u_long v = 1;
    return ioctlsocket(s, FIONBIO, &v) == 0;
}
#else
#include <arpa/inet.h>
#include <cerrno>
#include <fcntl.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
using Socket = int;
using Length = socklen_t;
static constexpr Socket invalid = -1;
static void close_fd(Socket s) { close(s); }
static bool again() {
    return errno == EAGAIN || errno == EWOULDBLOCK || errno == EINPROGRESS || errno == EINTR;
}
static bool nonblock(Socket s) { return fcntl(s, F_SETFL, O_NONBLOCK) == 0; }
#endif
namespace castora::dlna {
namespace {
using namespace std::chrono_literals;
const char *group = "239.255.255.250";
constexpr int send_flags =
#ifdef MSG_NOSIGNAL
    MSG_NOSIGNAL;
#else
    0;
#endif
struct NetworkRuntime {
    NetworkRuntime() {
#ifdef _WIN32
        WSADATA w{};
        if (WSAStartup(MAKEWORD(2, 2), &w))
            throw std::runtime_error("Winsock unavailable");
#endif
    }
    ~NetworkRuntime() {
#ifdef _WIN32
        WSACleanup();
#endif
    }
};
struct Fd {
    Socket s = invalid;
    explicit Fd(Socket value = invalid) : s(value) {}
    ~Fd() {
        if (s != invalid)
            close_fd(s);
    }
    Fd(Fd &&other) noexcept : s(other.s) { other.s = invalid; }
    Fd &operator=(Fd &&other) noexcept {
        std::swap(s, other.s);
        return *this;
    }
    Fd(const Fd &) = delete;
};
sockaddr_in address(const std::string &ip, int port) {
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_port = htons(static_cast<uint16_t>(port));
    if (inet_pton(AF_INET, ip.c_str(), &a.sin_addr) != 1)
        throw std::invalid_argument("IPv4 address required");
    return a;
}
std::string ipof(const sockaddr_in &a) {
    char buf[INET_ADDRSTRLEN]{};
    return inet_ntop(AF_INET, &a.sin_addr, buf, sizeof(buf)) ? buf : "";
}
void require(bool ok, const char *msg) {
    if (!ok)
        throw std::runtime_error(msg);
}
bool selectable(Socket s) {
#ifdef _WIN32
    return s != invalid;
#else
    return s >= 0 && s < FD_SETSIZE;
#endif
}
template <class T> int option(Socket s, int level, int key, const T &val) {
    return setsockopt(s, level, key, reinterpret_cast<const char *>(&val), sizeof(val));
}
std::string header(const Http &r, const std::string &h) {
    auto i = r.headers.find(h);
    return i == r.headers.end() ? "" : i->second;
}
std::string sid(std::mt19937 &rng) {
    std::array<unsigned char, 16> bytes{};
    for (auto &b : bytes)
        b = static_cast<unsigned char>(rng());
    bytes[6] = (bytes[6] & 15) | 64;
    bytes[8] = (bytes[8] & 63) | 128;
    const char *hex = "0123456789abcdef";
    std::string s = "uuid:";
    for (size_t i = 0; i < bytes.size(); i++) {
        if (i == 4 || i == 6 || i == 8 || i == 10)
            s += '-';
        s += hex[bytes[i] >> 4];
        s += hex[bytes[i] & 15];
    }
    return s;
}
struct Client {
    Fd fd;
    std::string peer, input, output;
    size_t sent = 0;
    Time::time_point deadline = Time::now() + 3s;
    bool connecting = false;
};
struct Subscription {
    std::string id, peer, route;
    int port;
    Service service;
    uint32_t seq = 0;
    Time::time_point expires;
    std::string last;
};
struct Search {
    sockaddr_in peer;
    std::string target;
    Time::time_point due;
};
} // namespace
struct Server::Impl {
    NetworkRuntime runtime;
    Renderer renderer;
    std::string ip, location;
    uint32_t network, mask;
    Fd tcp, udp;
    int port = 0;
    std::mt19937 rng{std::random_device{}()};
    std::vector<std::string> targets;
    std::vector<Client> clients;
    std::vector<Subscription> subs;
    std::deque<Search> searches;
    Time::time_point alive{}, eventTick{};
    Impl(const std::string &ip, int prefix, std::string name, std::string uuid)
        : renderer(std::move(name), std::move(uuid)), ip(ip) {
        require(prefix >= 1 && prefix <= 32, "Invalid interface prefix");
        auto local = address(ip, 0);
        mask = 0xffffffffu << (32 - prefix);
        network = ntohl(local.sin_addr.s_addr) & mask;
        tcp = Fd(socket(AF_INET, SOCK_STREAM, 0));
        udp = Fd(socket(AF_INET, SOCK_DGRAM, 0));
        require(tcp.s != invalid && udp.s != invalid && nonblock(tcp.s) && nonblock(udp.s),
                "Socket unavailable");
        int yes = 1;
        option(udp.s, SOL_SOCKET, SO_REUSEADDR, yes);
        require(bind(tcp.s, reinterpret_cast<sockaddr *>(&local), sizeof(local)) == 0 && listen(tcp.s, 12) == 0,
                "HTTP bind failed");
        Length len = sizeof(local);
        require(getsockname(tcp.s, reinterpret_cast<sockaddr *>(&local), &len) == 0, "HTTP port unavailable");
        port = ntohs(local.sin_port);
        auto any = address("0.0.0.0", 1900);
        require(bind(udp.s, reinterpret_cast<sockaddr *>(&any), sizeof(any)) == 0, "SSDP bind failed");
        ip_mreq membership{};
        membership.imr_multiaddr = address(group, 1900).sin_addr;
        membership.imr_interface = local.sin_addr;
        require(option(udp.s, IPPROTO_IP, IP_ADD_MEMBERSHIP, membership) == 0 &&
                    option(udp.s, IPPROTO_IP, IP_MULTICAST_IF, local.sin_addr) == 0,
                "SSDP interface unavailable");
        unsigned char ttl = 2;
        option(udp.s, IPPROTO_IP, IP_MULTICAST_TTL, ttl);
        location = "http://" + ip + ":" + std::to_string(port) + "/device.xml";
        targets = {"upnp:rootdevice",        "uuid:" + renderer.uuid,  device_type,
                   type(Service::Transport), type(Service::Rendering), type(Service::Connection)};
    }
    ~Impl() {
        if (!targets.empty())
            announce(false);
    }
    bool localPeer(const sockaddr_in &a) const { return (ntohl(a.sin_addr.s_addr) & mask) == network; }
    std::string usn(const std::string &target) const {
        auto id = "uuid:" + renderer.uuid;
        return id == target ? id : id + "::" + target;
    }
    void udpSend(const sockaddr_in &to, const std::string &data) {
        sendto(udp.s, data.data(), static_cast<int>(data.size()), 0, reinterpret_cast<const sockaddr *>(&to),
               sizeof(to));
    }
    std::string identity() const {
        return "CACHE-CONTROL: max-age=900\r\nLOCATION: " + location +
               "\r\nSERVER: Castora/1 UPnP/1.0 Castora/1\r\n";
    }
    void announce(bool online) {
        auto to = address(group, 1900);
        for (auto &t : targets)
            udpSend(to, "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: " + t +
                            "\r\nNTS: ssdp:" + (online ? "alive" : "byebye") + "\r\nUSN: " + usn(t) + "\r\n" +
                            (online ? identity() : "") + "\r\n");
    }
    void discovery() {
        char buf[4096];
        for (int i = 0; i < 12; i++) {
            sockaddr_in from{};
            Length len = sizeof(from);
            int n = recvfrom(udp.s, buf, sizeof(buf), 0, reinterpret_cast<sockaddr *>(&from), &len);
            if (n <= 0)
                break;
            if (!localPeer(from) || ntohs(from.sin_port) < 1024 || n == sizeof(buf) || searches.size() >= 32)
                continue;
            Http h;
            if (parse_http(std::string(buf, n), h, true) != 200)
                continue;
            auto target = search_target(h, targets);
            if (target)
                searches.push_back({from, *target, Time::now() + std::chrono::milliseconds(rng() % 121)});
        }
        for (auto it = searches.begin(); it != searches.end();) {
            if (it->due > Time::now()) {
                ++it;
                continue;
            }
            for (auto &t : targets)
                if (it->target == "ssdp:all" || it->target == t)
                    udpSend(it->peer, "HTTP/1.1 200 OK\r\n" + identity() + "EXT:\r\nST: " + t +
                                          "\r\nUSN: " + usn(t) + "\r\n\r\n");
            it = searches.erase(it);
        }
    }
    Response event(const Http &h, Service s, const std::string &peer) {
        const auto id = header(h, "sid"), cb = header(h, "callback"), nt = lower(header(h, "nt"));
        auto existing = std::find_if(subs.begin(), subs.end(), [&](const auto &x) {
            return x.id == id && x.peer == peer && x.service == s && x.expires > Time::now();
        });
        if (h.method == "UNSUBSCRIBE") {
            if (existing == subs.end() || !cb.empty() || !nt.empty())
                return {412, {}};
            subs.erase(existing);
            return {200, {}};
        }
        if (h.method != "SUBSCRIBE")
            return {405, {}};
        auto timeout = lower(header(h, "timeout"));
        int seconds = 300;
        if (timeout.rfind("second-", 0) == 0 && timeout.size() < 18 && timeout.substr(7) != "infinite") {
            auto n = timeout.substr(7);
            if (n.empty() || n.find_first_not_of("0123456789") != n.npos)
                return {412, {}};
            seconds = static_cast<int>(std::clamp(std::strtoll(n.c_str(), nullptr, 10), 1LL, 300LL));
        }
        auto expiry = Time::now() + std::chrono::seconds(seconds);
        if (!id.empty()) {
            if (existing == subs.end() || !cb.empty() || !nt.empty())
                return {412, {}};
            existing->expires = expiry;
        } else {
            const std::string prefix = "<http://" + peer + ":";
            if (nt != "upnp:event" || cb.rfind(prefix, 0) != 0 || cb.back() != '>' || cb.size() > 1024)
                return {412, {}};
            auto slash = cb.find('/', prefix.size());
            if (slash == cb.npos)
                return {412, {}};
            auto portText = cb.substr(prefix.size(), slash - prefix.size()),
                 route = cb.substr(slash, cb.size() - slash - 1);
            if (portText.empty() || portText.size() > 5 ||
                portText.find_first_not_of("0123456789") != portText.npos ||
                route.find_first_of(" <>\r\n\t#\\") != route.npos)
                return {412, {}};
            int dest = std::stoi(portText);
            if (dest < 1024 || dest > 65535 || (dest == port && peer == ip))
                return {412, {}};
            if (subs.size() >= 16)
                return {503, {}};
            subs.push_back({sid(rng), peer, route, dest, s, 0, expiry, {}});
            existing = std::prev(subs.end());
        }
        return {200, {}, {{"SID", existing->id}, {"TIMEOUT", "Second-" + std::to_string(seconds)}}};
    }
    Response route(const Http &h, const std::string &peer, Backend &b) {
        const Fields xmlHeader{{"Content-Type", "text/xml; charset=\"utf-8\""}};
        if (h.method == "GET" && h.target == "/device.xml")
            return {200, device_xml(renderer.name, renderer.uuid), xmlHeader};
        for (auto s : {Service::Transport, Service::Rendering, Service::Connection}) {
            if (h.target == path(s) + "/service.xml" && h.method == "GET")
                return {200, service_xml(s), xmlHeader};
            if (h.target == path(s) + "/events")
                return event(h, s, peer);
        }
        return renderer.control(h, peer, b);
    }
    void notify(Subscription &sub, const std::string &body) {
        if (clients.size() >= 24)
            return;
        Fd fd(socket(AF_INET, SOCK_STREAM, 0));
        if (!selectable(fd.s) || !nonblock(fd.s))
            return;
        auto local = address(ip, 0);
        if (bind(fd.s, reinterpret_cast<sockaddr *>(&local), sizeof(local)) != 0)
            return;
        auto to = address(sub.peer, sub.port);
        bool pending = connect(fd.s, reinterpret_cast<sockaddr *>(&to), sizeof(to)) != 0;
        if (pending && !again())
            return;
        std::string data =
            "NOTIFY " + sub.route + " HTTP/1.1\r\nHOST: " + sub.peer + ":" + std::to_string(sub.port) +
            "\r\nCONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nNT: upnp:event\r\nNTS: upnp:propchange\r\nSID: " +
            sub.id + "\r\nSEQ: " + std::to_string(sub.seq) +
            "\r\nContent-Length: " + std::to_string(body.size()) + "\r\nConnection: close\r\n\r\n" + body;
        sub.seq = sub.seq == UINT32_MAX ? 1 : sub.seq + 1;
        clients.push_back({std::move(fd), sub.peer, {}, std::move(data), 0, Time::now() + 2s, pending});
        sub.last = body;
    }
    void tick(Backend &b) {
        auto now = Time::now();
        if (now >= alive) {
            announce(true);
            alive = now + 300s;
        }
        if (now < eventTick)
            return;
        eventTick = now + 200ms;
        auto status = b.playback();
        renderer.refresh(status);
        subs.erase(std::remove_if(subs.begin(), subs.end(), [&](const auto &x) { return x.expires <= now; }),
                   subs.end());
        for (auto &s : subs) {
            auto body = renderer.changes(s.service, status, s.peer);
            if (body != s.last)
                notify(s, body);
        }
    }
    void pump(Backend &b, int wait) {
        tick(b);
        fd_set reads, writes;
        FD_ZERO(&reads);
        FD_ZERO(&writes);
        Socket highest = 0;
        auto watch = [&](Socket s, fd_set &set) {
#ifndef _WIN32
            require(s < FD_SETSIZE, "Socket descriptor exceeds select capacity");
#endif
            FD_SET(s, &set);
            highest = std::max(highest, s);
        };
        watch(tcp.s, reads);
        watch(udp.s, reads);
        for (auto &c : clients)
            watch(c.fd.s, c.output.empty() ? reads : writes);
        wait = std::clamp(wait, 0, 100);
        timeval tv{0, wait * 1000};
        int rc = select(static_cast<int>(highest + 1), &reads, &writes, nullptr, &tv);
        if (rc < 0) {
            if (again())
                return;
            throw std::runtime_error("Socket poll failed");
        }
        discovery();
        for (auto it = clients.begin(); it != clients.end();) {
            auto &c = *it;
            bool done = Time::now() >= c.deadline;
            if (!done && c.output.empty() && FD_ISSET(c.fd.s, &reads)) {
                char buf[8192];
                int n = recv(c.fd.s, buf, sizeof(buf), 0);
                if (n <= 0)
                    done = n == 0 || !again();
                else {
                    c.input.append(buf, n);
                    Http h;
                    int status = parse_http(c.input, h);
                    if (status)
                        c.output = serialize(status == 200 ? route(h, c.peer, b) : Response{status, {}});
                }
            } else if (!done && !c.output.empty() && FD_ISSET(c.fd.s, &writes)) {
                if (c.connecting) {
                    int error = 0;
                    Length len = sizeof(error);
                    done =
                        getsockopt(c.fd.s, SOL_SOCKET, SO_ERROR, reinterpret_cast<char *>(&error), &len) != 0 ||
                        error != 0;
                    c.connecting = false;
                }
                if (!done) {
                    int n = send(c.fd.s, c.output.data() + c.sent, static_cast<int>(c.output.size() - c.sent),
                                 send_flags);
                    if (n > 0)
                        c.sent += n;
                    else
                        done = n == 0 || !again();
                    done = done || c.sent == c.output.size();
                }
            }
            if (done)
                it = clients.erase(it);
            else
                ++it;
        }
        if (FD_ISSET(tcp.s, &reads)) {
            sockaddr_in peer{};
            Length len = sizeof(peer);
            Fd fd(accept(tcp.s, reinterpret_cast<sockaddr *>(&peer), &len));
            if (selectable(fd.s) && localPeer(peer) && clients.size() < 24 && nonblock(fd.s))
                clients.push_back({std::move(fd), ipof(peer), {}, {}});
        }
    }
};
Server::Server(const std::string &ip, int prefix, std::string name, std::string uuid)
    : impl(std::make_unique<Impl>(ip, prefix, std::move(name), std::move(uuid))) {}
Server::~Server() = default;
int Server::port() const { return impl->port; }
void Server::pump(Backend &b, int wait) { impl->pump(b, wait); }
} // namespace castora::dlna
