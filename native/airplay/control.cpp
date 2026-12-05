#include "airplay.hpp"
#include "plist.hpp"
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
std::string xml_plist(const std::string &body) {
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict>" + body + "</dict></plist>";
}
std::string key(const std::string &name, const std::string &value) { return "<key>" + name + "</key>" + value; }
std::string string(const std::string &s) {
    std::string xml = "<string>";
    for (char c : s) {
        if (c == '&')
            xml += "&amp;";
        else if (c == '<')
            xml += "&lt;";
        else if (c == '>')
            xml += "&gt;";
        else
            xml += c;
    }
    return xml + "</string>";
}
std::string integer(uint64_t n) { return "<integer>" + std::to_string(n) + "</integer>"; }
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
bool virtual_url(const std::string &s) { return s.rfind("mlhls://", 0) == 0 || s.rfind("nfhls://", 0) == 0; }
bool valid_item(const std::string &s) {
    return s.size() <= 64 &&
           std::all_of(s.begin(), s.end(), [](unsigned char c) { return c >= 32 && c < 127; });
}
Selection read_item(const plist::Value &root) {
    using V = plist::Value;
    if (root.kind != V::Dict)
        throw plist::Invalid();
    Selection s;
    std::map<std::string, const V *> fields;
    for (const auto &p : root.fields)
        if (!fields.emplace(lower(p.first), &p.second).second)
            throw plist::Invalid();
    auto text = [&](const char *key) -> std::string {
        auto it = fields.find(key);
        if (it == fields.end())
            return {};
        if (it->second->kind != V::Text)
            throw plist::Invalid();
        return it->second->bytes;
    };
    s.url = text("content-location");
    s.session = text("x-apple-session-id");
    s.item = text("uuid");
    if (fields.count("clientbundleid")) s.youtube = text("clientbundleid") == "com.google.ios.youtube";
    else if (fields.count("clientprocname")) s.youtube = text("clientprocname") == "YouTube";
    s.seconds = fields.count("start-position-seconds") != 0;
    auto pos = fields.find(s.seconds ? "start-position-seconds" : "start-position");
    if (pos != fields.end()) {
        const auto &n = *pos->second;
        if (n.kind != V::Real && n.kind != V::Integer)
            throw plist::Invalid();
        s.start = n.kind == V::Real ? n.real : static_cast<double>(n.integer);
    }
    return s;
}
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
        if (n.empty() || res.ec != std::errc{} || res.ptr != n.data() + n.size() ||
            len > (out.path == "/action"           ? 2u * 1024 * 1024
                   : out.method == "SET_PARAMETER" ? 512u * 1024
                                                   : 65536u))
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
            s = read_item(plist::decode(r.body));
        } catch (const plist::Invalid &) {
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
        (s.url.rfind("http://", 0) != 0 && s.url.rfind("https://", 0) != 0 && !virtual_url(s.url)) ||
        std::any_of(s.url.begin(), s.url.end(),
                    [](unsigned char c) { return c <= 32 || c == 127 || c == '\\'; }) ||
        !std::isfinite(s.start) || s.start < 0 || s.start > (s.seconds ? 8640000. : 1.) || !valid_item(s.item))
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
void Control::tick(media::Backend &b, const ResourceBackend &resources) {
    if (resources.deliver) ads_.poll(resources);
    snapshot_ = b.playback();
    if (!owner_.empty() && !itemEnded_ && snapshot_.state == media::State::Ended) {
        notice("type", "itemPlayedToEnd");
        notice("state", "stopped", "ended");
        notice("type", "itemRemoved");
        notice("type", "currentItemChanged");
        itemEnded_ = true;
    }
    if (!owner_.empty() && snapshot_.state == media::State::Empty) {
        if (!itemEnded_)
            notice("type", "itemRemoved");
        previous_ = owner_;
        owner_.clear();
        uri_.clear();
        initial_ = 0;
        properties_.clear();
        ads_.reset();
        youtube_ = false;
    }
    if (initial_ > 0 && snapshot_.seekable && snapshot_.duration > 0) {
        auto offset =
            std::min(snapshot_.duration,
                     static_cast<int64_t>(initial_ * (seconds_ ? 1000. : double(snapshot_.duration))));
        if (!b.command({media::Action::Seek, {}, {}, {}, {}, offset}))
            initial_ = 0;
    }
}
std::string Control::event(const std::string &keyId) const {
    if (keyId != owner_ && keyId != previous_)
        return {};
    if (keyId == owner_ && itemEnded_ && !item_.empty())
        return {};
    const auto state = ads_.position() >= 0 ? "playing" : eventState(snapshot_);
    auto body = key("category", string("video")) +
                key("state", string(keyId == owner_ ? state : "stopped"));
    if (keyId == owner_ && !item_.empty())
        body += key("uuid", string(item_)) + key("sessionID", integer(playerId_));
    return xml_plist(body);
}
void Control::notice(const std::string &field, const std::string &value, const std::string &reason) {
    if (item_.empty() || owner_.empty())
        return;
    auto body =
        key("category", string("video")) + key(field, string(value)) + key("sessionID", integer(playerId_));
    if (value != "currentItemChanged")
        body += key("uuid", string(item_));
    if (!reason.empty())
        body += key("reason", string(reason));
    if (notices_.size() >= 24)
        notices_.pop_front();
    notices_.emplace_back(owner_, xml_plist(body));
}
std::string Control::itemEvent(const std::string &who) {
    auto it =
        std::find_if(notices_.begin(), notices_.end(), [&](const auto &pair) { return pair.first == who; });
    if (it == notices_.end())
        return {};
    auto message = std::move(it->second);
    notices_.erase(it);
    return message;
}
std::string Control::resourceEvent(const std::string &who, const ResourceBackend &resources) {
    if (!resources.take || who != owner_ || !virtual_url(uri_))
        return {};
    auto request = ads_.take(resources);
    if (!request)
        return {};
    auto headers = key("X-Playback-Session-Id", string(who.substr(who.find('|') + 1)));
    if (!request->range.empty())
        headers += key("Range", string(request->range));
    const auto id = integer(request->id), player = integer(request->id + 2);
    if (request->uri == uri_)
        playerId_ = request->id + 2;
    auto message = key("FCUP_Response_ClientInfo", id) + key("FCUP_Response_ClientRef", id) +
                   key("FCUP_Response_Headers", "<dict>" + headers + "</dict>") +
                   key("FCUP_Response_RequestID", id) + key("FCUP_Response_URL", string(request->uri)) +
                   key("sessionID", player);
    return xml_plist(key("type", string("unhandledURLRequest")) + key("sessionID", player) +
                     key("request", "<dict>" + message + "</dict>"));
}
Reply Control::serve(const Request &r, const std::string &peer, media::Backend &b,
                     const ResourceBackend &resources) {
    using namespace media;
    auto who = client(r, peer);
    if (who.empty())
        return {400};
    auto split = r.path.find('?');
    auto path = r.path.substr(0, split);
    auto query = split == r.path.npos ? "" : r.path.substr(split + 1);
    auto info = [&](std::string body) { return Reply{200, xml_plist(body), "text/x-apple-plist+xml"}; };
    if (r.method == "OPTIONS")
        return {};
    if (r.method == "GET" && path == "/info")
        return {200, info_plist(identity_), "application/x-apple-binary-plist"};
    if (r.method == "GET" && path == "/server-info" && identity_.profile.has_raop()) {
        // Legacy URL senders select their video route from this profile, separately from RAOP /info.
        auto mac = string(lower(identity_.device_id));
        return info(key("deviceid", mac) + key("macAddress", mac) + key("features", integer(0x2a7f)) +
                    key("model", string("AppleTV3,1")) + key("protovers", string("1.0")) +
                    key("srcvers", string("200.54")) + key("osBuildVersion", string("11D258")) + key("vv", integer(2)));
    }
    if (r.method == "GET" && path == "/server-info")
        return info(key("deviceid", string(identity_.device_id)) +
                    key("features", "<integer>" + std::to_string(identity_.profile.features) + "</integer>") +
                    key("model", string(identity_.profile.model)) + key("protovers", string("1.0")) +
                    key("srcvers", string(identity_.profile.source_version)));
    if (r.method == "POST" && path == "/fp-setup2")
        return {r.body.size() >= 5 && r.body.compare(0, 4, "FPLY") == 0 ? 421 : 400};
    if (path == "/reverse" && r.method == "POST") {
        if (lower(r.header("upgrade")) != "ptth/1.0" ||
            lower(r.header("connection")).find("upgrade") == std::string::npos)
            return {400};
        return {101, {}, {}, true};
    }
    if (path == "/fp-setup" || path == "/stream" || path == "/auth-setup" || r.method == "SETUP" ||
        r.method == "ANNOUNCE" || r.method == "RECORD")
        return {501};
    tick(b);
    const bool replaceEnded = r.method == "POST" && path == "/play" &&
                              (snapshot_.state == State::Ended || snapshot_.state == State::Error);
    if (!owner_.empty() && owner_ != who && !replaceEnded)
        return {409};
    if (path == "/getProperty" || path == "/setProperty") {
        using V = plist::Value;
        if (owner_ != who)
            return {410};
        if (query.empty() || query.size() > 64 ||
            query.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_") !=
                query.npos)
            return {400};
        const bool write = path == "/setProperty";
        if (write ? r.method != "PUT" : (r.method != "GET" && r.method != "POST"))
            return {405};
        if (!write && query == "enableTrack")
            return {};
        if (!write && (query == "playbackAccessLog" || query == "playbackErrorLog"))
            return info(key("errorCode", integer(0)));
        auto answer = V::dict({{"errorCode", V::num(0)}});
        try {
            if (write) {
                auto body = plist::decode(r.body);
                auto v = body.get("value");
                if (!v)
                    return {400};
                auto bytes = plist::encode(*v);
                size_t total = bytes.size();
                for (const auto &p : properties_)
                    if (p.first != query)
                        total += p.second.size();
                if (total > 65536 || (!properties_.count(query) && properties_.size() >= 32))
                    return {413};
                properties_[query] = std::move(bytes);
            } else {
                auto it = properties_.find(query);
                if (it != properties_.end())
                    answer.fields["value"] = plist::decode(it->second);
                else if (query == "selectedMediaArray" || query == "textMarkupArray")
                    answer.fields["value"] = V::list({});
                else
                    answer.fields["errorCode"] = V::num(1);
            }
            return {200, plist::encode(answer), "application/x-apple-binary-plist"};
        } catch (const plist::Invalid &) {
            return {400};
        }
    }
    if (path == "/feedback" && r.method == "POST" && who == owner_)
        return {};
    if (r.method == "POST" && path == "/action") {
        using V = plist::Value;
        if (owner_ != who && (previous_ != who || !owner_.empty()))
            return {410};
        try {
            const auto root = plist::decode(r.body);
            auto params = root.get("params");
            if (!params || params->kind != V::Dict)
                return {400};
            auto type = root.string("type");
            if (owner_.empty() && type != "playlistInsert")
                return {410};
            if (type == "unhandledURLResponse") {
                auto id = params->get("FCUP_Response_RequestID"),
                     status = params->get("FCUP_Response_StatusCode"), data = params->get("FCUP_Response_Data"),
                     headers = params->get("FCUP_Response_Headers");
                auto uri = params->string("FCUP_Response_URL");
                if (!id || id->kind != V::Integer || id->integer > INT64_MAX || uri.empty() ||
                    uri.size() > 4096 ||
                    (status && (status->kind != V::Integer || (status->integer && status->integer < 100) ||
                                status->integer > 599)) ||
                    (data && data->kind != V::Data) || (headers && headers->kind != V::Dict))
                    return {400};
                int code = status ? static_cast<int>(status->integer) : 0;
                if ((code == 0 || code == 200 || code == 206) && !data)
                    return {400};
                auto range = headers ? headers->string("Content-Range") : "";
                if (headers && range.empty())
                    range = headers->string("content-range");
                if (range.size() > 127 || !resources.deliver)
                    return {400};
                auto intercepted = ads_.deliver(id->integer, uri, code, range, data ? data->bytes : "", resources);
                int result = intercepted ? *intercepted : resources.deliver(id->integer, uri, code, range, data ? data->bytes : "");
                if (result != 200)
                    return {result};
                return info(key("errorCode", "<integer>0</integer>"));
            }
            if (type == "playlistInsert" || type == "playlistRemove") {
                auto item = params->get("item");
                if (item && item->kind != V::Dict)
                    return {400};
                if (type == "playlistRemove" && item && item->get("uuid")) {
                    auto uuid = item->get("uuid");
                    if (uuid->kind != V::Text || uuid->bytes.empty() || !valid_item(uuid->bytes))
                        return {400};
                    if (uuid->bytes != item_)
                        return {}; // Late removal of an earlier item.
                }
                if (type == "playlistInsert" && !item)
                    return {400};
                Request next = r;
                next.path = type == "playlistInsert" ? "/play" : "/stop";
                next.body = type == "playlistInsert" ? plist::encode(*item) : "";
                auto result = serve(next, peer, b, resources);
                if (result.code == 200 && type == "playlistRemove")
                    return info(key("errorCode", integer(0)));
                return result;
            }
            return {501};
        } catch (const plist::Invalid &) {
            return {400};
        }
    }
    if (r.method == "POST" && path == "/play") {
        auto s = selection(r);
        if (!s)
            return {400};
        if (owner_ != who || uri_ != s->url || item_ != s->item || snapshot_.state == State::Ended ||
            snapshot_.state == State::Error) {
            auto ext = lower(s->url.substr(0, s->url.find_first_of("?#")));
            const auto suffix = ext.substr(ext.find_last_of('.') + 1);
            const std::string mime = virtual_url(s->url) || suffix == "m3u8" ? "application/vnd.apple.mpegurl"
                                     : suffix == "mp4" || suffix == "m4v"    ? "video/mp4"
                                                                             : "";
            if (auto code = b.command({Action::Load, s->url, mime}))
                return {code};
            youtube_ = s->youtube.value_or(owner_ == who && youtube_);
            ads_.reset(skipYoutubeAds_ && youtube_ && virtual_url(s->url), s->url);
            if (!itemEnded_)
                notice("type", "itemRemoved");
            properties_.clear();
            playerId_ = 1;
            itemEnded_ = false;
            if (owner_ != who)
                previous_ = owner_;
            owner_ = who;
            uri_ = s->url;
            initial_ = s->start;
            seconds_ = s->seconds;
            item_ = s->item;
            notice("type", "currentItemChanged");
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
        return virtual_url(s->url) ? info(key("errorCode", "<integer>0</integer>")) : Reply{};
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
    auto p = snapshot_;
    const auto adPosition = ads_.position();
    if (adPosition >= 0 && (path == "/scrub" || path == "/playback-info") && r.method == "GET") {
        // XCast's bounded compatibility clock is only reported on the protocol connection.
        p.state = State::Playing; p.position = adPosition; p.duration = 10000; p.seekable = false;
    }
    if (path == "/rate" && r.method == "POST") {
        auto n = query.rfind("value=", 0) == 0 ? decimal(query.substr(6)) : std::nullopt;
        if (!n || (*n != 0 && *n != 1))
            return {400};
        if (*n == 1 && itemEnded_ && virtual_url(uri_) && !item_.empty())
            return {}; // Delayed rate updates belong to the finished item until the sender replaces it.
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
        if (!item_.empty())
            dictionary += key("uuid", string(item_));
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
