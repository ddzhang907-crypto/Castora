#include "protocol.hpp"
#include "tinyxml2.h"
#include <algorithm>
#include <charconv>
#include <cstdio>
#include <sstream>

namespace castora::dlna {
namespace {
using Element = tinyxml2::XMLElement;
const std::string soap_ns = "http://schemas.xmlsoap.org/soap/envelope/";
std::string trim(const std::string &s) {
    auto first = s.find_first_not_of(" \t\r\n");
    return first == s.npos ? "" : s.substr(first, s.find_last_not_of(" \t\r\n") - first + 1);
}
std::optional<int64_t> number(const std::string &s, int64_t max) {
    int64_t n = 0;
    auto r = std::from_chars(s.data(), s.data() + s.size(), n);
    if (s.empty() || r.ec != std::errc{} || r.ptr != s.data() + s.size() || n < 0 || n > max)
        return {};
    return n;
}
std::string local(const Element *e) {
    if (!e)
        return {};
    std::string n = e->Name();
    return n.substr(n.find(':') + 1);
}
std::string ns(const Element *e) {
    if (!e)
        return {};
    std::string q = e->Name();
    auto split = q.find(':');
    auto attr = split == q.npos ? "xmlns" : "xmlns:" + q.substr(0, split);
    for (; e; e = e->Parent() ? e->Parent()->ToElement() : nullptr) {
        if (const char *value = e->Attribute(attr.c_str()))
            return value;
    }
    return {};
}
std::string field(const Fields &f, const std::string &name) {
    auto it = f.find(name);
    return it == f.end() ? "" : it->second;
}
Response envelope(const std::string &inner, int status) {
    return {status,
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"" + soap_ns +
                "\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" + inner +
                "</s:Body></s:Envelope>",
            {{"Content-Type", "text/xml; charset=\"utf-8\""}, {"EXT", ""}}};
}
Response fault(int code) {
    static const std::map<int, std::string> names{{401, "Invalid Action"},
                                                  {402, "Invalid Args"},
                                                  {501, "Action Failed"},
                                                  {701, "Transition not available"},
                                                  {704, "Format not supported"},
                                                  {705, "Transport locked"},
                                                  {710, "Seek mode not supported"},
                                                  {711, "Illegal seek target"},
                                                  {714, "Illegal MIME-type"},
                                                  {716, "Resource not found"},
                                                  {717, "Play speed not supported"},
                                                  {718, "Invalid InstanceID"}};
    auto it = names.find(code);
    return envelope("<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</"
                    "faultstring><detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" +
                        std::to_string(code) + "</errorCode><errorDescription>" +
                        (it == names.end() ? "Action Failed" : it->second) +
                        "</errorDescription></UPnPError></detail></s:Fault>",
                    500);
}
std::string timestamp(int64_t ms) {
    auto s = std::max<int64_t>(0, ms) / 1000;
    char buf[40];
    std::snprintf(buf, sizeof(buf), "%lld:%02d:%02d", static_cast<long long>(s / 3600), int((s / 60) % 60),
                  int(s % 60));
    return buf;
}
std::optional<int64_t> parse_time(std::string t) {
    auto dot = t.find('.');
    int64_t fraction = 0;
    if (dot != t.npos) {
        auto f = t.substr(dot + 1);
        if (f.empty() || f.size() > 3)
            return {};
        auto n = number(f + std::string(3 - f.size(), '0'), 999);
        if (!n)
            return {};
        fraction = *n;
        t.resize(dot);
    }
    auto a = t.find(':'), b = t.find(':', a == t.npos ? 0 : a + 1);
    if (a == t.npos || b == t.npos)
        return {};
    auto h = number(t.substr(0, a), 99999), m = number(t.substr(a + 1, b - a - 1), 59),
         s = number(t.substr(b + 1), 59);
    if (!h || !m || !s)
        return {};
    return ((*h * 60 + *m) * 60 + *s) * 1000 + fraction;
}
std::string transport(State s, bool selected) {
    switch (s) {
    case State::Playing:
        return "PLAYING";
    case State::Buffering:
        return "TRANSITIONING";
    case State::Paused:
        return "PAUSED_PLAYBACK";
    case State::Empty:
        return selected ? "STOPPED" : "NO_MEDIA_PRESENT";
    default:
        return "STOPPED";
    }
}
bool safe_xml(const std::string &s) {
    return s.find('\0') == s.npos && s.find("<!DOCTYPE") == s.npos && s.find("<!ENTITY") == s.npos;
}
std::string text_value(const Element *e) { return e && e->GetText() ? e->GetText() : ""; }
bool media_info(Command &c, const std::string &didl) {
    if (c.uri.empty() || c.uri.size() > 4096 || c.uri.find_first_of(" \t\r\n\\") != c.uri.npos ||
        !(c.uri.rfind("http://", 0) == 0 || c.uri.rfind("https://", 0) == 0) || !safe_xml(didl))
        return false;
    tinyxml2::XMLDocument doc;
    if (!didl.empty() && didl != "NOT_IMPLEMENTED" &&
        doc.Parse(didl.data(), didl.size()) == tinyxml2::XML_SUCCESS) {
        const auto *root = doc.RootElement();
        const auto *item = root ? root->FirstChildElement() : nullptr;
        if (local(root) == "DIDL-Lite" && local(item) == "item") {
            std::string candidate;
            for (auto e = item->FirstChildElement(); e; e = e->NextSiblingElement()) {
                auto n = local(e);
                if (n == "title")
                    c.title = text_value(e);
                if (n == "artist" || (n == "creator" && c.artist.empty()))
                    c.artist = text_value(e);
                if (n == "res" && e->Attribute("protocolInfo")) {
                    std::string info = e->Attribute("protocolInfo");
                    auto first = info.find(':'), second = info.find(':', first + 1),
                         third = info.find(':', second + 1);
                    if (first != info.npos && second != info.npos && third != info.npos) {
                        auto mime = lower(info.substr(second + 1, third - second - 1));
                        if (candidate.empty())
                            candidate = mime;
                        if (trim(text_value(e)) == c.uri)
                            c.mime = mime;
                    }
                }
            }
            if (c.mime.empty())
                c.mime = candidate;
        }
    }
    if (c.mime.empty() || c.mime == "*" || c.mime == "application/octet-stream") {
        const auto path = lower(c.uri.substr(0, c.uri.find_first_of("?#")));
        const auto ext = path.substr(path.find_last_of('.') + 1);
        static const Fields formats{
            {"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"}, {"png", "image/png"},
            {"mp3", "audio/mpeg"}, {"wav", "audio/wav"},   {"m4a", "audio/mp4"},
            {"mp4", "video/mp4"},  {"m4v", "video/mp4"},   {"m3u8", "application/vnd.apple.mpegurl"}};
        c.mime = field(formats, ext);
    }
    if (c.title.size() > 1024 || c.artist.size() > 1024)
        return false;
    return true;
}
} // namespace
int parse_http(const std::string &bytes, Http &req, bool datagram) {
    auto end = bytes.find("\r\n\r\n");
    if (end == bytes.npos)
        return bytes.size() > header_limit ? 431 : 0;
    if (end > header_limit)
        return 431;
    std::istringstream head(bytes.substr(0, end));
    std::string line, version, extra;
    if (!std::getline(head, line))
        return 400;
    std::istringstream start(line);
    Http h;
    if (!(start >> h.method >> h.target >> version) || (start >> extra) ||
        (version != "HTTP/1.1" && version != "HTTP/1.0"))
        return 400;
    while (std::getline(head, line)) {
        auto p = line.find(':');
        if (p == 0 || p == line.npos || !std::isalnum(static_cast<unsigned char>(line[0])))
            return 400;
        auto key = lower(line.substr(0, p)), value = trim(line.substr(p + 1));
        if (key.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789-") != key.npos ||
            std::any_of(value.begin(), value.end(), [](unsigned char c) { return c < 32 && c != '\t'; }) ||
            !h.headers.emplace(key, value).second || h.headers.size() > 64)
            return 400;
    }
    if (h.headers.count("transfer-encoding"))
        return 400;
    int64_t size = 0;
    if (h.headers.count("content-length")) {
        auto n = number(field(h.headers, "content-length"), body_limit);
        if (!n)
            return 413;
        size = *n;
    } else if (h.method == "POST")
        return 411;
    size_t need = end + 4 + static_cast<size_t>(size);
    if (bytes.size() < need)
        return datagram ? 400 : 0;
    if (bytes.size() != need)
        return 400;
    h.body = bytes.substr(end + 4);
    req = std::move(h);
    return 200;
}
std::string serialize(const Response &response) {
    static const std::map<int, std::string> reasons{{200, "OK"},
                                                    {400, "Bad Request"},
                                                    {403, "Forbidden"},
                                                    {404, "Not Found"},
                                                    {405, "Method Not Allowed"},
                                                    {411, "Length Required"},
                                                    {412, "Precondition Failed"},
                                                    {413, "Content Too Large"},
                                                    {431, "Request Header Fields Too Large"},
                                                    {500, "Internal Server Error"},
                                                    {503, "Service Unavailable"}};
    auto it = reasons.find(response.code);
    std::string out = "HTTP/1.1 " + std::to_string(response.code) + " " +
                      (it == reasons.end() ? "Error" : it->second) + "\r\n";
    for (const auto &p : response.headers)
        out += p.first + ": " + p.second + "\r\n";
    return out + "Content-Length: " + std::to_string(response.body.size()) + "\r\nConnection: close\r\n\r\n" +
           response.body;
}
std::optional<std::string> search_target(const Http &r, const std::vector<std::string> &targets) {
    auto st = field(r.headers, "st");
    if (r.method != "M-SEARCH" || r.target != "*" || lower(field(r.headers, "man")) != "\"ssdp:discover\"" ||
        !number(field(r.headers, "mx"), 120))
        return {};
    if (st == "ssdp:all" || std::find(targets.begin(), targets.end(), st) != targets.end())
        return st;
    return {};
}
Renderer::Renderer(std::string n, std::string id) : name(std::move(n)), uuid(std::move(id)) {}
void Renderer::refresh(const Playback &p) {
    if (!uri.empty() && p.state == State::Empty && (!retained || Time::now() > expires)) {
        owner.clear();
        uri.clear();
        metadata.clear();
        retained = false;
        ++revision;
    }
}
Response Renderer::control(const Http &r, const std::string &peer, Backend &backend) {
    for (auto s : {Service::Transport, Service::Rendering, Service::Connection}) {
        if (r.target != path(s) + "/control")
            continue;
        if (r.method != "POST")
            return {405, {}};
        auto header = trim(field(r.headers, "soapaction"));
        if (header.size() > 1 && header.front() == '"' && header.back() == '"')
            header = header.substr(1, header.size() - 2);
        tinyxml2::XMLDocument doc;
        if (!safe_xml(r.body) || doc.Parse(r.body.data(), r.body.size()) != tinyxml2::XML_SUCCESS)
            return fault(402);
        auto root = doc.RootElement();
        auto body = root ? root->FirstChildElement() : nullptr;
        if (local(body) == "Header" && ns(body) == soap_ns)
            body = body->NextSiblingElement();
        auto action = body ? body->FirstChildElement() : nullptr;
        if (local(root) != "Envelope" || ns(root) != soap_ns || local(body) != "Body" || ns(body) != soap_ns ||
            !action || action->NextSiblingElement() || ns(action) != type(s) ||
            header != type(s) + "#" + local(action))
            return fault(401);
        Fields args;
        for (auto e = action->FirstChildElement(); e; e = e->NextSiblingElement()) {
            if (e->FirstChildElement() || !args.emplace(local(e), text_value(e)).second || args.size() > 16)
                return fault(402);
        }
        Values values;
        auto error = invoke(s, local(action), args, peer, backend, values);
        if (error)
            return fault(error);
        std::string data;
        for (const auto &p : values)
            data += "<" + p.first + ">" + xml(p.second) + "</" + p.first + ">";
        return envelope("<u:" + local(action) + "Response xmlns:u=\"" + type(s) + "\">" + data +
                            "</u:" + local(action) + "Response>",
                        200);
    }
    return {404, {}};
}
int Renderer::invoke(Service svc, const std::string &action, const Fields &args, const std::string &peer,
                     Backend &b, Values &v) {
    auto get = [&](const char *n) { return field(args, n); };
    Playback p = b.playback();
    refresh(p);
    if (svc != Service::Connection && get("InstanceID") != "0")
        return 718;
    if (svc == Service::Connection) {
        if (action == "GetProtocolInfo")
            v = {{"Source", ""}, {"Sink", sink_formats()}};
        else if (action == "GetCurrentConnectionIDs")
            v = {{"ConnectionIDs", "0"}};
        else if (action == "GetCurrentConnectionInfo" && get("ConnectionID") == "0")
            v = {{"RcsID", "0"},
                 {"AVTransportID", "0"},
                 {"ProtocolInfo", ""},
                 {"PeerConnectionManager", ""},
                 {"PeerConnectionID", "-1"},
                 {"Direction", "Input"},
                 {"Status", "OK"}};
        else
            return action == "GetCurrentConnectionInfo" ? 706 : 401;
        return 0;
    }
    if (!owner.empty() && peer != owner && !(retained && action == "SetAVTransportURI"))
        return 705;
    if (svc == Service::Rendering) {
        if (action == "ListPresets") {
            v = {{"CurrentPresetNameList", "FactoryDefaults"}};
            return 0;
        }
        if (action == "SelectPreset")
            return get("PresetName") == "FactoryDefaults" ? b.command({Action::Volume, {}, {}, {}, {}, 100})
                                                          : 402;
        if (get("Channel") != "Master")
            return 402;
        if (action == "GetMute")
            v = {{"CurrentMute", p.muted ? "1" : "0"}};
        else if (action == "GetVolume")
            v = {{"CurrentVolume", std::to_string(p.volume)}};
        else if (action == "SetVolume" || action == "SetMute") {
            bool mute = action == "SetMute";
            auto value = lower(get(mute ? "DesiredMute" : "DesiredVolume"));
            if (mute && (value == "true" || value == "false"))
                value = value == "true" ? "1" : "0";
            auto n = number(value, mute ? 1 : 100);
            if (!n)
                return 402;
            return b.command({mute ? Action::Mute : Action::Volume, {}, {}, {}, {}, *n});
        } else
            return 401;
        return 0;
    }
    if (action == "SetAVTransportURI") {
        if (!args.count("CurrentURI"))
            return 402;
        auto next = get("CurrentURI"), meta = get("CurrentURIMetaData");
        if (next.empty()) {
            int err = b.command({Action::Stop});
            if (!err) {
                owner.clear();
                uri.clear();
                metadata.clear();
                retained = false;
                ++revision;
            }
            return err;
        }
        if (next == uri && !retained && p.state != State::Error && p.state != State::Ended)
            return 0;
        Command c{Action::Load, next};
        if (!media_info(c, meta))
            return 714;
        int err = b.command(c);
        if (!err) {
            owner = peer;
            uri = next;
            metadata = meta;
            mime = c.mime;
            retained = false;
            ++revision;
        }
        return err;
    }
    if (action == "Play") {
        if (get("Speed") != "1")
            return 717;
        if (uri.empty())
            return 701;
        if (retained) {
            Command c{Action::Load, uri};
            if (!media_info(c, metadata))
                return 714;
            if (auto err = b.command(c))
                return err;
            retained = false;
        }
        return b.command({Action::Play});
    }
    if (action == "Stop") {
        if (uri.empty() || retained)
            return 0;
        int err = b.command({Action::Stop});
        if (!err) {
            retained = true;
            expires = Time::now() + std::chrono::seconds(30);
            ++revision;
        }
        return err;
    }
    if (action == "Pause")
        return uri.empty() ? 701 : b.command({Action::Pause});
    if (action == "Seek") {
        if (get("Unit") != "REL_TIME" && get("Unit") != "ABS_TIME")
            return 710;
        if (!p.seekable)
            return 710;
        auto pos = parse_time(get("Target"));
        if (!pos || (p.duration >= 0 && *pos > p.duration))
            return 711;
        return b.command({Action::Seek, {}, {}, {}, {}, *pos});
    }
    const bool selected = !uri.empty();
    if (action == "GetTransportInfo")
        v = {{"CurrentTransportState", transport(p.state, selected)},
             {"CurrentTransportStatus", p.state == State::Error ? "ERROR_OCCURRED" : "OK"},
             {"CurrentSpeed", "1"}};
    else if (action == "GetPositionInfo")
        v = {{"Track", selected ? "1" : "0"},
             {"TrackDuration", timestamp(p.duration)},
             {"TrackMetaData", metadata},
             {"TrackURI", uri},
             {"RelTime", timestamp(p.position)},
             {"AbsTime", timestamp(p.position)},
             {"RelCount", "-1"},
             {"AbsCount", "-1"}};
    else if (action == "GetMediaInfo")
        v = {{"NrTracks", selected ? "1" : "0"},
             {"MediaDuration", timestamp(p.duration)},
             {"CurrentURI", uri},
             {"CurrentURIMetaData", metadata},
             {"NextURI", ""},
             {"NextURIMetaData", ""},
             {"PlayMedium", selected ? "NETWORK" : "NONE"},
             {"RecordMedium", "NOT_IMPLEMENTED"},
             {"WriteStatus", "NOT_IMPLEMENTED"}};
    else if (action == "GetDeviceCapabilities")
        v = {{"PlayMedia", "NETWORK"}, {"RecMedia", "NOT_IMPLEMENTED"}, {"RecQualityModes", "NOT_IMPLEMENTED"}};
    else if (action == "GetTransportSettings")
        v = {{"PlayMode", "NORMAL"}, {"RecQualityMode", "NOT_IMPLEMENTED"}};
    else if (action == "GetCurrentTransportActions") {
        auto actions =
            p.state == State::Playing ? (mime.rfind("image/", 0) == 0 ? "Stop" : "Pause,Stop") : "Play,Stop";
        v = {{"Actions", selected ? std::string(actions) + (p.seekable ? ",Seek" : "") : ""}};
    } else if (action == "Next" || action == "Previous")
        return 701;
    else
        return 401;
    return 0;
}
std::string Renderer::changes(Service s, const Playback &p, const std::string &peer) const {
    auto prop = [](const std::string &key, const std::string &v) {
        return "<e:property><" + key + ">" + xml(v) + "</" + key + "></e:property>";
    };
    std::string body;
    if (s == Service::Connection)
        body = prop("SourceProtocolInfo", "") + prop("SinkProtocolInfo", sink_formats()) +
               prop("CurrentConnectionIDs", "0");
    else {
        bool av = s == Service::Transport;
        std::string values = av ? "<TransportState val=\"" + transport(p.state, !uri.empty()) +
                                      "\"/><TransportStatus val=\"" +
                                      (p.state == State::Error ? "ERROR_OCCURRED" : "OK") + "\"/>"
                                : "<Volume channel=\"Master\" val=\"" + std::to_string(p.volume) +
                                      "\"/><Mute channel=\"Master\" val=\"" + (p.muted ? "1" : "0") + "\"/>";
        if (av && !uri.empty() && owner == peer) {
            values += "<AVTransportURI val=\"" + xml(uri) + "\"/><CurrentTrackURI val=\"" + xml(uri) +
                      "\"/><CurrentTrackDuration val=\"" + timestamp(p.duration) + "\"/>";
        }
        body = prop("LastChange", std::string("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/") +
                                      (av ? "AVT/" : "RCS/") + "\"><InstanceID val=\"0\">" + values +
                                      "</InstanceID></Event>");
    }
    return "<?xml version=\"1.0\"?><e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" + body +
           "</e:propertyset>";
}
} // namespace castora::dlna
