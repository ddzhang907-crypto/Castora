#include "airplay.hpp"
#include <algorithm>
#include <charconv>
#include <cmath>
#include <cstring>
#include <iomanip>
#include <locale>
#include <sstream>

namespace castora::airplay {
namespace {
std::string trim(const std::string &s) {
    auto n = s.find_first_not_of(" \t\r\n");
    return n == s.npos ? "" : s.substr(n, s.find_last_not_of(" \t\r\n") - n + 1);
}
std::string lower(std::string s) {
    for (char &c : s)
        if (c >= 'A' && c <= 'Z')
            c += 32;
    return s;
}
std::optional<double> decimal(const std::string &s) {
    if (s.size() > 27 || s.empty())
        return {};
    std::istringstream in(s);
    in.imbue(std::locale::classic());
    double v;
    if (!(in >> v) || !in.eof() || !std::isfinite(v) || v < 0)
        return {};
    return v;
}
std::string real(double v) {
    std::ostringstream out;
    out.imbue(std::locale::classic());
    out << std::fixed << std::setprecision(6) << v;
    return out.str();
}
std::string plist(const std::string &body) {
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict>" + body + "</dict></plist>";
}
std::string key(const std::string &name, const std::string &value) { return "<key>" + name + "</key>" + value; }
std::string string(const std::string &s) { return "<string>" + s + "</string>"; }
std::string num(double n) { return "<real>" + real(n) + "</real>"; }
std::string flag(bool v) { return v ? "<true/>" : "<false/>"; }
std::string field(const std::string &content, const std::string &keyName) {
    std::istringstream lines(content);
    std::string line, found;
    bool seen = false;
    while (std::getline(lines, line)) {
        auto colon = line.find(':');
        if (colon != line.npos && lower(trim(line.substr(0, colon))) == keyName) {
            if (seen)
                return {};
            seen = true;
            found = trim(line.substr(colon + 1));
        }
    }
    return found;
}
// Read only the root dictionary and the scalar values defined for /play. Bound every offset to the object area.
class Plist {
    const std::string &b;
    size_t table = 0, ref = 0, count = 0, root = 0;
    std::vector<size_t> entries;
    uint64_t integer(size_t p, size_t size, size_t limit) const {
        if (size > 8 || !size || p > limit || size > limit - p)
            throw std::out_of_range("plist integer");
        uint64_t n = 0;
        for (size_t i = 0; i < size; i++)
            n = (n << 8) | uint8_t(b[p + i]);
        return n;
    }
    size_t length(size_t &p, unsigned low) const {
        if (low != 15)
            return low;
        unsigned marker = integer(p++, 1, table);
        if ((marker >> 4) != 1 || (marker & 15) > 2)
            throw std::out_of_range("plist length");
        size_t bytes = 1u << (marker & 15);
        auto n = integer(p, bytes, table);
        p += bytes;
        return static_cast<size_t>(n);
    }
    size_t object(size_t r) const { return entries.at(static_cast<size_t>(integer(r, ref, table))); }
    std::string text(size_t p) const {
        unsigned marker = integer(p++, 1, table);
        auto type = marker >> 4;
        auto n = length(p, marker & 15);
        if ((type != 5 && type != 6) || n > 4096 || p > table || n > (table - p) / (type == 6 ? 2 : 1))
            throw std::out_of_range("plist string");
        if (type == 5)
            return b.substr(p, n);
        std::string s;
        for (size_t i = 0; i < n; i++) {
            unsigned ch = integer(p + i * 2, 2, table);
            if (ch < 128)
                s += char(ch);
            else if (ch < 2048) {
                s += char(0xc0 | (ch >> 6));
                s += char(0x80 | (ch & 63));
            } else if (ch < 0xd800 || ch > 0xdfff) {
                s += char(0xe0 | (ch >> 12));
                s += char(0x80 | ((ch >> 6) & 63));
                s += char(0x80 | (ch & 63));
            } else
                throw std::out_of_range("Unsupported UTF-16 surrogate");
        }
        return s;
    }
    double number(size_t p) const {
        unsigned marker = integer(p++, 1, table);
        if ((marker >> 4) == 1 && (marker & 15) <= 3)
            return static_cast<double>(integer(p, 1u << (marker & 15), table));
        if (marker == 0x23) {
            auto bits = integer(p, 8, table);
            double v;
            std::memcpy(&v, &bits, 8);
            return v;
        }
        if (marker == 0x22) {
            uint32_t bits = static_cast<uint32_t>(integer(p, 4, table));
            float v;
            std::memcpy(&v, &bits, 4);
            return v;
        }
        throw std::out_of_range("plist number");
    }

