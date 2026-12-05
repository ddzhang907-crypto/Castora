#include "airplay.hpp"
#include <codecvt>
#include <locale>

namespace castora::airplay {
namespace {
void be(std::string &out, uint64_t n, int width) {
    for (int i = width - 1; i >= 0; i--)
        out += static_cast<char>(n >> (8 * i));
}
void marker(std::string &out, uint8_t type, size_t length) {
    if (length < 15) {
        out += static_cast<char>(type | length);
        return;
    }
    out += static_cast<char>(type | 15);
    out += static_cast<char>(0x11);
    be(out, length, 2);
}
std::string textObject(const std::string &text) {
    std::string out;
    if (text.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 ,:._-") ==
        std::string::npos) {
        marker(out, 0x50, text.size());
        out += text;
        return out;
    }
    std::wstring_convert<std::codecvt_utf8_utf16<char16_t>, char16_t> convert;
    std::u16string units;
    try {
        units = convert.from_bytes(text);
    } catch (const std::range_error &) {
        units = u"Castora";
    }
    marker(out, 0x60, units.size());
    for (char16_t unit : units)
        be(out, unit, 2);
    return out;
}
std::string number(uint32_t value) {
    std::string out(1, '\x12');
    be(out, value, 4);
    return out;
}
std::string dataObject(const Bytes &value) {
    std::string out;
    marker(out, 0x40, value.size());
    out.append(value.begin(), value.end());
    return out;
}
} // namespace
std::string info_plist(const Identity &id) {
    std::vector<std::pair<std::string, std::string>> fields{
        {"deviceID", textObject(id.device_id)}, {"name", textObject(id.name)},
        {"features", number(id.profile.features)}, {"manufacturer", textObject("Castora")},
        {"model", textObject(id.profile.model)}, {"protocolVersion", textObject("1.0")},
        {"sourceVersion", textObject(id.profile.source_version)}};
    if (id.profile.has_raop()) {
        fields.emplace_back("pi", textObject(id.pairing_id));
        fields.emplace_back("statusFlags", number(4));
        fields.emplace_back("vv", number(2));
        fields.emplace_back("txtAirPlay", dataObject(discovery_txt(id, Service::AirPlay)));
        fields.emplace_back("txtRAOP", dataObject(discovery_txt(id, Service::Raop)));
        Bytes key;
        for (size_t i = 0; i < id.public_key.size(); i += 2)
            key.push_back(static_cast<uint8_t>(std::stoul(id.public_key.substr(i, 2), nullptr, 16)));
        fields.emplace_back("pk", dataObject(key));
    }
    std::string dictionary;
    marker(dictionary, 0xd0, fields.size());
    for (size_t i = 0; i < fields.size() * 2; i++)
        dictionary += static_cast<char>(i + 1);
    std::vector<std::string> objects{dictionary};
    for (const auto &entry : fields)
        objects.push_back(textObject(entry.first));
    for (const auto &entry : fields)
        objects.push_back(entry.second);
    std::string out = "bplist00";
    std::vector<size_t> offsets;
    for (const auto &object : objects) {
        offsets.push_back(out.size());
        out += object;
    }
    size_t table = out.size();
    for (auto offset : offsets)
        be(out, offset, 2);
    out.append(6, '\0');
    out += '\2';
    out += '\1';
    be(out, objects.size(), 8);
    be(out, 0, 8);
    be(out, table, 8);
    return out;
}
} // namespace castora::airplay
