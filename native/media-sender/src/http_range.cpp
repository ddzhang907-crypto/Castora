#include "media_sender/http_range.h"
#include <algorithm>
#include <charconv>
namespace media_sender {
ByteRange byteRange(std::string_view value, uint64_t size) {
    ByteRange full{200, 0, size}, invalid{416, 0, 0};
    if (!value.starts_with("bytes=") || value.find(',') != value.npos) return full;
    value.remove_prefix(6);
    auto dash = value.find('-'); if (dash == value.npos) return invalid;
    auto number = [](std::string_view text, uint64_t &out) {
        auto r = std::from_chars(text.data(), text.data() + text.size(), out);
        return r.ec == std::errc{} && r.ptr == text.data() + text.size();
    };
    uint64_t first{}, last{};
    if (!dash) {
        if (!number(value.substr(1), last) || !last || !size) return invalid;
        auto length = std::min(last, size); return {206, size - length, length};
    }
    if (!number(value.substr(0, dash), first) || first >= size) return invalid;
    if (dash + 1 == value.size()) return {206, first, size - first};
    if (!number(value.substr(dash + 1), last) || last < first) return invalid;
    return {206, first, std::min(last, size - 1) - first + 1};
}
}
