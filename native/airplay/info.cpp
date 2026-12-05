#include "airplay.hpp"
#include "plist.hpp"

namespace castora::airplay {
namespace {
using V = plist::Value;

V txt(const Identity &id, Service service) {
    auto bytes = discovery_txt(id, service);
    return V::data({bytes.begin(), bytes.end()});
}

// The receiver requests a logical H.264 viewport, independent of panel size and rotation.
V mirrorDisplay(const Identity &id) {
    constexpr unsigned width = 1280, height = 720, fps = 30;
    return V::dict({{"uuid", V::text(id.pairing_id)}, {"features", V::num(14)},
                    {"width", V::num(width)}, {"height", V::num(height)},
                    {"widthPixels", V::num(width)}, {"heightPixels", V::num(height)},
                    {"widthPhysical", V::num(0)}, {"heightPhysical", V::num(0)},
                    {"refreshRate", V::decimal(1.0 / fps)}, {"maxFPS", V::num(fps)},
                    {"overscanned", V::flag(false)}, {"rotation", V::flag(false)}});
}
} // namespace

std::string info_plist(const Identity &id) {
    auto info = V::dict({{"deviceID", V::text(id.device_id)}, {"name", V::text(id.name)},
                         {"features", V::num(id.profile.features)}, {"manufacturer", V::text("Castora")},
                         {"model", V::text(id.profile.model)}, {"protocolVersion", V::text("1.0")},
                         {"sourceVersion", V::text(id.profile.source_version)}});
    if (id.profile.has_raop()) {
        auto &fields = info.fields;
        fields["pi"] = V::text(id.pairing_id);
        fields["macAddress"] = V::text(id.device_id);
        fields["statusFlags"] = V::num(4);
        fields["vv"] = V::num(2);
        fields["txtAirPlay"] = txt(id, Service::AirPlay);
        fields["txtRAOP"] = txt(id, Service::Raop);
        std::string key;
        for (size_t i = 0; i < id.public_key.size(); i += 2)
            key.push_back(static_cast<char>(std::stoul(id.public_key.substr(i, 2), nullptr, 16)));
        fields["pk"] = V::data(std::move(key));
        fields["displays"] = V::list({mirrorDisplay(id)});
        // 44.1/48 kHz playback in Tracks and LiveDecoder. No microphone/uplink.
        constexpr unsigned pcm16 = (3u << 10) | (3u << 14);
        constexpr unsigned alac16 = (1u << 18) | (1u << 20);
        constexpr unsigned aacStereo = 15u << 22;
        std::vector<V> formats, latencies;
        for (auto type : {100u, 101u}) {
            formats.push_back(V::dict({{"type", V::num(type)}, {"audioInputFormats", V::num(0)},
                                       {"audioOutputFormats", V::num(pcm16 | alac16 | aacStereo)}}));
            latencies.push_back(V::dict({{"type", V::num(type)}, {"audioType", V::text("default")},
                                         {"inputLatencyMicros", V::num(0)}, {"outputLatencyMicros", V::num(0)}}));
        }
        fields["audioFormats"] = V::list(std::move(formats));
        fields["audioLatencies"] = V::list(std::move(latencies));
        fields["initialVolume"] = V::decimal(0); // Relative stream gain, in dB.
    }
    try {
        return plist::encode(info);
    } catch (const std::range_error &) {
        info.fields["name"] = V::text("Castora");
        return plist::encode(info);
    }
}
} // namespace castora::airplay