  public:
    explicit Plist(const std::string &data) : b(data) {
        if (b.size() < 40 || b.compare(0, 8, "bplist00"))
            throw std::out_of_range("not binary plist");
        size_t t = b.size() - 32;
        size_t offset = integer(t + 6, 1, b.size());
        ref = integer(t + 7, 1, b.size());
        auto n = integer(t + 8, 8, b.size()), r = integer(t + 16, 8, b.size()),
             tab = integer(t + 24, 8, b.size());
        if (n == 0 || n > 512 || r >= n || tab < 8 || tab > t || ref == 0 || ref > 4 || offset == 0 ||
            offset > 8 || n * offset != t - tab)
            throw std::out_of_range("plist table");
        table = static_cast<size_t>(tab);
        count = static_cast<size_t>(n);
        root = static_cast<size_t>(r);
        for (size_t i = 0; i < count; i++) {
            auto pos = integer(table + offset * i, offset, t);
            if (pos < 8 || pos >= table)
                throw std::out_of_range("plist offset");
            entries.push_back(pos);
        }
    }
    Selection read() const {
        Selection out;
        size_t p = entries.at(root);
        unsigned m = integer(p++, 1, table);
        if ((m >> 4) != 13)
            throw std::out_of_range("plist root");
        auto n = length(p, m & 15);
        if (n > 64 || p > table || 2 * n * ref > table - p)
            throw std::out_of_range("dictionary");
        bool url = false, start = false, sid = false;
        for (size_t i = 0; i < n; i++) {
            auto k = lower(text(object(p + i * ref)));
            auto v = object(p + (n + i) * ref);
            if (k == "content-location") {
                if (url)
                    throw std::out_of_range("duplicate URL");
                url = true;
                out.url = text(v);
            }
            if (k == "x-apple-session-id") {
                if (sid)
                    throw std::out_of_range("duplicate session");
                sid = true;
                out.session = text(v);
            }
            if (k == "start-position") {
                if (start)
                    throw std::out_of_range("duplicate position");
                start = true;
                out.start = number(v);
            }
        }
        return out;
    }
};
std::string eventState(const media::Playback &p) {
    switch (p.state) {
    case media::State::Playing:
        return "playing";
    case media::State::Paused:
        return "paused";
    case media::State::Buffering:
    case media::State::Stopped:
        return "loading";
    default:
        return "stopped";
    }
}
} // namespace
std::string Request::header(const std::string &key) const {
    auto i = headers.find(key);
    return i == headers.end() ? "" : i->second;
}
int read_request(const std::string &data, Request &r, size_t &consumed) {
    consumed = 0;
    auto end = data.find("\r\n\r\n");
    if (end == data.npos)
        return data.size() > 8192 ? 431 : 0;
    if (end > 8192)
        return 431;
    std::istringstream lines(data.substr(0, end));
    std::string line, extra;
    Request out;
    if (!std::getline(lines, line))
        return 400;
    std::istringstream first(line);
    if (!(first >> out.method >> out.path >> out.version) || (first >> extra) ||
        (out.version != "HTTP/1.1" && out.version != "HTTP/1.0" && out.version != "RTSP/1.0"))
        return 400;
    while (std::getline(lines, line)) {
        auto colon = line.find(':');
        if (!colon || colon == line.npos || out.headers.size() >= 48)
            return 400;
        auto k = lower(line.substr(0, colon)), v = trim(line.substr(colon + 1));
        if (k.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789-") != k.npos ||
            std::any_of(v.begin(), v.end(), [](unsigned char c) { return c < 32 || c == 127; }) ||
            !out.headers.emplace(k, v).second)
            return 400;
    }
    if (out.headers.count("transfer-encoding"))
        return 400;
    size_t len = 0;
    if (out.headers.count("content-length")) {
        auto n = out.header("content-length");
        auto res = std::from_chars(n.data(), n.data() + n.size(), len);
        if (n.empty() || res.ec != std::errc{} || res.ptr != n.data() + n.size() || len > 65536)
            return 413;
    }
    if (data.size() < end + 4 + len)
        return 0;
    consumed = end + 4 + len;
    out.body = data.substr(end + 4, len);
    r = std::move(out);
    return 200;
}
std::optional<Selection> selection(const Request &r) {
    Selection s;
    if (r.body.compare(0, 8, "bplist00") == 0) {
        try {
            s = Plist(r.body).read();
        } catch (const std::out_of_range &) {
            return {};
        }
    } else {
        s.url = field(r.body, "content-location");
        auto f = field(r.body, "start-position");
        if (!f.empty()) {
            auto n = decimal(f);
            if (!n)
                return {};
            s.start = *n;
        }
    }
    if (s.url.size() > 4096 || s.url.empty() ||
        (s.url.rfind("http://", 0) != 0 && s.url.rfind("https://", 0) != 0) ||
        std::any_of(s.url.begin(), s.url.end(),
                    [](unsigned char c) { return c <= 32 || c == 127 || c == '\\'; }) ||
        !std::isfinite(s.start) || s.start < 0 || s.start > 1)
        return {};
    return s;
}
std::string Control::client(const Request &r, const std::string &peer) {
    auto id = r.header("x-apple-session-id");
    if (id.size() > 64 ||
        id.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-") != id.npos)
        return {};
    return peer + "|" + id;
}
void Control::tick(media::Backend &b) {
    snapshot_ = b.playback();
    if (!owner_.empty() && snapshot_.state == media::State::Empty) {
        previous_ = owner_;
        owner_.clear();
        uri_.clear();
        initial_ = 0;
    }
    if (initial_ > 0 && snapshot_.seekable && snapshot_.duration > 0) {
        auto offset = static_cast<int64_t>(initial_ * snapshot_.duration);
        if (!b.command({media::Action::Seek, {}, {}, {}, {}, offset}))
            initial_ = 0;
    }
}
std::string Control::event(const std::string &keyId) const {
    if (keyId != owner_ && keyId != previous_)
        return {};
    return plist(key("category", string("video")) +
                 key("state", string(keyId == owner_ ? eventState(snapshot_) : "stopped")));
}
Reply Control::serve(const Request &r, const std::string &peer, media::Backend &b) {
    using namespace media;
    auto who = client(r, peer);
    if (who.empty())
        return {400};
    auto split = r.path.find('?');
    auto path = r.path.substr(0, split);
    auto query = split == r.path.npos ? "" : r.path.substr(split + 1);
    auto info = [&](std::string body) { return Reply{200, plist(body), "text/x-apple-plist+xml"}; };
    if (r.method == "OPTIONS")
        return {};
    if (r.method == "GET" && path == "/info")
        return {200, info_plist(identity_), "application/x-apple-binary-plist"};
    if (r.method == "GET" && path == "/server-info")
        return info(key("deviceid", string(identity_.device_id)) +
                    key("features", "<integer>" + std::to_string(identity_.profile.features) + "</integer>") +
                    key("model", string(identity_.profile.model)) + key("protovers", string("1.0")) +
                    key("srcvers", string(identity_.profile.source_version)));
    if (path == "/reverse" && r.method == "POST") {
        if (lower(r.header("upgrade")) != "ptth/1.0" ||
            lower(r.header("connection")).find("upgrade") == std::string::npos)
            return {400};
        return {101, {}, {}, true};
    }
    if (path == "/pair-setup" || path == "/pair-verify" || path == "/fp-setup" || path == "/stream" ||
        path == "/auth-setup" || r.method == "SETUP" || r.method == "ANNOUNCE" || r.method == "RECORD")
        return {501};
    tick(b);
    const bool replaceEnded = r.method == "POST" && path == "/play" &&
                              (snapshot_.state == State::Ended || snapshot_.state == State::Error);
    if (!owner_.empty() && owner_ != who && !replaceEnded)
        return {409};
    if (r.method == "POST" && path == "/play") {
        auto s = selection(r);
        if (!s)
            return {400};
        if (owner_ != who || uri_ != s->url || snapshot_.state == State::Ended ||
            snapshot_.state == State::Error) {
            auto ext = lower(s->url.substr(0, s->url.find_first_of("?#")));
            const auto suffix = ext.substr(ext.find_last_of('.') + 1);
            const std::string mime = suffix == "m3u8" ? "application/vnd.apple.mpegurl"
                                   : suffix == "mp4" || suffix == "m4v" ? "video/mp4" : "";
            if (auto code =
                    b.command({Action::Load, s->url, mime}))
                return {code};
            if (owner_ != who) previous_ = owner_;
            owner_ = who;
            uri_ = s->url;
            initial_ = s->start;
        }
        if (auto code = b.command({Action::Play})) {
            b.command({Action::Stop});
            previous_ = who;
            owner_.clear();
            uri_.clear();
            initial_ = 0;
            return {code};
        }
        tick(b);
        return {};
    }
    if (path == "/stop" && r.method == "POST") {
        if (!owner_.empty()) {
            if (auto c = b.command({Action::Stop}))
                return {c};
            tick(b);
        }
        return {};
    }
    if (path != "/rate" && path != "/scrub" && path != "/playback-info")
        return {404};
    if (owner_.empty()) {
        if (path == "/playback-info" && r.method == "GET" && who != previous_)
            return info(key("readyToPlay", flag(false)));
        return {410};
    }
    auto &p = snapshot_;
    if (path == "/rate" && r.method == "POST") {
        auto n = query.rfind("value=", 0) == 0 ? decimal(query.substr(6)) : std::nullopt;
        if (!n || (*n != 0 && *n != 1))
            return {400};
        auto c = b.command({*n ? Action::Play : Action::Pause});
        return {c ? c : 200};
    }
    if (path == "/scrub" && r.method == "POST") {
        auto n = query.rfind("position=", 0) == 0 ? decimal(query.substr(9)) : std::nullopt;
        if (!n || *n > 8640000)
            return {400};
        if (!p.seekable)
            return {409};
        auto ms = static_cast<int64_t>(*n * 1000);
        if (p.duration >= 0 && ms > p.duration)
            return {400};
        initial_ = 0;
        auto c = b.command({Action::Seek, {}, {}, {}, {}, ms});
        return {c ? c : 200};
    }
    if (path == "/scrub" && r.method == "GET")
        return {200,
                "duration: " + real(std::max<int64_t>(p.duration, 0) / 1000.) +
                    "\r\nposition: " + real(p.position / 1000.) + "\r\n",
                "text/parameters"};
    if (path == "/playback-info" && r.method == "GET") {
        bool ready = p.state == State::Playing || p.state == State::Paused || p.state == State::Stopped;
        auto dictionary =
            key("readyToPlay", flag(ready)) + key("playbackBufferEmpty", flag(p.state == State::Buffering));
        if (p.state == State::Error)
            dictionary += key("error", "<dict>" + key("domain", string("CastoraMedia")) +
                                           key("code", "<integer>1</integer>") + "</dict>");
        if (ready) {
            dictionary +=
                key("position", num(p.position / 1000.)) + key("rate", num(p.state == State::Playing ? 1 : 0));
            if (p.duration >= 0)
                dictionary += key("duration", num(p.duration / 1000.));
            if (p.seekable && p.duration >= 0)
                dictionary +=
                    key("seekableTimeRanges", "<array><dict>" + key("start", num(0)) +
                                                  key("duration", num(p.duration / 1000.)) + "</dict></array>");
        }
        return info(dictionary);
    }
    return {405};
}
} // namespace castora::airplay
