#include "xcast/protocol.h"
#include <algorithm>
#include <cmath>
#include <limits>
#include <stdexcept>

namespace xcast {
namespace {
void require(bool ok, const char* message) {
    if (!ok)
        throw std::runtime_error(message);
}
uint64_t read64(std::span<const uint8_t> b, size_t p) {
    return (uint64_t(read32(b, p)) << 32) | read32(b, p + 4);
}
void append64(Bytes& b, uint64_t v) {
    append32(b, uint32_t(v >> 32));
    append32(b, uint32_t(v));
}
void text(Bytes& b, const std::string& s, size_t maximum) {
    require(!s.empty() && s.size() <= maximum &&
                validUtf8({reinterpret_cast<const uint8_t*>(s.data()), s.size()}),
            "Invalid text");
    append16(b, uint16_t(s.size()));
    b.insert(b.end(), s.begin(), s.end());
}
std::string readText(std::span<const uint8_t> b, size_t& p, size_t maximum) {
    auto n = read16(b, p);
    p += 2;
    require(n && n <= maximum && p + n <= b.size(), "Invalid string length");
    require(validUtf8(b.subspan(p, n)), "Invalid UTF-8");
    std::string result(reinterpret_cast<const char*>(b.data() + p), n);
    p += n;
    require(result.find_first_not_of(" \t\r\n") != std::string::npos, "Blank string");
    return result;
}
int number(const Json& j, const char* key, int minimum, int maximum) {
    const auto& v = j.at(key);
    require(v.is_number_integer(), "Integer required");
    auto n = v.get<int64_t>();
    require(n >= minimum && n <= maximum, "Integer out of range");
    return int(n);
}
std::string string(const Json& j, const char* key, size_t maximum) {
    const auto& v = j.at(key);
    require(v.is_string(), "String required");
    auto s = v.get<std::string>();
    require(!s.empty() && s.size() <= maximum && s.find_first_not_of(" \t\r\n") != std::string::npos,
            "Invalid string");
    return s;
}
Bytes rtpHeader(uint8_t pt, bool marker, uint16_t sequence, uint32_t timestamp, uint32_t ssrc) {
    Bytes b{0x80, uint8_t(pt | (marker ? 0x80 : 0))};
    append16(b, sequence);
    append32(b, timestamp);
    append32(b, ssrc);
    return b;
}
} // namespace
uint16_t read16(std::span<const uint8_t> b, size_t p) {
    require(p + 2 <= b.size(), "Truncated uint16");
    return uint16_t((b[p] << 8) | b[p + 1]);
}
uint32_t read32(std::span<const uint8_t> b, size_t p) {
    require(p + 4 <= b.size(), "Truncated uint32");
    return (uint32_t(b[p]) << 24) | (uint32_t(b[p + 1]) << 16) | (uint32_t(b[p + 2]) << 8) | b[p + 3];
}
void append16(Bytes& b, uint16_t v) {
    b.push_back(uint8_t(v >> 8));
    b.push_back(uint8_t(v));
}
void append32(Bytes& b, uint32_t v) {
    append16(b, uint16_t(v >> 16));
    append16(b, uint16_t(v));
}
bool validUtf8(std::span<const uint8_t> b) {
    size_t p = 0;
    while (p < b.size()) {
        uint32_t c = b[p++];
        if (c < 128)
            continue;
        unsigned n;
        uint32_t minimum;
        if (c >= 0xc2 && c <= 0xdf) {
            n = 1;
            minimum = 0x80;
            c &= 31;
        } else if (c >= 0xe0 && c <= 0xef) {
            n = 2;
            minimum = 0x800;
            c &= 15;
        } else if (c >= 0xf0 && c <= 0xf4) {
            n = 3;
            minimum = 0x10000;
            c &= 7;
        } else
            return false;
        if (p + n > b.size())
            return false;
        while (n--) {
            auto v = b[p++];
            if ((v & 0xc0) != 0x80)
                return false;
            c = (c << 6) | (v & 63);
        }
        if (c < minimum || c > 0x10ffff || (c >= 0xd800 && c <= 0xdfff))
            return false;
    }
    return true;
}
std::string base64(std::span<const uint8_t> b) {
    static constexpr char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    for (size_t p = 0; p < b.size(); p += 3) {
        uint32_t v = uint32_t(b[p]) << 16;
        if (p + 1 < b.size())
            v |= uint32_t(b[p + 1]) << 8;
        if (p + 2 < b.size())
            v |= b[p + 2];
        out += alphabet[v >> 18];
        out += alphabet[(v >> 12) & 63];
        out += p + 1 < b.size() ? alphabet[(v >> 6) & 63] : '=';
        out += p + 2 < b.size() ? alphabet[v & 63] : '=';
    }
    return out;
}
Bytes unbase64(const std::string& s) {
    static const std::string a = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    require(s.size() % 4 == 0, "Invalid base64 length");
    Bytes b;
    for (size_t p = 0; p < s.size(); p += 4) {
        uint32_t v = 0;
        int pad = 0;
        for (int k = 0; k < 4; ++k) {
            auto c = s[p + k];
            if (c == '=') {
                require(k >= 2 && p + 4 == s.size(), "Invalid base64 padding");
                ++pad;
                v <<= 6;
            } else {
                require(!pad, "Invalid base64 padding");
                auto i = a.find(c);
                require(i != std::string::npos, "Invalid base64 character");
                v = (v << 6) | uint32_t(i);
            }
        }
        require(pad <= 2, "Invalid padding");
        b.push_back(uint8_t(v >> 16));
        if (pad < 2)
            b.push_back(uint8_t(v >> 8));
        if (!pad)
            b.push_back(uint8_t(v));
    }
    return b;
}
int64_t unwrap(uint32_t value, int64_t reference, unsigned bits) {
    require(bits > 0 && bits <= 32, "Invalid wrap width");
    auto range = int64_t(1) << bits;
    auto candidate = (reference & ~(range - 1)) | (int64_t(value) & (range - 1));
    if (candidate - reference > range / 2)
        candidate -= range;
    else if (reference - candidate > range / 2)
        candidate += range;
    return candidate;
}
Bytes discoveryQuery() {
    return {0x58, 0x43, 0x44, 1, 1};
}
Bytes encodeAnnouncement(const Announcement& m) {
    require(m.sequence >= 0 && m.port, "Invalid announcement");
    Bytes b{0x58, 0x43, 0x44, 1, uint8_t(m.alive ? 2 : 3)};
    append64(b, m.sequence);
    append16(b, m.port);
    text(b, m.id, 128);
    text(b, m.name, 512);
    text(b, m.instance, 64);
    require(b.size() <= 1200, "Discovery too large");
    return b;
}
std::optional<Announcement> decodeAnnouncement(std::span<const uint8_t> b) {
    try {
        require(b.size() >= 15 && b.size() <= 1200 && read32(b, 0) == 0x58434401 && (b[4] == 2 || b[4] == 3),
                "Not announcement");
        Announcement m;
        auto seq = read64(b, 5);
        require(seq <= INT64_MAX, "Invalid sequence");
        m.sequence = int64_t(seq);
        m.port = read16(b, 13);
        require(m.port != 0, "Invalid port");
        m.alive = b[4] == 2;
        size_t p = 15;
        m.id = readText(b, p, 128);
        m.name = readText(b, p, 512);
        m.instance = readText(b, p, 64);
        require(p == b.size(), "Trailing bytes");
        return m;
    } catch (...) {
        return std::nullopt;
    }
}
bool sameSubnet(uint32_t local, unsigned prefix, uint32_t remote) {
    if (prefix < 1 || prefix > 32)
        return false;
    auto mask = 0xffffffffu << (32 - prefix);
    return (local & mask) == (remote & mask);
}
void DeviceDirectory::expire(Micros now) {
    std::erase_if(entries_, [&](auto& e) { return e.second.expires <= now; });
    std::erase_if(retired_, [&](auto& e) { return e.second <= now; });
}
void DeviceDirectory::retire(const std::string& id, const std::string& instance, Micros now) {
    retired_[{id, instance}] = now + 12000000;
    if (retired_.size() > 128) {
        auto it = std::min_element(retired_.begin(), retired_.end(),
                                   [](auto& a, auto& b) { return a.second < b.second; });
        retired_.erase(it);
    }
}
void DeviceDirectory::update(const Announcement& m, const std::string& address, const std::string& local,
                             Micros now) {
    expire(now);
    if (retired_.contains({m.id, m.instance}))
        return;
    auto old = entries_.find(m.id);
    if (old != entries_.end() && old->second.instance == m.instance && m.sequence <= old->second.sequence)
        return;
    if (!m.alive) {
        if (old != entries_.end() &&
            (old->second.instance != m.instance || old->second.device.address != address))
            return;
        entries_.erase(m.id);
        retire(m.id, m.instance, now);
        return;
    }
    if (old == entries_.end() && entries_.size() >= 64)
        return;
    if (old != entries_.end() && old->second.instance != m.instance)
        retire(m.id, old->second.instance, now);
    entries_[m.id] = {{m.id, m.name, address, local, m.port}, m.instance, m.sequence, now + 12000000};
}
std::vector<Device> DeviceDirectory::devices() const {
    std::vector<Device> out;
    for (auto& [_, e] : entries_)
        out.push_back(e.device);
    std::sort(out.begin(), out.end(),
              [](auto& a, auto& b) { return std::tie(a.name, a.id) < std::tie(b.name, b.id); });
    return out;
}
Bytes encodeControl(const Message& m) {
    require(m.id >= 0 && !m.type.empty() && m.type.size() <= 64 && m.body.is_object(),
            "Invalid control message");
    Json j = {{"v", m.version},
              {"type", m.type},
              {"id", m.id},
              {"sessionId", m.session ? Json(*m.session) : Json(nullptr)},
              {"body", m.body}};
    auto s = j.dump();
    require(!s.empty() && s.size() <= 65536, "Control frame too large");
    Bytes b;
    append32(b, uint32_t(s.size()));
    b.insert(b.end(), s.begin(), s.end());
    return b;
}
Message decodeControl(std::span<const uint8_t> b) {
    require(!b.empty() && b.size() <= 65536 && validUtf8(b), "Invalid control payload");
    int depth = 0;
    bool quoted = false, escaped = false;
    for (auto c : b) {
        if (quoted) {
            if (escaped)
                escaped = false;
            else if (c == '\\')
                escaped = true;
            else if (c == '"')
                quoted = false;
        } else if (c == '"')
            quoted = true;
        else if (c == '{' || c == '[')
            require(++depth <= 16, "JSON nesting limit");
        else if (c == '}' || c == ']')
            require(--depth >= 0, "Invalid JSON depth");
    }
    require(!quoted && depth == 0, "Incomplete JSON");
    auto j = Json::parse(b.begin(), b.end());
    require(j.is_object(), "Object required");
    Message m;
    m.version = number(j, "v", 1, INT_MAX);
    m.type = string(j, "type", 64);
    require(j.at("id").is_number_integer(), "Invalid request ID");
    m.id = j.at("id").get<int64_t>();
    require(m.id >= 0, "Invalid request ID");
    if (j.contains("sessionId") && !j["sessionId"].is_null())
        m.session = string(j, "sessionId", 128);
    m.body = j.at("body");
    require(m.body.is_object(), "Body required");
    return m;
}
std::vector<Message> ControlFramer::feed(std::span<const uint8_t> b) {
    std::vector<Message> result;
    while (!b.empty()) {
        auto n = std::min(wanted_ - pending_.size(), b.size());
        pending_.insert(pending_.end(), b.begin(), b.begin() + n);
        b = b.subspan(n);
        if (pending_.size() != wanted_)
            continue;
        if (header_) {
            wanted_ = read32(pending_, 0);
            require(wanted_ > 0 && wanted_ <= 65536, "Invalid frame length");
            header_ = false;
        } else {
            result.push_back(decodeControl(pending_));
            wanted_ = 4;
            header_ = true;
        }
        pending_.clear();
    }
    return result;
}
void ControlFramer::eof() const {
    require(header_ && pending_.empty(), "Truncated control stream");
}
ControlHealth ControlIdle::state(Micros now) const {
    return now - lastReceived >= 60000000   ? ControlHealth::Expired
           : now - lastReceived >= 30000000 ? ControlHealth::Suspect
                                            : ControlHealth::Healthy;
}
int avcLevel(int w, int h, int fps) {
    int blocks = ((w + 15) / 16) * ((h + 15) / 16), rate = blocks * fps;
    return blocks <= 3600 && rate <= 108000   ? 31
           : blocks <= 5120 && rate <= 216000 ? 32
           : blocks <= 8192 && rate <= 245760 ? 40
                                              : blocks <= 8704 && rate <= 522240 ? 42
           : blocks <= 36864 && rate <= 983040 ? 51 : 52;
}
int hevcLevel(int w,int h,int fps) {
    int64_t pixels=int64_t(w)*h;
    return pixels<=2228224 && pixels*fps<=66846720 ? 120 : pixels<=2228224 && pixels*fps<=133693440 ? 123 :
        pixels<=8912896 && pixels*fps<=267386880 ? 150 : 153;
}
Json capabilitiesJson(const Capabilities& c, bool legacy, bool extended) {
    Json modes = Json::array();
    for (auto& m : c.video) {
        if (!extended && (m.mime!="video/avc" || std::max(m.width,m.height)>1920 || std::min(m.width,m.height)>1080 || m.minimum>16000000)) continue;
        if (legacy && (std::max(m.width, m.height) > 1280 || std::min(m.width, m.height) > 720 ||
                       m.fps > 30 || m.level != 31))
            continue;
        modes.push_back({{"codec", m.codec},
                         {"width", m.width},
                         {"height", m.height},
                         {"fps", m.fps},
                         {"minBitrate", m.minimum},
                         {"maxBitrate", legacy ? std::min(m.maximum, 6000000) : extended ? m.maximum : std::min(m.maximum,16000000)},
                         {"profile", m.profile},
                         {"level", m.level}});
        if (extended) modes.back()["mime"]=m.mime;
    }
    Json j = {{"video", modes}, {"aacLc48000Stereo", c.aac}};
    if (c.opus && !legacy)
        j["opus48000Stereo"] = true;
    return j;
}
Capabilities parseCapabilities(const Json& j, bool extended) {
    Capabilities c;
    const auto& modes = j.at("video");
    require(modes.is_array() && modes.size() <= (extended ? 128 : 64), "Invalid video capabilities");
    for (auto& v : modes) {
        VideoMode m;
        m.codec = string(v, "codec", 128);
        m.mime = extended ? string(v,"mime",32) : "video/avc";
        require(m.mime=="video/avc" || extended && m.mime=="video/hevc", "Unsupported codec");
        bool hevc=m.mime=="video/hevc";
        m.width = number(v, "width", 16, extended ? 3840 : 1920);
        m.height = number(v, "height", 16, extended ? 3840 : 1920);
        m.fps = number(v, "fps", 1, 60);
        m.minimum = number(v, "minBitrate", 500000, extended ? 64000000 : 16000000);
        m.maximum = number(v, "maxBitrate", m.minimum, extended ? 64000000 : 16000000);
        m.profile = number(v, "profile", hevc ? 1 : 66, hevc ? 1 : 66);
        m.level = number(v, "level", hevc ? 120 : 31, hevc ? 153 : extended ? 52 : 42);
        require(m.width % 2 == 0 && m.height % 2 == 0 && std::min(m.width, m.height) <= (extended ? 2160 : 1080) &&
                    (hevc ? (m.level==120 || m.level==123 || m.level==150 || m.level==153) : (m.level==31 || m.level==32 || m.level==40 || m.level==42 || m.level==51 || m.level==52)) &&
                    m.level >= (hevc ? hevcLevel(m.width,m.height,m.fps) : avcLevel(m.width, m.height, m.fps)),
                "Unsupported video mode");
        c.video.push_back(m);
    }
    c.aac = j.at("aacLc48000Stereo").get<bool>();
    c.opus = j.value("opus48000Stereo", false);
    return c;
}
std::vector<VideoMode> videoCandidates(int w, int h) {
    require(w > 0 && h > 0, "Invalid display size");
    std::vector<VideoMode> out;
    for (auto [longEdge, shortEdge] : std::array<std::pair<int, int>, 4>{
             {{3840,2160}, {2560,1440}, {1920, 1080}, {1280, 720}}}) {
        double scale = std::min({double(longEdge) / std::max(w, h), double(shortEdge) / std::min(w, h), 1.0});
        for (int alignment : {2, 16}) {
            int x = int(std::floor(w * scale + 1e-9)) / alignment * alignment,
                y = int(std::floor(h * scale + 1e-9)) / alignment * alignment;
            if (x < 16 || y < 16)
                continue;
            for (int fps : {60, 30}) {
                VideoMode m{"MF hardware AVC", x, y, fps, 500000, 64000000, 66, avcLevel(x, y, fps)};
                if (std::find(out.begin(), out.end(), m) == out.end())
                    out.push_back(m);
            }
        }
    }
    return out;
}
std::vector<Selection> selectLadder(const Capabilities& local, const Capabilities& remote, int w, int h) {
    std::vector<Selection> out;
    // Stable tier IDs: 0..5 retain their original meaning; QHD appends 6 and 7.
    constexpr int widths[] = {1920,1920,1280,1280,3840,3840,2560,2560}, heights[] = {1080,1080,720,720,2160,2160,1440,1440},
                  rates[] = {8000000,5000000,4000000,2500000,32000000,20000000,14000000,8000000},
                  hevcRates[] = {8000000,5000000,4000000,2500000,20000000,12000000,10000000,6000000};
    std::string selectedMime;
    for (int t : {4,5,6,7,0,1,2,3}) {
        if ((t == 4 || t == 5) && std::max(w,h)<=2560 && std::min(w,h)<=1440) continue;
        if (t >= 6 && std::max(w,h)<=1920 && std::min(w,h)<=1080) continue;
        if (t < 2 && std::max(w, h) <= 1280 && std::min(w, h) <= 720)
            continue;
        double scale =
            std::min({double(widths[t]) / std::max(w, h), double(heights[t]) / std::min(w, h), 1.0});
        int fitW = int(std::ceil(w * scale - 1e-9)), fitH = int(std::ceil(h * scale - 1e-9));
        std::optional<Selection> best;
        for (auto& a : local.video) {
            if ((!selectedMime.empty() && a.mime!=selectedMime) || a.fps != (t % 2 ? 30 : 60) || a.width > fitW || a.height > fitH || a.width < fitW * .98 ||
                a.height < fitH * .98 ||
                std::abs(double(a.width) / a.height - double(w) / h) / (double(w) / h) >= .015)
                continue;
            for (auto& b : remote.video) {
                if (a.mime!=b.mime || a.width != b.width || a.height != b.height || a.fps != b.fps || a.profile != b.profile ||
                    a.level != b.level)
                    continue;
                int low = std::max(a.minimum, b.minimum), high = std::min(a.maximum, b.maximum);
                if (low > high)
                    continue;
                Selection s{a, std::clamp(a.mime=="video/hevc" ? hevcRates[t] : rates[t], low, high), t};
                s.mode.minimum = low;
                s.mode.maximum = high;
                if (!best || a.width * a.height > best->mode.width * best->mode.height ||
                    a.width*a.height==best->mode.width*best->mode.height && a.mime=="video/hevc")
                    best = s;
            }
        }
        if (best && std::none_of(out.begin(), out.end(), [&](auto& s) {
                return s.mode.width == best->mode.width && s.mode.height == best->mode.height &&
                       s.mode.fps == best->mode.fps;
            }))
            { out.push_back(*best); selectedMime=best->mode.mime; }
    }
    return out;
}
std::vector<Bytes> avcNals(std::span<const uint8_t> b) {
    require(!b.empty() && b.size() <= maxAccessUnit, "Invalid AVC sample");
    auto start = [&](size_t p) -> size_t {
        if (p + 3 <= b.size() && b[p] == 0 && b[p + 1] == 0) {
            if (b[p + 2] == 1)
                return 3;
            if (p + 4 <= b.size() && b[p + 2] == 0 && b[p + 3] == 1)
                return 4;
        }
        return 0;
    };
    std::vector<Bytes> out;
    if (start(0)) {
        size_t p = start(0), begin = p;
        while (p < b.size()) {
            auto n = start(p);
            if (n) {
                if (p > begin)
                    out.emplace_back(b.begin() + begin, b.begin() + p);
                p += n;
                begin = p;
            } else
                ++p;
        }
        if (p > begin)
            out.emplace_back(b.begin() + begin, b.end());
    } else {
        size_t p = 0;
        while (p < b.size()) {
            auto n = read32(b, p);
            p += 4;
            require(n > 0 && p + n <= b.size(), "Invalid AVC length prefix");
            out.emplace_back(b.begin() + p, b.begin() + p + n);
            p += n;
        }
    }
    require(!out.empty(), "No NAL units");
    return out;
}
int videoNalType(std::span<const uint8_t> n, bool hevc) {
    require(!n.empty() && !(n[0]&128), "Invalid video NAL header");
    if (!hevc) return n[0]&31;
    require(n.size()>=2 && !(n[0]&1) && !(n[1]&248) && (n[1]&7), "Invalid HEVC layer/temporal ID");
    return (n[0]>>1)&63;
}
void validateVideo(const AvcFormat& f, const VideoMode& m) {
    if (m.mime=="video/avc") { validateAvc(f,m); return; }
    require(m.mime=="video/hevc" && videoNalType(f.vps,true)==32 && videoNalType(f.sps,true)==33 &&
        videoNalType(f.pps,true)==34, "Missing HEVC parameter sets");
    struct Bits {
        Bytes data; size_t at{};
        explicit Bits(const Bytes& n) {
            require(n.size()>=3 && n.size()<=3072,"HEVC parameter size");
            unsigned zeros=0;
            for (size_t i=2;i<n.size();++i) {
                if (zeros>=2 && n[i]==3) { require(i+1<n.size() && n[i+1]<=3,"HEVC escaping"); zeros=0; continue; }
                require(zeros<2 || n[i]>2,"Unescaped HEVC parameter");
                data.push_back(n[i]); zeros=n[i]==0 ? zeros+1 : 0;
            }
        }
        unsigned read(unsigned count) {
            require(count<=32 && at+count<=data.size()*8,"Truncated HEVC parameter");
            unsigned value=0;
            while (count--) { value=(value<<1)|((data[at/8]>>(7-at%8))&1); ++at; }
            return value;
        }
        unsigned ue(unsigned max=65535) {
            unsigned z=0; while (!read(1)) require(++z<=16,"HEVC Exp-Golomb overflow");
            unsigned v=(1u<<z)-1+read(z); require(v<=max,"HEVC field out of bounds"); return v;
        }
    } s(f.sps), v(f.vps), p(f.pps);
    require(s.read(4)==v.read(4),"HEVC VPS reference");
    unsigned layers=s.read(3); require(layers<=6,"HEVC temporal layers"); s.read(1);
    require(s.read(2)==0 && s.read(1)==0 && s.read(5)==1,"HEVC Main tier/profile required");
    s.read(32); s.read(32); s.read(16);
    require(s.read(8)==unsigned(m.level),"HEVC level differs from CONFIG");
    unsigned profiles[7]{},levels[7]{};
    for (unsigned i=0;i<layers;++i) { profiles[i]=s.read(1); levels[i]=s.read(1); }
    if (layers) for (unsigned i=layers;i<8;++i) require(!s.read(2),"HEVC reserved bits");
    for (unsigned i=0;i<layers;++i) { if (profiles[i]) { s.read(32);s.read(32);s.read(24); } if (levels[i]) s.read(8); }
    auto id=s.ue(15); require(s.ue(3)==1,"HEVC 4:2:0 required");
    unsigned w=s.ue(3840),h=s.ue(3840),cx=0,cy=0;
    if (s.read(1)) { auto l=s.ue(1920),r=s.ue(1920),t=s.ue(1920),b=s.ue(1920); cx=2*(l+r);cy=2*(t+b); }
    require(s.ue(8)==0 && s.ue(8)==0,"HEVC 8-bit required"); s.ue(12);
    bool all=s.read(1)!=0;
    for (unsigned i=all ? 0 : layers;i<=layers;++i) { s.ue(16); require(s.ue(16)==0,"HEVC reordering unsupported"); s.ue(); }
    require(w>cx && h>cy && w-cx==unsigned(m.width) && h-cy==unsigned(m.height),"HEVC dimensions differ from CONFIG");
    p.ue(63); require(p.ue(15)==id,"HEVC SPS reference");
}
AvcFormat avcFormat(std::span<const uint8_t> b, bool hevc) {
    AvcFormat f;
    for (auto& n : avcNals(b)) {
        if (videoNalType(n,hevc) == (hevc ? 33 : 7))
            f.sps = n;
        if (videoNalType(n,hevc) == (hevc ? 34 : 8))
            f.pps = n;
        if (hevc && videoNalType(n,true)==32) f.vps=n;
    }
    return f;
}
void validateAvc(const AvcFormat& f, const VideoMode& m) {
    require(f.sps.size() >= 4 && f.sps.size() <= 3072 && (f.sps[0] & 31) == 7 && f.sps[1] == m.profile &&
                f.sps[3] == m.level && !f.pps.empty() && (f.pps[0] & 31) == 8,
            "Encoder SPS/PPS do not match negotiated format");
    struct Bits {
        Bytes bytes;
        size_t at{};
        explicit Bits(const Bytes& nal) {
            unsigned zeros = 0;
            for (size_t i = 1; i < nal.size(); ++i) {
                auto value = nal[i];
                if (zeros >= 2 && value == 3) {
                    require(i + 1 < nal.size() && nal[i + 1] <= 3, "Invalid AVC emulation prevention");
                    zeros = 0;
                    continue;
                }
                bytes.push_back(value);
                zeros = value == 0 ? zeros + 1 : 0;
            }
        }
        uint32_t read(unsigned count) {
            require(count <= 32 && at + count <= bytes.size() * 8, "Truncated AVC syntax");
            uint32_t value = 0;
            while (count--) {
                value = (value << 1) | ((bytes[at / 8] >> (7 - at % 8)) & 1);
                ++at;
            }
            return value;
        }
        uint32_t ue() {
            unsigned zeros = 0;
            while (!read(1))
                require(++zeros <= 20, "AVC Exp-Golomb overflow");
            return (1u << zeros) - 1 + read(zeros);
        }
    } s(f.sps);
    require(s.read(8) == 66, "Only Baseline AVC is supported");
    require((s.read(8) & 3) == 0, "Reserved AVC constraint flags");
    s.read(8);
    auto spsId = s.ue();
    require(spsId <= 31 && s.ue() <= 12, "Invalid AVC frame numbering");
    auto poc = s.ue();
    require(poc <= 2, "Invalid AVC picture order");
    if (poc == 0)
        require(s.ue() <= 12, "Invalid AVC POC width");
    if (poc == 1) {
        s.read(1);
        s.ue();
        s.ue();
        auto cycle = s.ue();
        require(cycle <= 255, "Invalid AVC POC cycle");
        while (cycle--)
            s.ue();
    }
    require(s.ue() <= 16, "Invalid AVC reference count");
    s.read(1);
    auto width = (s.ue() + 1) * 16, height = (s.ue() + 1) * 16;
    require(s.read(1) == 1, "Interlaced AVC is unsupported");
    s.read(1);
    uint32_t left = 0, right = 0, top = 0, bottom = 0;
    if (s.read(1)) {
        left = s.ue();
        right = s.ue();
        top = s.ue();
        bottom = s.ue();
    }
    require(width > (left + right) * 2 && height > (top + bottom) * 2 &&
                width - (left + right) * 2 == uint32_t(m.width) &&
                height - (top + bottom) * 2 == uint32_t(m.height),
            "Encoder SPS dimensions differ from negotiated display");
    Bits p(f.pps);
    require(p.ue() <= 255 && p.ue() == spsId && p.read(1) == 0, "Invalid or non-Baseline AVC PPS");
}
Bytes opusHeader(int skip) {
    require(skip >= 0 && skip <= 960, "Invalid Opus pre-skip");
    return {'O',  'p',  'u', 's', 'H', 'e', 'a', 'd', 1, 2, uint8_t(skip), uint8_t(skip >> 8),
            0x80, 0xbb, 0,   0,   0,   0,   0};
}
size_t VideoPacketizer::wireSize(std::span<const uint8_t> au, const AvcFormat* parameters) const {
    auto cost = [&](std::span<const uint8_t> nal) -> size_t {
        auto type = videoNalType(nal, hevc_);
        require(hevc_ ? type <= 47 : type >= 1 && type <= 23, "Invalid NAL type");
        if (nal.size() <= mtu_ - 12)
            return nal.size() + 12 + 28;
        auto payload = nal.size() - (hevc_ ? 2 : 1);
        auto header = hevc_ ? 15u : 14u;
        auto fragments = (payload + mtu_ - header - 1) / (mtu_ - header);
        return payload + fragments * (header + 28);
    };
    size_t bytes = 0;
    if (parameters)
        for (const auto* nal : {&parameters->vps, &parameters->sps, &parameters->pps})
            if (!nal->empty()) bytes += cost(*nal);
    for (const auto& nal : avcNals(au)) {
        auto type = videoNalType(nal, hevc_);
        if (parameters && (hevc_ ? type >= 32 && type <= 34 : type == 7 || type == 8))
            continue;
        bytes += cost(nal);
    }
    return bytes;
}
std::vector<RtpPacket> VideoPacketizer::packetize(std::span<const uint8_t> au, uint32_t ts) {
    auto nals = avcNals(au);
    std::vector<RtpPacket> packets;
    for (size_t i = 0; i < nals.size(); ++i) {
        auto& n = nals[i];
        int type=videoNalType(n,hevc_);
        require(hevc_ ? type<=47 : type>=1 && type<=23, "Invalid NAL type");
        if (n.size() <= mtu_ - 12) {
            auto seq = sequence_++;
            auto b = rtpHeader(hevc_ ? 100 : 96, i + 1 == nals.size(), seq, ts, ssrc_);
            b.insert(b.end(), n.begin(), n.end());
            packets.push_back({std::move(b), seq, ssrc_, ts});
        } else {
            size_t header=hevc_ ? 2 : 1, p=header;
            while (p < n.size()) {
                auto count = std::min(mtu_ - (hevc_ ? 15 : 14), n.size() - p);
                bool last = p + count == n.size();
                auto seq = sequence_++;
                auto b = rtpHeader(hevc_ ? 100 : 96, last && i + 1 == nals.size(), seq, ts, ssrc_);
                if (hevc_) { b.push_back(uint8_t((n[0]&0x81) | (49<<1))); b.push_back(n[1]); }
                else b.push_back((n[0] & 0xe0) | 28);
                b.push_back(uint8_t(type | (p==header ? 0x80 : 0) | (last ? 0x40 : 0)));
                b.insert(b.end(), n.begin() + p, n.begin() + p + count);
                p += count;
                packets.push_back({std::move(b), seq, ssrc_, ts});
            }
        }
    }
    return packets;
}
RtpPacket audioPacket(std::span<const uint8_t> sample, bool opus, uint32_t ssrc, uint16_t seq, uint32_t ts) {
    require(!sample.empty() && sample.size() <= 1184, "Invalid audio AU");
    auto b = rtpHeader(opus ? 98 : 97, true, seq, ts, ssrc);
    if (!opus) {
        append16(b, 16);
        append16(b, uint16_t(sample.size() << 3));
    }
    b.insert(b.end(), sample.begin(), sample.end());
    return {std::move(b), seq, ssrc, ts};
}
Bytes senderReport(uint32_t ssrc, uint64_t ntp, uint32_t ts, uint32_t packets, uint32_t octets,
                   const std::string& name) {
    require(ssrc && !name.empty() && name.size() <= 255, "Invalid sender report");
    Bytes b{0x80, 200, 0, 6};
    append32(b, ssrc);
    append64(b, ntp);
    append32(b, ts);
    append32(b, packets);
    append32(b, octets);
    size_t length = (11 + name.size() + 3) / 4 * 4;
    b.push_back(0x81);
    b.push_back(202);
    append16(b, uint16_t(length / 4 - 1));
    append32(b, ssrc);
    b.push_back(1);
    b.push_back(uint8_t(name.size()));
    b.insert(b.end(), name.begin(), name.end());
    b.push_back(0);
    while (b.size() % 4)
        b.push_back(0);
    return b;
}
std::optional<Feedback> parseFeedback(std::span<const uint8_t> b) {
    try {
        require(b.size() >= 8 && b.size() <= 1200 && b.size() % 4 == 0, "Invalid RTCP size");
        Feedback f;
        bool cname = false;
        std::optional<std::array<uint32_t, 6>> ingress;
        for (size_t p = 0; p < b.size();) {
            require(p + 8 <= b.size() && (b[p] & 0xe0) == 0x80, "Invalid RTCP header");
            unsigned count = b[p] & 31, type = b[p + 1];
            size_t n = (size_t(read16(b, p + 2)) + 1) * 4;
            require(n >= 8 && p + n <= b.size(), "Truncated RTCP");
            auto part = b.subspan(p, n);
            uint32_t sender = read32(part, 4);
            require(sender != 0, "Zero RTCP SSRC");
            if (p == 0) {
                require(type == 200 || type == 201, "Compound RTCP required");
                f.sender = sender;
            }
            require(sender == f.sender, "Mixed feedback identities");
            switch (type) {
            case 200:
                require(count == 0 && n == 28, "Invalid SR");
                break;
            case 201:
                require(n == 8 + count * 24, "Invalid RR");
                for (size_t q = 8; q < n; q += 24)
                    f.reports.push_back({read32(part, q), read32(part, q + 8), read32(part, q + 12),
                                         read32(part, q + 16), read32(part, q + 20), part[q + 4]});
                break;
            case 202: {
                require(count == 1 && n >= 12 && part[8] == 1, "Invalid SDES");
                size_t length = part[9];
                require(length > 0 && 10 + length < n && part[10 + length] == 0 &&
                            validUtf8(part.subspan(10, length)),
                        "Invalid CNAME");
                for (size_t q = 11 + length; q < n; ++q)
                    require(part[q] == 0, "Invalid SDES padding");
                if (sender == f.sender)
                    cname = true;
                break;
            }
            case 205:
                if (count == 1) {
                    require(n >= 16, "Invalid NACK");
                    auto source = read32(part, 8);
                    auto& seqs = f.nacks[source];
                    for (size_t q = 12; q < n; q += 4) {
                        auto pid = read16(part, q), mask = read16(part, q + 2);
                        seqs.push_back(pid);
                        for (int bit = 0; bit < 16; ++bit)
                            if (mask & (1 << bit))
                                seqs.push_back(uint16_t(pid + bit + 1));
                    }
                    require(seqs.size() <= 256, "NACK overflow");
                } else if (count == 11) {
                    require(n >= 12, "Invalid CCFB");
                    size_t q = 8;
                    while (q < n - 4) {
                        require(q + 8 <= n - 4 && f.congestion.size() < 8, "Invalid CCFB block");
                        Feedback::Congestion c{read32(part, q), read32(part, n - 4), read16(part, q + 4), {}};
                        size_t length = read16(part, q + 6);
                        q += 8;
                        require(c.source && q + ((length + 1) / 2 * 4) <= n - 4, "Truncated CCFB");
                        for (size_t k = 0; k < length; ++k)
                            c.metrics.push_back(read16(part, q + k * 2));
                        q += length * 2;
                        if (length % 2) {
                            require(read16(part, q) == 0, "CCFB padding");
                            q += 2;
                        }
                        f.congestion.push_back(std::move(c));
                    }
                    require(q == n - 4, "CCFB trailing bytes");
                } else
                    throw std::runtime_error("Unsupported RTP feedback");
                break;
            case 206:
                require(count == 1 && n == 12, "Invalid PLI");
                f.pli = true;
                f.pliSource = read32(part, 8);
                break;
            case 204: {
                require(n >= 12, "Invalid APP");
                auto name = read32(part, 8);
                if (count == 0 && n >= 16 && read32(part, 12) == 1) {
                    if (name == 0x58435354) {
                        require(!f.hasApp, "Duplicate XCST");
                        require(n == 72, "Invalid XCST");
                        f.hasApp = true;
                        f.generation = read32(part, 16);
                        f.sequence = read32(part, 20);
                        f.intervalMs = read32(part, 24);
                        f.expected = read32(part, 28);
                        f.received = read32(part, 32);
                        f.videoBytes = read32(part, 36);
                        f.audioReceived = read32(part, 40);
                        f.audioBytes = read32(part, 44);
                        f.expired = read32(part, 48);
                        f.receiveQueueUs = read32(part, 52);
                        f.decodeQueueUs = read32(part, 56);
                        f.decoded = read32(part, 60);
                        f.presented = read32(part, 64);
                        f.playbackWindowMs = read32(part, 68);
                        require(f.generation > 0 && f.generation <= INT_MAX && f.intervalMs >= 1 &&
                                    f.intervalMs <= 10000 && f.playbackWindowMs <= 10000,
                                "Invalid XCST fields");
                    } else if (name == 0x58435258) {
                        require(!ingress, "Duplicate XCRX");
                        require(n == 40, "Invalid XCRX");
                        std::array<uint32_t, 6> a;
                        for (size_t k = 0; k < a.size(); ++k)
                            a[k] = read32(part, 16 + 4 * k);
                        require(a[5] <= 1, "Invalid ingress flags");
                        ingress = a;
                    } else if (name == 0x58435448) {
                        require(!f.transport, "Duplicate XCTH");
                        require(n == 60, "Invalid XCTH");
                        std::array<uint32_t, 11> a;
                        for (size_t k = 0; k < a.size(); ++k)
                            a[k] = read32(part, 16 + 4 * k);
                        require(a[0] > 0 && a[0] <= INT_MAX && a[2] <= INT_MAX && a[3] <= 2,
                                "Invalid transport health");
                        f.transport = a;
                    }
                }
                break;
            }
            default:
                throw std::runtime_error("Unsupported RTCP packet");
            }
            p += n;
        }
        require(cname, "Missing compound CNAME");
        if (ingress && f.hasApp && (*ingress)[0] == f.generation && (*ingress)[1] == f.sequence) {
            f.hasIngress = true;
            f.ingressQueueUs =
                uint32_t(std::min<uint64_t>(UINT32_MAX, uint64_t((*ingress)[2]) + (*ingress)[3]));
            f.ingressDrops = (*ingress)[4];
            f.kernelTimestamps = (*ingress)[5] == 1;
        }
        if (f.transport &&
            (!f.hasApp || (*f.transport)[0] != f.generation || (*f.transport)[1] != f.sequence))
            f.transport.reset();
        return f;
    } catch (...) {
        return std::nullopt;
    }
}
} // namespace xcast
