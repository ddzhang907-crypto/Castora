#include "hls.hpp"
#include <algorithm>
#include <map>
#include <vector>

namespace castora::airplay {
namespace {
using View = std::string_view;
constexpr View tag = "#YT-EXT-CONDENSED-URL:";
constexpr size_t maxPlaylist = 4 * 1024 * 1024, maxUri = 4096;

bool uriText(View text) {
    return text.size() <= maxUri && std::none_of(text.begin(), text.end(), [](unsigned char c) {
               return c <= 32 || c == 127 || c == '\\' || c == '"';
           });
}

struct SegmentPattern {
    View base, prefix;
    std::vector<View> names;

    bool parse(View attributes) {
        std::map<View, View> fields;
        while (!attributes.empty()) {
            const auto eq = attributes.find('=');
            if (!eq || eq == View::npos || eq > 64 || fields.size() >= 16)
                return false;
            const auto key = attributes.substr(0, eq);
            attributes.remove_prefix(eq + 1);
            const bool quoted = !attributes.empty() && attributes.front() == '"';
            if (quoted)
                attributes.remove_prefix(1);
            const auto end = attributes.find(quoted ? '"' : ',');
            if (quoted && end == View::npos)
                return false;
            if (!fields.emplace(key, attributes.substr(0, end)).second)
                return false;
            if (end == View::npos)
                break;
            attributes.remove_prefix(end + (quoted ? 1 : 0));
            if (attributes.empty())
                break;
            if (attributes.front() != ',')
                return false;
            attributes.remove_prefix(1);
        }
        if (!fields.count("BASE-URI") || !fields.count("PARAMS") || !fields.count("PREFIX"))
            return false;
        base = fields["BASE-URI"];
        prefix = fields["PREFIX"];
        if (base.empty() || !uriText(base) || !uriText(prefix))
            return false;
        const auto colon = base.find(':');
        if (colon < base.find_first_of("/?#") && base.substr(0, colon + 3) != "https://" &&
            base.substr(0, colon + 3) != "http://" && base.substr(0, colon + 3) != "mlhls://" &&
            base.substr(0, colon + 3) != "nfhls://")
            return false;
        auto params = fields["PARAMS"];
        for (;;) {
            const auto comma = params.find(',');
            const auto key = params.substr(0, comma);
            if (key.empty() || key.size() > 64 || names.size() == 32 ||
                key.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-") !=
                    View::npos ||
                std::find(names.begin(), names.end(), key) != names.end())
                return false;
            names.push_back(key);
            if (comma == View::npos)
                return true;
            params.remove_prefix(comma + 1);
        }
    }

    bool expand(View line, std::string &url) const {
        if (line.substr(0, prefix.size()) != prefix)
            return false;
        line.remove_prefix(prefix.size());
        auto path = base.substr(0, base.find_first_of("?#"));
        if (path.empty())
            return false;
        const auto suffix = base.substr(path.size());
        if (path.back() == '/')
            path.remove_suffix(1);
        url.assign(path);
        for (size_t i = 0; i < names.size(); ++i) {
            const auto slash = line.find('/');
            const auto value = line.substr(0, slash);
            if (value.empty() || value == "." || value == ".." || !uriText(value) ||
                value.find_first_of("?#") != View::npos || (slash == View::npos) != (i + 1 == names.size()))
                return false;
            url.append("/").append(names[i]).append("/").append(value);
            if (slash != View::npos)
                line.remove_prefix(slash + 1);
        }
        url.append(suffix);
        return url.size() <= maxUri;
    }
};
} // namespace

bool expand_hls_playlist(View text, std::string &output) {
    output.clear();
    if (text.size() > maxPlaylist)
        return false;
    if (text.find("\n#YT-EXT-CONDENSED-URL:") == View::npos)
        return true;
    SegmentPattern pattern;
    bool variant = false;
    std::string url;
    while (!text.empty()) {
        const auto lf = text.find('\n');
        auto raw = text.substr(0, lf);
        auto line = raw;
        if (!line.empty() && line.back() == '\r')
            line.remove_suffix(1);
        if (line.substr(0, tag.size()) == tag) {
            if (!pattern.names.empty() || !pattern.parse(line.substr(tag.size())))
                return false;
        } else {
            if (line.size() > 16384)
                return false;
            View content = line;
            if (!line.empty() && line.front() != '#') {
                if (!variant && !pattern.names.empty()) {
                    if (!pattern.expand(line, url))
                        return false;
                    content = url;
                }
                variant = false;
            } else if (line.substr(0, 18) == "#EXT-X-STREAM-INF:") {
                variant = true;
            }
            if (output.size() + content.size() + raw.size() - line.size() + (lf != View::npos) > maxPlaylist)
                return false;
            output.append(content).append(raw.substr(line.size()));
            if (lf != View::npos)
                output.push_back('\n');
        }
        if (lf == View::npos)
            break;
        text.remove_prefix(lf + 1);
    }
    return true;
}
} // namespace castora::airplay
