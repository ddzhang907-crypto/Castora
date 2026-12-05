#include "../net/socket.hpp"
#include "airplay.hpp"
#include "transport.hpp"
#include <algorithm>
#include <chrono>
#include <random>
#include <stdexcept>

namespace castora::airplay {
using namespace net;
using namespace std::chrono_literals;
namespace {
const auto group = "224.0.0.251";
struct Client {
    Fd fd;
    std::string peer, in, out, reverseKey, last, session, deviceId;
    size_t sent = 0;
    bool close = false, awaitAck = false;
    Time::time_point deadline = Time::now() + 5s, ackAt{};
    Pairing pairing;
    FairPlay fairplay;
    TransientPair hap;
    RecordCipher cipher;
};
std::string deviceId(const Request &r) {
    std::string result;
    for (char c : r.header("x-apple-device-id")) {
        if (c == ':' || c == '-') continue;
        result += (c >= 'A' && c <= 'F') ? static_cast<char>(c + 'a' - 'A') : c;
    }
    return result;
}
std::string encode(const Reply &r, const Request &req, bool close, bool raop) {
    const char *reason = "Error";
    switch (r.code) {
    case 200:
        reason = "OK";
        break;
    case 101:
        reason = "Switching Protocols";
        break;
    case 400:
        reason = "Bad Request";
        break;
    case 403:
        reason = "Forbidden";
        break;
    case 404:
        reason = "Not Found";
        break;
    case 405:
        reason = "Method Not Allowed";
        break;
    case 409:
        reason = "Conflict";
        break;
    case 410:
        reason = "Gone";
        break;
    case 413:
        reason = "Content Too Large";
        break;
    case 415:
        reason = "Unsupported Media Type";
        break;
    case 421:
        reason = "Misdirected Request";
        break;
    case 422:
        reason = "Unprocessable Content";
        break;
    case 431:
        reason = "Header Fields Too Large";
        break;
    case 453:
        reason = "Not Enough Bandwidth";
        break;
    case 454:
        reason = "Session Not Found";
        break;
    case 455:
        reason = "Method Not Valid in This State";
        break;
    case 461:
        reason = "Unsupported Transport";
        break;
    case 501:
        reason = "Not Implemented";
        break;
    case 503:
        reason = "Unavailable";
        break;
    }
    std::string out = (req.version == "RTSP/1.0" ? "RTSP/1.0 " : "HTTP/1.1 ") + std::to_string(r.code) + " " +
                      reason + "\r\nServer: Castora/1\r\n";
    auto seq = req.header("cseq");
    if (!seq.empty() && seq.size() < 12 && seq.find_first_not_of("0123456789") == seq.npos)
        out += "CSeq: " + seq + "\r\n";
    if (r.reverse)
        out += "Connection: Upgrade\r\nUpgrade: PTTH/1.0\r\n";
    else
        out += std::string("Connection: ") + (close ? "close" : "keep-alive") + "\r\n";
    if (req.method == "OPTIONS") {
        const std::string methods =
            req.version == "RTSP/1.0" && raop
                ? "OPTIONS, GET, POST, ANNOUNCE, SETUP, RECORD, FLUSH, SET_PARAMETER, GET_PARAMETER, TEARDOWN"
                : "OPTIONS, GET, POST";
        out += "Allow: " + methods + "\r\nPublic: " + methods + "\r\n";
    }
    if (!r.type.empty())
        out += "Content-Type: " + r.type + "\r\n";
    return out + r.headers + "Content-Length: " + std::to_string(r.body.size()) + "\r\n\r\n" + r.body;
}
} // namespace
struct Server::Impl {
    NetworkRuntime runtime;
    Fd tcp, udp;
    Identity initial, id;
    std::unique_ptr<Control> control;
    Transport transport;
    std::vector<Client> clients;
    uint32_t network = 0, mask = 0;
    int port = 0, probes = 0, renames = 0;
    bool active = false, second = false;
    Time::time_point next{}, responseDue{}, mediaTick{}, defended{};
    std::vector<Bytes> pending;
    std::map<std::pair<std::string, int>, Time::time_point> lastTrace;
    std::mt19937 rng{std::random_device{}()};
    Time::time_point nextHapChallenge{};
    Impl(const std::string &ip, int prefix, std::string display, const std::string &uuid,
         const std::string &public_key, bool skipYoutubeAds)
        : transport(ip) {
        require(prefix >= 1 && prefix <= 32, "Invalid interface prefix");
        auto addr = address(ip, 0);
        mask = 0xffffffffu << (32 - prefix);
        network = ntohl(addr.sin_addr.s_addr) & mask;
        tcp = Fd(socket(AF_INET, SOCK_STREAM, 0));
        udp = Fd(socket(AF_INET, SOCK_DGRAM, 0));
        require(selectable(tcp.s) && selectable(udp.s) && nonblock(tcp.s) && nonblock(udp.s),
                "Socket unavailable");
        require(bind(tcp.s, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) == 0 && listen(tcp.s, 12) == 0,
                "Cannot listen");
        Length n = sizeof(addr);
        require(getsockname(tcp.s, reinterpret_cast<sockaddr *>(&addr), &n) == 0, "Cannot get port");
        port = ntohs(addr.sin_port);
        int yes = 1;
        option(udp.s, SOL_SOCKET, SO_REUSEADDR, yes);
#ifdef SO_REUSEPORT
        option(udp.s, SOL_SOCKET, SO_REUSEPORT, yes);
#endif
        auto any = address("0.0.0.0", 5353);
        require(bind(udp.s, reinterpret_cast<sockaddr *>(&any), sizeof(any)) == 0, "mDNS port unavailable");
        ip_mreq member{};
        member.imr_multiaddr = address(group, 5353).sin_addr;
        member.imr_interface = addr.sin_addr;
        require(option(udp.s, IPPROTO_IP, IP_ADD_MEMBERSHIP, member) == 0 &&
                    option(udp.s, IPPROTO_IP, IP_MULTICAST_IF, addr.sin_addr) == 0,
                "Cannot join mDNS");
        int hops = 255;
        option(udp.s, IPPROTO_IP, IP_MULTICAST_TTL, hops);
        initial = id = identity(display, uuid, ip, port, public_key);
        control = std::make_unique<Control>(id, skipYoutubeAds);
        next = Time::now() + std::chrono::milliseconds(rng() % 251);
    }
    ~Impl() {
        if (active)
            sendTo(address(group, 5353), announcement(id, true));
    }
    bool local(const sockaddr_in &a) const { return (ntohl(a.sin_addr.s_addr) & mask) == network; }
    void sendTo(const sockaddr_in &dest, const Bytes &pkt) {
        sendto(udp.s, reinterpret_cast<const char *>(pkt.data()), static_cast<int>(pkt.size()), 0,
               reinterpret_cast<const sockaddr *>(&dest), sizeof(dest));
    }
    void dns() {
        const auto now = Time::now();
        const auto multicast = address(group, 5353);
        for (int i = 0; i < 12; i++) {
            std::array<uint8_t, 9001> buf{};
            sockaddr_in peer{};
            Length len = sizeof(peer);
            int size = recvfrom(udp.s, reinterpret_cast<char *>(buf.data()), buf.size(), 0,
                                reinterpret_cast<sockaddr *>(&peer), &len);
            if (size <= 0)
                break;
            if (!local(peer) || ntohs(peer.sin_port) < 1024 || size > 9000)
                continue;
            Bytes packet(buf.begin(), buf.begin() + size);
            if (ntohs(peer.sin_port) == 5353 && (buf[2] & 0x80))
                transport.remoteAnnouncement(packet, ipof(peer));
            auto reply = answer(packet, id, ntohs(peer.sin_port) != 5353);
            if (reply.route == DnsRoute::Conflict) {
                if (ntohs(peer.sin_port) != 5353)
                    continue;
                if (active && (!(buf[2] & 0x80) || now - defended > 10s)) {
                    sendTo(multicast, announcement(id));
                    if (buf[2] & 0x80)
                        defended = now;
                    continue;
                }
                if (active)
                    sendTo(multicast, announcement(id, true));
                if (++renames > 12)
                    throw std::runtime_error("mDNS name conflicts");
                id = initial.numbered(renames + 1);
                control->renamed(id);
                active = false;
                second = false;
                probes = 0;
                pending.clear();
                next = now + 1s;
                continue;
            }
            if (!active)
                continue;
            if (reply.route == DnsRoute::Unicast)
                sendTo(peer, reply.packet);
            if (reply.route == DnsRoute::Multicast && pending.size() < 16 &&
                std::find(pending.begin(), pending.end(), reply.packet) == pending.end()) {
                if (pending.empty())
                    responseDue = now + std::chrono::milliseconds(20 + rng() % 81);
                pending.push_back(std::move(reply.packet));
            }
        }
        auto query = transport.remoteQuery();
        if (!query.empty()) sendTo(multicast, query);
        if (!pending.empty() && now >= responseDue) {
            for (const auto &response : pending)
                sendTo(multicast, response);
            pending.clear();
        }
        if (now < next)
            return;
        if (probes < 3) {
            sendTo(multicast, probe(id));
            ++probes;
            next = now + 250ms;
        } else {
            sendTo(multicast, announcement(id));
            active = true;
            next = now + (second ? 55s : 1s);
            second = true;
        }
    }
    void process(Client &c, media::Backend &b, const Crypto &crypto, const StageTrace &trace,
                 const LiveBackend &live, const ResourceBackend &resources) {
        if (!c.out.empty())
            return;
        if (!c.reverseKey.empty()) {
            if (c.awaitAck && !c.in.empty()) {
                auto end = c.in.find("\r\n\r\n");
                if (end == c.in.npos) {
                    if (c.in.size() > 2048)
                        c.close = true;
                    return;
                }
                if (c.in.rfind("HTTP/1.1 200 ", 0) != 0 && c.in.rfind("HTTP/1.0 200 ", 0) != 0) {
                    c.close = true;
                    return;
                }
                c.in.erase(0, end + 4);
                c.awaitAck = false;
                c.deadline = Time::now() + 180s;
            }
            if (!c.awaitAck) {
                auto event = control->itemEvent(c.reverseKey);
                if (event.empty())
                    event = control->resourceEvent(c.reverseKey, resources);
                const bool queued = !event.empty();
                if (!queued)
                    event = control->event(c.reverseKey);
                if (!event.empty() && (queued || event != c.last)) {
                    auto sep = c.reverseKey.find('|');
                    auto sid = c.reverseKey.substr(sep + 1);
                    c.out = std::string("POST /event HTTP/1.1\r\nContent-Type: text/x-apple-plist+xml\r\n") +
                            (sid.empty() ? "" : "X-Apple-Session-ID: " + sid + "\r\n") +
                            "Content-Length: " + std::to_string(event.size()) + "\r\n\r\n" + event;
                    if (!c.cipher.protect(c.out, crypto)) {
                        c.out.clear();
                        c.close = true;
                        return;
                    }
                    if (!queued)
                        c.last = event;
                    c.awaitAck = true;
                    c.ackAt = Time::now() + 5s;
                }
            }
            return;
        }
        if (c.in.empty())
            return;
        Request req;
        size_t consumed = 0;
        int parsed = read_request(c.in, req, consumed);
        if (!parsed)
            return;
        Reply r;
        bool encrypted = c.cipher.keys.active();
        if (parsed != 200) {
            r.code = parsed;
            c.close = true;
            c.in.clear();
        } else {
            c.in.erase(0, consumed);
            c.close = req.header("connection") == "close" || req.version == "HTTP/1.0";
            auto sid = req.header("x-apple-session-id");
            const auto path = req.path.substr(0, req.path.find('?'));
            const auto incomingDevice = deviceId(req);
            bool mismatch = !incomingDevice.empty() && !c.deviceId.empty() && c.deviceId != incomingDevice;
            if (c.deviceId.empty()) c.deviceId = incomingDevice;
            if (req.method == "POST" && path == "/play") {
                auto command = selection(req);
                if (command && !command->session.empty()) {
                    mismatch |= !sid.empty() && sid != command->session;
                    sid = command->session;
                }
            }
            if (sid.empty())
                sid = c.session;
            if (!sid.empty())
                req.headers["x-apple-session-id"] = sid;
            if (id.profile.has_raop() && crypto && req.header("x-apple-hkp") == "4" &&
                (req.path == "/pair-pin-start" || req.path == "/pair-setup")) {
                if (encrypted || transport.owns(c.fd.s) || c.pairing.pending() || c.pairing.verified())
                    r = {455};
                else if (req.path == "/pair-pin-start")
                    r = (req.method == "POST" && !c.hap.pending() && req.body.empty()) ? Reply{} : Reply{400};
                else if (!c.hap.pending() && Time::now() < nextHapChallenge)
                    r = {503};
                else {
                    if (!c.hap.pending())
                        nextHapChallenge = Time::now() + 250ms;
                    r = c.hap.setup(req, crypto, c.cipher);
                }
                if (r.code != 200)
                    c.close = true;
            } else if (c.hap.pending()) {
                r = {403};
                c.close = true;
            } else if (req.path == "/pair-setup" || req.path == "/pair-verify") {
                r = (transport.owns(c.fd.s) || encrypted) ? Reply{455} : c.pairing.handle(req, id, crypto);
                if (r.code != 200)
                    c.close = true;
            } else if (c.pairing.pending() && !(req.method == "GET" && (path == "/info" || path == "/server-info")) && req.method != "OPTIONS") {
                r = {403};
                c.close = true;
            } else if (req.path == "/fp-setup" && id.profile.has_raop()) {
                r = transport.owns(c.fd.s) ? Reply{455} : c.fairplay.handle(req);
            } else if (id.profile.has_raop() && req.version == "RTSP/1.0" &&
                       (req.method == "ANNOUNCE" || req.method == "SETUP" || req.method == "TEARDOWN" ||
                        req.method == "RECORD" || (req.method == "POST" && (req.path == "/feedback" || req.path == "/audioMode")) ||
                        req.method == "FLUSH" || req.method == "GET_PARAMETER" ||
                        req.method == "SET_PARAMETER")) {
                r = transport.request(req, c.fd.s, c.peer, live, c.hap.events, &c.fairplay, c.pairing.shared(), crypto);
                if (r.code == 200) transport.identifyRemote(req, c.fd.s, c.peer);
            } else if (mismatch) {
                r = {400};
            } else if (transport.playingAudioOnly() && req.method == "POST" && (path == "/play" || path == "/action")) {
                media::Backend video = b;
                video.command = [&](const media::Command &cmd) {
                    if (cmd.action != media::Action::Load) return b.command(cmd);
                    auto audio = std::find_if(clients.begin(), clients.end(),
                        [&](const Client &peer) { return transport.owns(peer.fd.s); });
                    if (audio == clients.end() || audio->peer != c.peer || !live.replaceAudio ||
                        (!audio->deviceId.empty() && !c.deviceId.empty() && audio->deviceId != c.deviceId))
                        return 409;
                    // A validated video load may take the renderer from this sender's companion audio.
                    int code = live.replaceAudio(cmd);
                    if (!code) transport.yieldAudio();
                    return code;
                };
                r = control->serve(req, c.peer, video, resources);
            } else {
                r = control->serve(req, c.peer, b, resources);
            }
            const char *stage = nullptr;
            if (req.path == "/info" || req.path.rfind("/info?", 0) == 0)
                stage = transport.owns(c.fd.s) ? "info-session" : "info";
            else if (req.path == "/pair-setup")
                stage = "identity";
            else if (req.path == "/pair-verify")
                stage = req.body.empty() ? "verify-probe" : req.body.front() == 1 ? "verify-challenge" : "verify-finish";
            else if (path == "/server-info") stage = "video-server-info";
            else if (path == "/fp-setup2") stage = "video-fp-setup2";
            else if (path == "/reverse") stage = "video-reverse";
            else if (path == "/playback-info") stage = "video-playback-info";
            else if (path == "/play") stage = "video";
            else if (path == "/action") stage = "video-action";
            else if (req.path == "/fp-setup")
                stage = "fp-setup";
            else if (req.path == "/auth-setup")
                stage = "auth-setup";
            else if (req.method == "SETUP")
                stage = r.traceStage ? r.traceStage : "setup";
            else if (req.method == "ANNOUNCE")
                stage = "announce";
            else if (req.method == "RECORD")
                stage = "record";
            else if (req.path == "/audioMode")
                stage = "audio-mode";
            else if (req.method == "TEARDOWN")
                stage = "teardown";
            else if (req.method == "SET_PARAMETER" && req.header("content-type").rfind("image/", 0) == 0)
                stage = "artwork";
            else if (req.method == "SET_PARAMETER" && req.header("content-type") == "application/x-dmap-tagged")
                stage = "metadata";
            else if (req.method == "GET_PARAMETER" || req.method == "SET_PARAMETER")
                stage = "parameter";
            else if (req.version == "RTSP/1.0" && r.code >= 400)
                stage = "rtsp-other";
            if (trace && stage) {
                auto &last = lastTrace[{stage, r.code}];
                if (last == Time::time_point{} || Time::now() - last >= 5s) {
                    trace(stage, r.code);
                    last = Time::now();
                }
            }
            if ((r.code == 101 || (r.code == 200 && path == "/play")) && !sid.empty())
                c.session = sid;
            if (r.reverse) {
                auto key = Control::client(req, c.peer);
                for (auto &existing : clients)
                    if (&existing != &c && existing.reverseKey == key)
                        existing.close = true;
                c.reverseKey = key;
                c.close = false;
            }
        }
        c.out = encode(r, req, c.close, id.profile.has_raop());
        if (encrypted && !c.cipher.protect(c.out, crypto)) {
            c.close = true;
            c.out.clear();
        }
        if (!encrypted && c.cipher.keys.active() && !c.in.empty()) {
            std::string pending = std::move(c.in);
            c.in.clear();
            if (!c.cipher.receive(pending.data(), pending.size(), c.in, crypto)) {
                c.close = true;
                c.in.clear();
            }
        }
        c.sent = 0;
        c.deadline = Time::now() + (c.reverseKey.empty() && !transport.owns(c.fd.s) ? 30s : 180s);
    }
    void pump(media::Backend &b, int timeout, const Crypto &crypto, const StageTrace &trace,
              const LiveBackend &live, const ResourceBackend &resources) {
        dns();
        if (Time::now() >= mediaTick) {
            control->tick(b, resources);
            mediaTick = Time::now() + 200ms;
        }
        fd_set reads, writes;
        FD_ZERO(&reads);
        FD_ZERO(&writes);
        Socket top = std::max(tcp.s, udp.s);
        FD_SET(tcp.s, &reads);
        FD_SET(udp.s, &reads);
        transport.watch(reads, top);
        for (auto &c : clients) {
            process(c, b, crypto, trace, live, resources);
            top = std::max(top, c.fd.s);
            if (c.out.empty())
                FD_SET(c.fd.s, &reads);
            else
                FD_SET(c.fd.s, &writes);
        }
        timeval tv{0, std::clamp(timeout, 0, 100) * 1000};
        int n = select(static_cast<int>(top + 1), &reads, &writes, nullptr, &tv);
        if (n < 0) {
            if (again())
                return;
            throw std::runtime_error("Socket poll failed");
        }
        auto now = Time::now();
        transport.poll(live, crypto);
        for (auto it = clients.begin(); it != clients.end();) {
            auto &c = *it;
            bool done = (now >= c.deadline && !(transport.receiving(c.fd.s) && c.in.empty())) ||
                        (c.close && c.out.empty()) || (c.awaitAck && now >= c.ackAt);
            if (!done && FD_ISSET(c.fd.s, &reads)) {
                char buf[8192];
                int count = recv(c.fd.s, buf, sizeof(buf), 0);
                if (count <= 0)
                    done = count == 0 || !again();
                else {
                    if (!c.cipher.receive(buf, count, c.in, crypto) ||
                        c.in.size() > 8192 + 2 * 1024 * 1024 + 8192)
                        done = true;
                    else
                        process(c, b, crypto, trace, live, resources);
                }
            } else if (!done && FD_ISSET(c.fd.s, &writes)) {
                int sent =
                    send(c.fd.s, c.out.data() + c.sent, static_cast<int>(c.out.size() - c.sent), send_flags);
                if (sent <= 0)
                    done = sent == 0 || !again();
                else if ((c.sent += sent) == c.out.size()) {
                    c.out.clear();
                    c.sent = 0;
                    done = c.close;
                }
            }
            if (done) {
                if (!c.reverseKey.empty())
                    control->reverseLost(c.reverseKey, resources);
                transport.disconnected(c.fd.s, live);
                it = clients.erase(it);
            } else
                ++it;
        }
        if (FD_ISSET(tcp.s, &reads)) {
            sockaddr_in addr{};
            Length sz = sizeof(addr);
            Fd fd(accept(tcp.s, reinterpret_cast<sockaddr *>(&addr), &sz));
            if (selectable(fd.s) && local(addr) && clients.size() < 16 && nonblock(fd.s))
                clients.push_back({std::move(fd), ipof(addr)});
        }
    }
};
Server::Server(const std::string &ip, int prefix, std::string name, const std::string &uuid,
               const std::string &public_key, bool skipYoutubeAds)
    : impl_(std::make_unique<Impl>(ip, prefix, std::move(name), uuid, public_key, skipYoutubeAds)) {}
Server::~Server() = default;
int Server::port() const { return impl_->port; }
bool Server::ready() const { return impl_->active; }
void Server::pump(media::Backend &b, int timeout, const Crypto &crypto, const StageTrace &trace,
                  const LiveBackend &live, const ResourceBackend &resources) {
    impl_->pump(b, timeout, crypto, trace, live, resources);
}
} // namespace castora::airplay
