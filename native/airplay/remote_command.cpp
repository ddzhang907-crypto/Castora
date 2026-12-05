#include "remote_command.hpp"
#include "plist.hpp"
#include <algorithm>
#include <charconv>
#include <sstream>
namespace castora::airplay {
namespace {
// The response can be fragmented. Consume its declared body before releasing this CSeq.
enum class Ack { More, Accepted, Rejected, Invalid };
Ack answer(const std::string &wire, uint32_t sequence) {
    auto header = wire.find("\r\n\r\n");
    if (header == wire.npos)
        return wire.size() > 4096 ? Ack::Invalid : Ack::More;
    if (header > 4096)
        return Ack::Invalid;
    std::istringstream lines(wire.substr(0, header));
    std::string line;
    if (!std::getline(lines, line) || line.size() < 12 || line.compare(0, 9, "RTSP/1.0 "))
        return Ack::Invalid;
    int code = 0;
    auto status = std::from_chars(line.data() + 9, line.data() + 12, code);
    if (status.ec != std::errc{} || status.ptr != line.data() + 12 || code < 100 || code > 599)
        return Ack::Invalid;
    std::optional<uint32_t> seq, size;
    while (std::getline(lines, line)) {
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        auto colon = line.find(':');
        if (colon == line.npos)
            return Ack::Invalid;
        std::string key = line.substr(0, colon);
        std::transform(key.begin(), key.end(), key.begin(),
                       [](unsigned char c) { return static_cast<char>(c >= 'A' && c <= 'Z' ? c + 32 : c); });
        if (key == "transfer-encoding")
            return Ack::Invalid;
        if (key != "cseq" && key != "content-length")
            continue;
        auto &value = key == "cseq" ? seq : size;
        auto first = line.find_first_not_of(" \t", colon + 1);
        if (value || first == line.npos)
            return Ack::Invalid;
        uint32_t n;
        auto r = std::from_chars(line.data() + first, line.data() + line.size(), n);
        if (r.ec != std::errc{} || r.ptr != line.data() + line.size())
            return Ack::Invalid;
        value = n;
    }
    if (!seq || *seq != sequence || size.value_or(0) > 8192)
        return Ack::Invalid;
    size_t total = header + 4 + size.value_or(0);
    if (wire.size() < total)
        return Ack::More;
    if (wire.size() != total)
        return Ack::Invalid;
    if (code < 200 || code >= 300)
        return Ack::Rejected;
    if (size.value_or(0)) {
        try {
            auto body = plist::decode(wire.substr(header + 4));
            auto error = body.get("errorCode");
            if (body.kind != plist::Value::Dict ||
                (error && (error->kind != plist::Value::Integer || error->integer)))
                return Ack::Rejected;
        } catch (const plist::Invalid &) {
            return Ack::Invalid;
        }
    }
    return Ack::Accepted;
}
} // namespace
void RemoteCommand::cancel(const LiveBackend &live) {
    if (pending_ && live.ack)
        live.ack(pending_->id, false);
    pending_.reset();
    outgoing_.clear();
    incoming_.clear();
    sent_ = 0;
}
void RemoteCommand::poll(net::Fd &event, const LiveBackend &live, uint64_t track, int64_t duration,
                         const Crypto &crypto) {
    using namespace net;
    if (event.s == invalid) {
        cancel(live);
        return;
    }
    auto lost = [&] {
        cancel(live);
        event = Fd{};
    };
    if (!pending_ && live.command) {
        auto request = live.command(true);
        if (request) {
            if (request->revision != track || request->position < 0 || request->position > duration) {
                if (live.ack)
                    live.ack(request->id, false);
            } else {
                using V = plist::Value;
                auto options =
                    V::dict({{"kMRMediaRemoteOptionPlaybackPosition", V::decimal(request->position / 1000.)}});
                auto body = plist::encode(V::dict({{"type", V::text("sendMediaRemoteCommand")},
                                                   {"modernMediaRemoteCommand", V::text("24")},
                                                   {"params", std::move(options)}}));
                ++sequence_;
                outgoing_ = "POST /command RTSP/1.0\r\nCSeq: " + std::to_string(sequence_) +
                            "\r\nContent-Type: application/x-apple-binary-plist\r\nContent-Length: " +
                            std::to_string(body.size()) + "\r\n\r\n" + body;
                sent_ = 0;
                pending_ = *request;
                if (!cipher.protect(outgoing_, crypto)) {
                    lost();
                    return;
                }
                deadline_ = Time::now() + std::chrono::milliseconds(1500);
            }
        }
    }
    if (pending_ && Time::now() >= deadline_) {
        lost();
        return;
    }
    if (sent_ < outgoing_.size()) {
        int n = send(event.s, outgoing_.data() + sent_, static_cast<int>(outgoing_.size() - sent_), send_flags);
        if (n < 0 && again())
            return;
        if (n <= 0) {
            lost();
            return;
        }
        sent_ += n;
        if (sent_ < outgoing_.size())
            return;
    }
    char buf[4096];
    int n = recv(event.s, buf, sizeof(buf), 0);
    if (n < 0 && again())
        return;
    if (n <= 0 || !pending_) {
        lost();
        return;
    }
    if (!cipher.receive(buf, n, incoming_, crypto)) {
        lost();
        return;
    }
    auto result = answer(incoming_, sequence_);
    if (result == Ack::More)
        return;
    if (result == Ack::Invalid) {
        lost();
        return;
    }
    if (live.ack)
        live.ack(pending_->id, result == Ack::Accepted && pending_->revision == track);
    pending_.reset();
    outgoing_.clear();
    incoming_.clear();
    sent_ = 0;
}
} // namespace castora::airplay
