#include "music.hpp"
#include <algorithm>
#include <charconv>
#include <cmath>
#include <locale>
#include <sstream>
#include <string_view>

namespace castora::airplay {
namespace {
struct Tags {
    std::optional<std::string> title, artist, id;
};
bool dmap(std::string_view bytes, Tags &out, unsigned depth, unsigned &count) {
    if (depth > 6)
        return false;
    while (!bytes.empty()) {
        if (bytes.size() < 8 || ++count > 512)
            return false;
        auto tag = bytes.substr(0, 4);
        uint32_t n = 0;
        for (size_t i = 4; i < 8; i++)
            n = (n << 8) | static_cast<uint8_t>(bytes[i]);
        bytes.remove_prefix(8);
        if (n > bytes.size())
            return false;
        auto value = bytes.substr(0, n);
        bytes.remove_prefix(n);
        if (tag == "mlit" || tag == "mlcl" || tag == "mdcl") {
            if (!dmap(value, out, depth + 1, count))
                return false;
        } else if (tag == "minm" || tag == "asar") {
            if (n > 2048 || std::any_of(value.begin(), value.end(), [](unsigned char c) { return c < 32; }))
                return false;
            (tag == "minm" ? out.title : out.artist) = std::string(value);
        } else if (tag == "mper" || tag == "miid") {
            if (n != 4 && n != 8)
                return false;
            if (tag == "mper" || !out.id)
                out.id = std::string(value);
        }
    }
    return true;
}
bool number(std::string_view s, uint32_t &out) {
    auto r = std::from_chars(s.data(), s.data() + s.size(), out);
    return !s.empty() && r.ec == std::errc{} && r.ptr == s.data() + s.size();
}
bool progress(std::string_view s, int rate, int64_t &position, int64_t &duration) {
    uint32_t values[3]{};
    for (int i = 0; i < 3; i++) {
        auto end = s.find('/');
        if ((i == 2) != (end == s.npos) || !number(s.substr(0, end), values[i]))
            return false;
        if (i < 2)
            s.remove_prefix(end + 1);
    }
    uint32_t played = values[1] - values[0], span = values[2] - values[0];
    if (played > INT32_MAX || (values[2] && (span > INT32_MAX || played > span)))
        return false;
    position = int64_t(played) * 1000 / rate;
    duration = values[2] ? int64_t(span) * 1000 / rate : -1;
    return true;
}
} // namespace
Reply Music::parameters(const Request &r, int rate) {
    auto type = r.header("content-type");
    type.resize(type.find(';') == type.npos ? type.size() : type.find(';'));
    std::transform(type.begin(), type.end(), type.begin(),
                   [](unsigned char c) { return static_cast<char>(c >= 'A' && c <= 'Z' ? c + 32 : c); });
    if (r.method == "GET_PARAMETER") {
        if (r.body.empty())
            return {};
        if (r.body == "volume\r\n" || r.body == "volume")
            return {200, "volume: " + std::to_string(db_) + "\r\n", "text/parameters"};
        return {451};
    }
    if (type == "application/x-dmap-tagged") {
        Tags tags;
        unsigned count = 0;
        if (r.body.size() > 65536 || !dmap(r.body, tags, 0, count))
            return {400};
        bool changed = (tags.id && !track_.empty() && *tags.id != track_) ||
                       (!tags.id && tags.title && !title_.empty() && *tags.title != title_);
        if (changed) {
            ++revision_;
            title_.clear();
            artist_.clear();
            artwork_ = "";
            position_ = 0;
            duration_ = -1;
            senderProgress_ = false;
            clockDirty_ = true;
        }
        if (tags.id)
            track_ = *tags.id;
        if (tags.title)
            title_ = *tags.title;
        if (tags.artist)
            artist_ = *tags.artist;
        metadataDirty_ = true;
    } else if (type == "image/jpeg" || type == "image/png" || type == "image/none") {
        if (r.body.size() > 512 * 1024)
            return {413};
        if (type == "image/none" && !r.body.empty())
            return {400};
        artwork_ = r.body;
        metadataDirty_ = true;
    } else if (type == "text/parameters") {
        if (r.body.size() > 8192)
            return {400};
        std::istringstream in(r.body);
        std::string line;
        auto p = position_, d = duration_;
        auto level = db_;
        bool clock = false, volume = false;
        while (std::getline(in, line)) {
            if (!line.empty() && line.back() == '\r')
                line.pop_back();
            if (line.empty())
                continue;
            auto colon = line.find(':');
            if (colon == line.npos)
                return {400};
            auto first = line.find_first_not_of(" \t", colon + 1);
            if (first == line.npos)
                return {400};
            auto value = line.substr(first);
            if (line.compare(0, colon, "progress") == 0) {
                if (rate <= 0) return {455};
                if (clock || !progress(value, rate, p, d))
                    return {400};
                clock = true;
            } else if (line.compare(0, colon, "volume") == 0) {
                std::istringstream dec(value);
                dec.imbue(std::locale::classic());
                if (volume || !(dec >> level) || !dec.eof() || !std::isfinite(level) || level > 0 ||
                    level < -144)
                    return {400};
                volume = true;
            } else
                return {451};
        }
        if (clock) {
            senderProgress_ = true;
            position_ = p;
            duration_ = d;
            clockDirty_ = true;
        }
        if (volume) {
            db_ = level;
            volumeDirty_ = true;
        }
    } else
        return {415};
    return {};
}
void Music::fallback(int64_t position, int64_t duration) {
    if (senderProgress_ || position < 0 || duration <= 0 || position > duration)
        return;
    position_ = position;
    duration_ = duration;
    clockDirty_ = true;
}
void Music::publish(const LiveBackend &live, bool seekable) {
    if (metadataDirty_ && live.metadata) {
        live.metadata(title_, artist_, artwork_);
        artwork_.reset();
        metadataDirty_ = false;
    }
    if (live.progress && (clockDirty_ || seekable_ != seekable)) {
        live.progress(clockDirty_ ? position_ : -1, duration_, seekable && duration_ > 0, revision_);
        seekable_ = seekable;
        clockDirty_ = false;
    }
    if (volumeDirty_ && live.volume) {
        live.volume(db_ <= -144 ? 0. : std::pow(10., db_ / 20.));
        volumeDirty_ = false;
    }
}
} // namespace castora::airplay
