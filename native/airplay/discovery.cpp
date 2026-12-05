#include "../net/socket.hpp"
#include "airplay.hpp"
#include <algorithm>
#include <cctype>
#include <cstdio>
#include <stdexcept>

namespace castora::airplay {
namespace {
std::string shorten(const std::string &text, size_t limit) {
    if (text.size() <= limit)
        return text;
    while (limit && (static_cast<unsigned char>(text[limit]) & 0xc0) == 0x80)
        --limit;
    return text.substr(0, limit);
}
} // namespace

Identity identity(std::string display, const std::string &uuid, const std::string &ip, int port,
                  const std::string &public_key) {
    std::string hex;
    for (unsigned char c : uuid) {
        if (c == '-')
            continue;
        if (!std::isxdigit(c))
            throw std::invalid_argument("Invalid installation identity");
        hex += static_cast<char>(std::tolower(c));
    }
    if (hex.size() != 32 || port <= 0 || port > 65535)
        throw std::invalid_argument("Invalid receiver identity or port");
    if (!public_key.empty() && (public_key.size() != 64 ||
                                public_key.find_first_not_of("0123456789abcdef") != std::string::npos))
        throw std::invalid_argument("Invalid Ed25519 public key");
    display.erase(std::remove_if(display.begin(), display.end(), [](unsigned char c) { return c < 32 || c == 127; }),
                  display.end());
    if (display.empty())
        display = "Castora";
    std::string compact, device_id;
    for (int i = 0; i < 6; ++i) {
        auto octet = std::stoi(hex.substr(i * 2, 2), nullptr, 16);
        if (i == 0)
            octet = (octet & 0xfc) | 2;
        char buf[3];
        std::snprintf(buf, sizeof(buf), "%02X", static_cast<unsigned>(octet));
        compact += buf;
        if (i)
            device_id += ':';
        device_id += buf;
    }
    const auto pairing_id = hex.substr(0, 8) + "-" + hex.substr(8, 4) + "-" + hex.substr(12, 4) + "-" +
                            hex.substr(16, 4) + "-" + hex.substr(20);
    const auto addr = ntohl(net::address(ip, 0).sin_addr.s_addr);
    return {shorten(display, 63), compact + "@" + shorten(display, 50), "castora-" + hex.substr(0, 12),
            device_id, pairing_id, public_key,
            {uint8_t(addr >> 24), uint8_t(addr >> 16), uint8_t(addr >> 8), uint8_t(addr)},
            uint16_t(port), public_key.empty() ? video_profile : mirror_discovery_profile};
}

Identity Identity::numbered(unsigned number) const {
    auto result = *this;
    const auto suffix = " (" + std::to_string(number) + ")";
    result.name = shorten(name, 63 - suffix.size()) + suffix;
    result.raop_name = shorten(raop_name, 63 - suffix.size()) + suffix;
    result.host += "-" + std::to_string(number);
    return result;
}

Bytes discovery_txt(const Identity &id, Service service) {
    Bytes out;
    auto add = [&](const char *key, const std::string &value) {
        const std::string field = std::string(key) + "=" + value;
        if (field.size() > 255)
            throw std::length_error("DNS-SD TXT string too long");
        out.push_back(static_cast<uint8_t>(field.size()));
        out.insert(out.end(), field.begin(), field.end());
    };
    char features[16];
    std::snprintf(features, sizeof(features), "0x%X", static_cast<unsigned>(id.profile.features));
    if (service == Service::AirPlay) {
        add("deviceid", id.device_id);
        add("features", features);
        add("model", id.profile.model);
        add("srcvers", id.profile.source_version);
        add("pw", "false");
        if (id.profile.has_raop()) {
            add("flags", "0x4");
            add("vv", "2");
            add("pi", id.pairing_id);
            add("pk", id.public_key);
        }
    } else {
        add("ft", features);
        add("am", id.profile.model);
        add("vs", id.profile.source_version);
        add("pk", id.public_key);
        for (const auto &[key, value] : {std::pair{"ch", "2"}, {"cn", "1,2,3"}, {"et", "0,3,5"},
                                        {"da", "true"}, {"vv", "2"}, {"pw", "false"}, {"sr", "44100"},
                                        {"ss", "16"}, {"tp", "UDP"}, {"txtvers", "1"}, {"sf", "0x4"},
                                        {"vn", "65537"}, {"md", "0,1,2"}})
            add(key, value);
    }
    return out;
}
} // namespace castora::airplay
