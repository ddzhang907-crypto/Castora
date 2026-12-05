#include "dacp.hpp"
#include <algorithm>
#include <charconv>
#include <sstream>
#include <string_view>

namespace castora::airplay {
using namespace net;
using namespace std::chrono_literals;
namespace {
uint32_t big(std::string_view s) {
    uint32_t n = 0;
    for (unsigned char c : s)
        n = (n << 8) | c;
    return n;
}
bool allowsGet(std::string value) {
    std::replace(value.begin(), value.end(), ',', ' ');
    std::istringstream words(value);
    std::string word;
    while (words >> word)
        if (word == "GET")
            return true;
    return false;
}
} // namespace
std::optional<DacpStatus> dacp_status(const std::string &body) {
    std::string_view s(body);
    if (s.size() < 8 || s.size() > 65536 || s.substr(0, 4) != "cmst" || big(s.substr(4, 4)) != s.size() - 8)
        return {};
    s.remove_prefix(8);
    DacpStatus result{};
    bool ok = false;
    int64_t remaining = -1;
    while (!s.empty()) {
        if (s.size() < 8)
            return {};
        const auto tag = s.substr(0, 4);
        const size_t n = big(s.substr(4, 4));
        s.remove_prefix(8);
        if (n > s.size())
            return {};
        auto value = s.substr(0, n);
        s.remove_prefix(n);
        if (tag == "mstt") {
            if (ok || n != 4 || big(value) != 200)
                return {};
            ok = true;
        } else if (tag == "caps") {
            if (result.state || n != 1 || value[0] < 2 || value[0] > 4)
                return {};
            result.state = value[0];
        } else if (tag == "cant" || tag == "cast") {
            auto &field = tag == "cant" ? remaining : result.duration;
            if (field != -1 || n != 4)
                return {};
            field = big(value);
        }
    }
    if (!ok || !result.state || (remaining >= 0 && result.duration >= 0 && remaining > result.duration))
        return {};
    if (remaining >= 0 && result.duration > 0)
        result.position = result.duration - remaining;
    return result;
}
void Dacp::identify(const Request &r, const std::string &peer) {
    if (!id_.empty())
        return;
    auto id = r.header("dacp-id"), token = r.header("active-remote");
    if (id.empty() || id.size() > 16 || id.find_first_not_of("0123456789abcdefABCDEF") != id.npos ||
        token.empty() || token.size() > 10 || token.find_first_not_of("0123456789") != token.npos)
        return;
    uint32_t remote;
    if (std::from_chars(token.data(), token.data() + token.size(), remote).ec != std::errc{})
        return;
    id_ = std::move(id);
    token_ = std::move(token);
    peer_ = peer;
}
Bytes Dacp::query() {
    auto now = Time::now();
    if (id_.empty() || now < nextQuery_)
        return {};
    nextQuery_ = now + (port_ && now < expires_ ? 30s : 3s);
    return dacp_query(id_);
}
void Dacp::discovered(const Bytes &packet, const std::string &peer) {
    if (id_.empty() || peer != peer_)
        return;
    auto record = dacp_srv(packet, id_);
    if (!record)
        return;
    const auto [port, ttl] = *record;
    if (port != port_ || !ttl) {
        // An outstanding command must never be retried against a replacement endpoint.
        deadline_ = {};
        controls_ = false;
        state_.reset();
        nextStatus_ = nextProbe_ = {};
    }
    port_ = ttl ? port : 0;
    expires_ = Time::now() + std::chrono::seconds(std::min<uint32_t>(ttl, 120));
}
bool Dacp::begin(Operation op) {
    const char *path = op == Operation::Status ? "playstatusupdate?revision-number=1"
                       : op == Operation::CheckPause || op == Operation::Pause ? "pause"
                                                                               : "playresume";
    const char *method = op == Operation::CheckPause || op == Operation::CheckResume ? "OPTIONS" : "GET";
    Fd sock(socket(AF_INET, SOCK_STREAM, 0));
    auto dst = address(peer_, port_);
    if (!selectable(sock.s) || !nonblock(sock.s) ||
        (connect(sock.s, reinterpret_cast<sockaddr *>(&dst), sizeof(dst)) != 0 && !again()))
        return false;
    request_ = std::string(method) + " /ctrl-int/1/" + path + " HTTP/1.1\r\nHost: " + peer_ + ":" +
               std::to_string(port_) + "\r\nActive-Remote: " + token_ + "\r\nConnection: close\r\n\r\n";
    operation_ = op;
    socket_ = std::move(sock);
    sent_ = 0;
    answer_.clear();
    deadline_ = Time::now() + 1200ms;
    return true;
}
void Dacp::fail(const LiveBackend &live) {
    if (command_ && live.ack)
        live.ack(command_->id, false);
    command_.reset();
    socket_ = Fd{};
    controls_ = false;
    state_.reset();
    if (live.remoteStatus && (capabilitySent_ || reportedState_ != 0))
        live.remoteStatus(false, 0);
    reportedState_ = 0;
    capabilitySent_ = false;
    nextStatus_ = Time::now() + 3s;
    nextProbe_ = nextStatus_;
}
void Dacp::reset(const LiveBackend &live) {
    fail(live);
    *this = Dacp{};
}
void Dacp::finish(const LiveBackend &live, Music &music) {
    socket_ = Fd{};
    auto first = answer_.find("\r\n");
    if (first == answer_.npos || first < 12 || (first > 12 && answer_[12] != ' ') ||
        (answer_.compare(0, 9, "HTTP/1.1 ") && answer_.compare(0, 9, "HTTP/1.0 "))) {
        fail(live);
        return;
    }
    const auto code = answer_.substr(9, 3);
    Request response;
    size_t used = 0;
    // Reuse the bounded header parser for Content-Length, duplicate fields and framing.
    auto message = std::string("GET / HTTP/1.1") + answer_.substr(first);
    if ((code != "200" && code != "204") || read_request(message, response, used) != 200 ||
        used != message.size()) {
        fail(live);
        return;
    }
    if (operation_ == Operation::Pause || operation_ == Operation::Resume) {
        if (command_ && live.ack)
            live.ack(command_->id, command_->revision == music.revision());
        command_.reset();
        nextStatus_ = {};
        return;
    }
    if (operation_ == Operation::Status) {
        state_ = dacp_status(response.body);
        if (!state_) {
            fail(live);
            return;
        }
        if (queryTrack_ == music.revision()) {
            music.fallback(state_->position, state_->duration);
            reportedState_ = state_->state;
            if (live.remoteStatus)
                live.remoteStatus(controls_, state_->state);
        }
        nextStatus_ = Time::now() + 2s;
        if (Time::now() >= nextProbe_ && !begin(Operation::CheckPause))
            fail(live);
        return;
    }
    if (!allowsGet(response.header("allow"))) {
        fail(live);
        return;
    }
    if (operation_ == Operation::CheckPause) {
        if (!begin(Operation::CheckResume))
            fail(live);
        return;
    }
    capabilitySent_ = controls_ = true;
    nextProbe_ = Time::now() + 15s;
    if (live.remoteStatus)
        live.remoteStatus(true, queryTrack_ == music.revision() ? reportedState_ : 0);
}
void Dacp::poll(const LiveBackend &live, Music &music) {
    auto now = Time::now();
    if (!port_ || now >= expires_) {
        if (socket_.s != invalid || capabilitySent_)
            fail(live);
        port_ = 0;
        return;
    }
    if (socket_.s == invalid) {
        if (controls_ && live.command)
            command_ = live.command(false);
        if (command_) {
            if (command_->revision != music.revision() || command_->kind == MusicCommand::Seek ||
                !begin(command_->kind == MusicCommand::Pause ? Operation::Pause : Operation::Resume))
                fail(live);
        } else if (now >= nextStatus_) {
            queryTrack_ = music.revision();
            if (!begin(Operation::Status))
                fail(live);
        }
        return;
    }
    if (now >= deadline_) {
        fail(live);
        return;
    }
    if (sent_ < request_.size()) {
        fd_set writable;
        FD_ZERO(&writable);
        FD_SET(socket_.s, &writable);
        timeval immediate{};
        if (select(static_cast<int>(socket_.s + 1), nullptr, &writable, nullptr, &immediate) <= 0)
            return;
        int n = send(socket_.s, request_.data() + sent_, static_cast<int>(request_.size() - sent_), send_flags);
        if (n < 0 && again())
            return;
        if (n <= 0) {
            fail(live);
            return;
        }
        sent_ += n;
        if (sent_ < request_.size())
            return;
    }
    char buf[8192];
    int n = recv(socket_.s, buf, sizeof(buf), 0);
    if (n < 0 && again())
        return;
    if (n < 0 || answer_.size() + size_t(n) > 73728) {
        fail(live);
        return;
    }
    if (!n) {
        finish(live, music);
        return;
    }
    answer_.append(buf, static_cast<size_t>(n));
}
} // namespace castora::airplay
