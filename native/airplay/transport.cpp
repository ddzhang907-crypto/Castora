#include "transport.hpp"
#include "sdp.hpp"
#include <algorithm>
#include <array>
#include <cstring>
#include <random>

namespace castora::airplay {
using namespace net;
using namespace std::chrono_literals;
Fd endpoint(const std::string &ip, int type, uint16_t &port) {
    Fd fd(socket(AF_INET, type, 0));
    auto addr = address(ip, 0);
    Length len = sizeof(addr);
    if (!selectable(fd.s) || !nonblock(fd.s) || bind(fd.s, reinterpret_cast<sockaddr *>(&addr), len) != 0 ||
        (type == SOCK_STREAM && listen(fd.s, 2) != 0) ||
        getsockname(fd.s, reinterpret_cast<sockaddr *>(&addr), &len) != 0)
        return Fd{};
    port = ntohs(addr.sin_port);
    return fd;
}
namespace {
void timestamp(char *p) {
    auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                  std::chrono::system_clock::now().time_since_epoch())
                  .count();
    uint64_t stamp = ((static_cast<uint64_t>(ns / 1000000000) + 2208988800ull) << 32) |
                     ((static_cast<uint64_t>(ns % 1000000000) << 32) / 1000000000);
    for (int i = 7; i >= 0; --i) {
        p[i] = static_cast<char>(stamp);
        stamp >>= 8;
    }
}
} // namespace
void Transport::reset(const LiveBackend &live) {
    dacp_.reset(live);
    remote_.cancel(live);
    remote_.cipher = RecordCipher{};
    eventKeys_ = {};
    secureEventUsed_ = false;
    tracks_.stop(live);
    tracks_ = Tracks{};
    music_ = Music{};
    owner_ = invalid;
    announcer_ = invalid;
    announced_ = {};
    event_ = Fd{};
    eventListener_ = Fd{};
    timing_ = Fd{};
    session_.clear();
    sender_ = {};
    eventPort_ = clockPort_ = 0;
    nextTiming_ = {};
}
void Transport::disconnected(Socket control, const LiveBackend &live) {
    if (control == announcer_) {
        announcer_ = invalid;
        announced_ = {};
        if (!owns(control)) dacp_.reset(live);
    }
    if (owns(control))
        reset(live);
}
Reply Transport::setup(const plist::Value &body, Socket control, const std::string &peer,
                       const LiveBackend &live, const FairPlay *fairplay, const std::string &shared, const Crypto &crypto) {
    using V = plist::Value;
    if (body.kind != V::Dict)
        return {400};
    if (owner_ != invalid && !owns(control))
        return {453};
    if (body.get("shk")) return {501};
    const auto encryptedKey = body.get("ekey"), iv = body.get("eiv");
    std::string mediaKey;
    if (encryptedKey || iv) {
        if (!encryptedKey || !iv || encryptedKey->kind != V::Data || iv->kind != V::Data ||
            encryptedKey->bytes.size() != 72 || iv->bytes.size() != 16) return {400};
        if (!fairplay || !crypto) return {403};
        mediaKey = fairplay->unwrap(encryptedKey->bytes);
        if (mediaKey.empty()) return {403};
        if (!shared.empty()) {
            auto hash = crypto(Primitive::Sha512, mediaKey + shared, {});
            if (hash.size() != 64) return {503};
            mediaKey = hash.substr(0, 16);
        }
    }
    auto encryption = body.get("et");
    if (encryption && (encryption->kind != V::Integer ||
        (encryption->integer != 0 && !(encryption->integer == 3 && encryptedKey))))
        return {501};
    if (auto streams = body.get("streams")) {
        if (!owns(control))
            return {454};
        if (encryptedKey) return {455};
        auto reply = tracks_.configure(*streams, ip_, live, eventKeys_.active(), crypto);
        if (reply.code == 200)
            reply.headers = "Session: " + session_ + "\r\n";
        return reply;
    }
    auto clock = body.get("timingPort");
    if (!clock || clock->kind != V::Integer || clock->integer < 1024 || clock->integer > 65535)
        return {400};
    auto protocol = body.string("timingProtocol");
    if (!protocol.empty() && protocol != "NTP")
        return {461};
    if (!mediaKey.empty() && !tracks_.setMediaKey(mediaKey + iv->bytes)) return {455};
    if (!owns(control)) {
        uint16_t timingPort = 0, eventPort = 0;
        auto timing = endpoint(ip_, SOCK_DGRAM, timingPort);
        auto listener = endpoint(ip_, SOCK_STREAM, eventPort);
        if (timing.s == invalid || listener.s == invalid)
            return {503};
        auto remote = address(peer, static_cast<int>(clock->integer));
        if (connect(timing.s, reinterpret_cast<sockaddr *>(&remote), sizeof(remote)) != 0)
            return {503};
        eventListener_ = std::move(listener);
        timing_ = std::move(timing);
        owner_ = control;
        sender_ = remote;
        eventPort_ = eventPort;
        clockPort_ = timingPort;
        session_ = std::to_string(1ull + std::random_device{}());
    } else if (ntohs(sender_.sin_port) != clock->integer)
        return {455};
    return {200,
            plist::encode(V::dict({{"eventPort", V::num(eventPort_)}, {"timingPort", V::num(clockPort_)}})),
            "application/x-apple-binary-plist", false, "Session: " + session_ + "\r\n"};
}
Reply Transport::request(const Request &r, Socket control, const std::string &peer, const LiveBackend &live,
                         const RecordKeys &eventKeys, const FairPlay *fairplay, const std::string &shared,
                         const Crypto &crypto) {
    auto sid = r.header("session");
    sid = sid.substr(0, sid.find(';'));
    // V2 realtime senders may use the implicit session 0 on their already paired control socket.
    const bool implicit = sid == "0" && eventKeys_.active() && owns(control);
    if (!sid.empty() && (!owns(control) || (sid != session_ && !implicit)))
        return {454};
    if (r.method == "ANNOUNCE") {
        if ((owner_ != invalid && !owns(control)) || (announcer_ != invalid && announcer_ != control))
            return {453};
        if (tracks_.any())
            return {455};
        if (r.header("content-type") != "application/sdp")
            return {415};
        plist::Value candidate;
        int code = audio_sdp(r.body, candidate);
        if (code == 200) {
            announcer_ = control;
            announced_ = std::move(candidate);
        }
        return {code};
    }
    if (r.method == "SETUP") {
        if (announcer_ != invalid && announcer_ != control)
            return {453};
        if (!r.header("transport").empty()) {
            if (announcer_ != control)
                return {455};
            uint16_t ctl = 0, timing = 0;
            if (!audio_transport(r.header("transport"), ctl, timing))
                return {461};
            using V = plist::Value;
            auto session = setup(V::dict({{"timingPort", V::num(timing)}}), control, peer, live);
            if (session.code != 200)
                return session;
            announced_.fields["controlPort"] = V::num(ctl);
            auto ports = tracks_.configure(V::list({announced_}), ip_, live);
            if (ports.code != 200) {
                reset(live);
                return ports;
            }
            auto description = plist::decode(ports.body);
            const auto &stream = description.get("streams")->array.front();
            return {200,
                    {},
                    {},
                    false,
                    "Session: " + session_ + "\r\nTransport: RTP/AVP/UDP;unicast;mode=record;server_port=" +
                        std::to_string(stream.get("dataPort")->integer) +
                        ";control_port=" + std::to_string(stream.get("controlPort")->integer) +
                        ";timing_port=" + std::to_string(clockPort_) + "\r\n"};
        }
        try {
            auto response = setup(plist::decode(r.body), control, peer, live, fairplay, shared, crypto);
            if (response.code == 200 && eventKeys.active())
                eventKeys_ = eventKeys;
            return response;
        } catch (const plist::Invalid &) {
            return {400};
        }
    }
    if (!owns(control))
        return {454};
    if (r.method == "POST" && r.path == "/feedback")
        return {};
    if (r.method == "TEARDOWN") {
        if (!r.body.empty()) {
            try {
                auto params = plist::decode(r.body);
                if (params.kind != plist::Value::Dict)
                    return {400};
                if (auto streams = params.get("streams")) {
                    if (streams->kind != plist::Value::Array)
                        return {400};
                    for (const auto &s : streams->array) {
                        auto t = s.get("type");
                        if (!t || t->kind != plist::Value::Integer)
                            return {400};
                    }
                    for (const auto &s : streams->array) {
                        tracks_.remove(s.get("type")->integer, live);
                        if (s.get("type")->integer == 96) {
                            music_ = Music{};
                            dacp_.reset(live);
                        }
                    }
                    return {};
                }
            } catch (const plist::Invalid &) {
                return {400};
            }
        }
        reset(live);
        return {};
    }
    if (r.method == "GET_PARAMETER" && r.body.empty())
        return {};
    if ((r.method == "SET_PARAMETER" || r.method == "GET_PARAMETER") && tracks_.audio())
        return music_.parameters(r, tracks_.rate());
    if (r.method == "RECORD") {
        // A paired URL sender can start the control/timing session before POST /play.
        // The URL admission or a live track owns starting the renderer.
        if (!tracks_.any() && eventKeys_.active())
            return {};
        return {tracks_.start(live)};
    }
    if (r.method == "FLUSH" && tracks_.any()) {
        tracks_.flush(live);
        return {};
    }
    return {455};
}
void Transport::watch(fd_set &reads, Socket &top) const {
    tracks_.watch(reads, top);
    for (auto fd : {eventListener_.s, event_.s, timing_.s})
        if (fd != invalid) {
            FD_SET(fd, &reads);
            top = std::max(top, fd);
        }
}
void Transport::poll(const LiveBackend &live, const Crypto &crypto) {
    if (owner_ == invalid)
        return;
    if (!tracks_.poll(sender_, live, crypto)) {
        reset(live);
        return;
    }
    sockaddr_in peer{};
    Length length = sizeof(peer);
    Fd incoming(accept(eventListener_.s, reinterpret_cast<sockaddr *>(&peer), &length));
    if (selectable(incoming.s) && peer.sin_addr.s_addr == sender_.sin_addr.s_addr && event_.s == invalid &&
        !secureEventUsed_ && nonblock(incoming.s)) {
        event_ = std::move(incoming);
        remote_.cipher = RecordCipher{};
        remote_.cipher.keys = eventKeys_;
        secureEventUsed_ = eventKeys_.active();
    }
    if (tracks_.audio() && !tracks_.mirror() && tracks_.recording) dacp_.poll(live, music_);
    remote_.poll(event_, live, music_.revision(), music_.duration(), crypto);
    if (tracks_.audio() && tracks_.recording)
        music_.publish(live, event_.s != invalid && !tracks_.mirror());
    if (Time::now() >= nextTiming_) {
        std::array<char, 32> message{};
        message[0] = static_cast<char>(0x80);
        message[1] = static_cast<char>(0xd2);
        message[3] = 7;
        timestamp(message.data() + 24);
        send(timing_.s, message.data(), 32, send_flags);
        nextTiming_ = Time::now() + 3s;
    }
    for (int i = 0; i < 4; i++) {
        std::array<char, 33> msg{};
        int n = recv(timing_.s, msg.data(), static_cast<int>(msg.size()), 0);
        if (n < 0)
            break;
        if (n != 32 || static_cast<uint8_t>(msg[1]) != 0xd2)
            continue;
        msg[1] = static_cast<char>(0xd3);
        std::copy_n(msg.data() + 24, 8, msg.data() + 8);
        timestamp(msg.data() + 16);
        timestamp(msg.data() + 24);
        send(timing_.s, msg.data(), 32, send_flags);
    }
}
} // namespace castora::airplay
