#include "sdp.hpp"
#include <algorithm>
#include <array>
#include <charconv>
#include <sstream>
namespace castora::airplay {
namespace {
bool decimal(const std::string &s, unsigned &value) {
    auto r = std::from_chars(s.data(), s.data() + s.size(), value);
    return !s.empty() && r.ec == std::errc{} && r.ptr == s.data() + s.size();
}
bool attribute(const std::string &line, const char *name, unsigned &payload, std::string &value) {
    auto at = line.find(' ');
    size_t begin = std::char_traits<char>::length(name);
    if (at == line.npos || at <= begin || !decimal(line.substr(begin, at - begin), payload))
        return false;
    value = line.substr(at + 1);
    return !value.empty();
}
} // namespace
int audio_sdp(const std::string &s, plist::Value &track) {
    using V = plist::Value;
    if (s.size() > 8192 || s.find('\0') != s.npos)
        return 400;
    std::istringstream lines(s);
    std::string line, rtp, fmt, extra;
    unsigned pt = 0, rpt = 0, fpt = 0;
    while (std::getline(lines, line)) {
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        if (line.rfind("a=rsaaeskey:", 0) == 0 || line.rfind("a=fpaeskey:", 0) == 0 ||
            line.rfind("a=aesiv:", 0) == 0 || line.rfind("a=mfiaeskey:", 0) == 0 ||
            line.rfind("a=crypto:", 0) == 0)
            return 501;
        if (line.rfind("m=", 0) == 0) {
            std::istringstream m(line.substr(2));
            std::string media, port, proto;
            if (pt || !(m >> media >> port >> proto >> pt) || (m >> extra) || media != "audio" ||
                proto != "RTP/AVP" || pt < 96 || pt > 127)
                return 415;
        } else if (line.rfind("a=rtpmap:", 0) == 0) {
            if (!rtp.empty() || !attribute(line, "a=rtpmap:", rpt, rtp))
                return 400;
        } else if (line.rfind("a=fmtp:", 0) == 0) {
            if (!fmt.empty() || !attribute(line, "a=fmtp:", fpt, fmt))
                return 400;
        }
    }
    if (!pt || rpt != pt || (!fmt.empty() && fpt != pt))
        return 400;
    unsigned ct = 0, rate = 44100, channels = 2, frames = 352;
    if (rtp.rfind("L16/", 0) == 0 || rtp.rfind("mpeg4-generic/", 0) == 0) {
        auto a = rtp.find('/'), b = rtp.find('/', a + 1);
        if (b == rtp.npos || !decimal(rtp.substr(a + 1, b - a - 1), rate) ||
            !decimal(rtp.substr(b + 1), channels))
            return 400;
        if (a == 3)
            ct = 1;
        else {
            if (fmt.find("mode=AAC-eld") != fmt.npos) {
                ct = 8;
                frames = 480;
            } else if (fmt.find("mode=AAC-hbr") != fmt.npos) {
                ct = 4;
                frames = 1024;
            } else
                return 415;
        }
    } else if (rtp == "AppleLossless") {
        std::istringstream f(fmt);
        std::array<unsigned, 11> x{};
        for (auto &v : x)
            if (!(f >> v))
                return 400;
        if (f >> extra || x[1] != 0 || x[2] != 16 || x[3] != 40 || x[4] != 10 || x[5] != 14)
            return 415;
        ct = 2;
        frames = x[0];
        channels = x[6];
        rate = x[10];
    } else
        return 415;
    if ((rate != 44100 && rate != 48000) || channels < 1 || channels > 2 || frames == 0 || frames > 4096)
        return 415;
    track = V::dict({{"type", V::num(96)},
                     {"ct", V::num(ct)},
                     {"sampleRate", V::num(rate)},
                     {"channels", V::num(channels)},
                     {"spf", V::num(frames)},
                     {"payloadType", V::num(pt)}});
    return 200;
}
bool audio_transport(const std::string &header, uint16_t &control, uint16_t &timing) {
    std::istringstream in(header);
    std::string s;
    if (!std::getline(in, s, ';') || s != "RTP/AVP/UDP")
        return false;
    control = timing = 0;
    bool unicast = false;
    while (std::getline(in, s, ';')) {
        if (s == "unicast") {
            unicast = true;
            continue;
        }
        auto eq = s.find('=');
        auto name = s.substr(0, eq);
        if (name == "destination" || s == "multicast")
            return false;
        if (name != "control_port" && name != "timing_port")
            continue;
        unsigned n = 0;
        auto &port = name == "control_port" ? control : timing;
        if (port || eq == s.npos || !decimal(s.substr(eq + 1), n) || n < 1024 || n > 65535)
            return false;
        port = static_cast<uint16_t>(n);
    }
    return unicast && control && timing;
}
} // namespace castora::airplay
