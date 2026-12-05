#include "plist.hpp"
#include <algorithm>
#include <cmath>
#include <codecvt>
#include <cstring>
#include <locale>

namespace castora::airplay::plist {
namespace {
constexpr size_t maxBytes = 2 * 1024 * 1024, maxObjects = 4096;
void check(bool valid) {
    if (!valid)
        throw Invalid();
}
size_t width(uint64_t n) { return n < 256 ? 1 : n < 65536 ? 2 : n <= UINT32_MAX ? 4 : 8; }
void put(std::string &s, uint64_t n, size_t w) {
    for (size_t i = w; i; --i)
        s.push_back(static_cast<char>(n >> (8 * (i - 1))));
}
void mark(std::string &s, unsigned tag, size_t count) {
    s.push_back(static_cast<char>(tag | std::min<size_t>(count, 15)));
    if (count >= 15) {
        s.push_back(0x12);
        put(s, count, 4);
    }
}
class Reader {
    const std::string &s;
    size_t table, refs, count, budget = maxBytes, visits = 0;
    std::vector<size_t> offsets;
    uint64_t read(size_t p, size_t n, size_t limit) const {
        check(n && n <= 8 && p <= limit && n <= limit - p);
        uint64_t v = 0;
        for (size_t i = 0; i < n; ++i)
            v = (v << 8) | static_cast<uint8_t>(s[p + i]);
        return v;
    }
    Value object(uint64_t index, size_t depth) {
        check(index < count && depth <= 24 && ++visits <= maxObjects);
        size_t p = offsets[static_cast<size_t>(index)];
        auto byte = read(p++, 1, table), type = byte >> 4, low = byte & 15;
        if (type == 0) {
            check(low == 0 || low == 8 || low == 9);
            Value v;
            if (low) {
                v.kind = Value::Boolean;
                v.integer = low & 1;
            }
            return v;
        }
        if (type == 1 || type == 8) {
            // Binary plists may pad unsigned 64-bit connection IDs to a positive 128-bit integer.
            if (type == 1 && low == 4) {
                check(read(p, 8, table) == 0);
                return Value::num(read(p + 8, 8, table));
            }
            check(type == 8 ? low < 8 : low <= 3);
            return Value::num(read(p, type == 8 ? low + 1 : 1u << low, table));
        }
        if (type == 2 || type == 3) {
            check((low == 2 && type == 2) || low == 3);
            auto bits = read(p, 1u << low, table);
            double d;
            if (low == 2) {
                uint32_t fbits = static_cast<uint32_t>(bits);
                float f;
                std::memcpy(&f, &fbits, 4);
                d = f;
            } else
                std::memcpy(&d, &bits, 8);
            check(std::isfinite(d));
            return Value::decimal(d);
        }
        uint64_t len = low;
        if (low == 15) {
            auto m = read(p++, 1, table);
            check(m >= 0x10 && m <= 0x13);
            size_t w = 1u << (m & 15);
            len = read(p, w, table);
            p += w;
        }
        check(len <= maxBytes && p <= table);
        if (type == 4 || type == 5 || type == 6 || type == 7) {
            size_t n = static_cast<size_t>(len) * (type == 6 ? 2 : 1);
            check(n <= table - p && n <= budget);
            budget -= n;
            if (type == 6) {
                std::u16string u;
                u.reserve(static_cast<size_t>(len));
                for (size_t i = 0; i < n; i += 2)
                    u.push_back(static_cast<char16_t>(read(p + i, 2, table)));
                try {
                    return Value::text(
                        std::wstring_convert<std::codecvt_utf8_utf16<char16_t>, char16_t>().to_bytes(u));
                } catch (const std::range_error &) {
                    throw Invalid();
                }
            }
            return type == 4 ? Value::data(s.substr(p, n)) : Value::text(s.substr(p, n));
        }
        check(type == 10 || type == 13);
        size_t n = static_cast<size_t>(len);
        check(n <= maxObjects && n * refs * (type == 13 ? 2 : 1) <= table - p);
        Value v;
        v.kind = type == 10 ? Value::Array : Value::Dict;
        for (size_t i = 0; i < n; i++) {
            auto child = object(read(p + i * refs, refs, table), depth + 1);
            if (type == 10)
                v.array.push_back(std::move(child));
            else {
                check(child.kind == Value::Text && child.bytes.size() <= 512);
                auto value = object(read(p + (n + i) * refs, refs, table), depth + 1);
                check(v.fields.emplace(std::move(child.bytes), std::move(value)).second);
            }
        }
        return v;
    }

  public:
    explicit Reader(const std::string &data) : s(data) {}
    Value parse() {
        check(s.size() >= 40 && s.size() <= maxBytes && s.compare(0, 8, "bplist00") == 0);
        const size_t t = s.size() - 32, w = static_cast<uint8_t>(s[t + 6]);
        refs = static_cast<uint8_t>(s[t + 7]);
        auto objects = read(t + 8, 8, s.size()), start = read(t + 16, 8, s.size()),
             offset = read(t + 24, 8, s.size());
        check(w >= 1 && w <= 8 && refs >= 1 && refs <= 8 && objects && objects <= maxObjects &&
              start < objects && offset >= 8 && offset <= t && objects * w <= t - offset);
        count = static_cast<size_t>(objects);
        table = static_cast<size_t>(offset);
        for (size_t i = 0; i < count; i++) {
            auto pos = read(table + i * w, w, t);
            check(pos >= 8 && pos < table);
            offsets.push_back(static_cast<size_t>(pos));
        }
        return object(start, 0);
    }
};
class Writer {
    std::vector<std::string> objects;
    size_t add(const Value &v) {
        check(objects.size() < maxObjects);
        size_t id = objects.size();
        objects.emplace_back();
        std::string s;
        switch (v.kind) {
        case Value::Null:
            s.push_back(0);
            break;
        case Value::Boolean:
            s.push_back(v.integer ? 9 : 8);
            break;
        case Value::Integer:
            s.push_back(0x13);
            put(s, v.integer, 8);
            break;
        case Value::Real: {
            uint64_t bits;
            std::memcpy(&bits, &v.real, 8);
            s.push_back(0x23);
            put(s, bits, 8);
            break;
        }
        case Value::Text:
            if (std::any_of(v.bytes.begin(), v.bytes.end(), [](unsigned char c) { return c >= 128; })) {
                auto u =
                    std::wstring_convert<std::codecvt_utf8_utf16<char16_t>, char16_t>().from_bytes(v.bytes);
                mark(s, 0x60, u.size());
                for (auto c : u)
                    put(s, c, 2);
                break;
            }
            [[fallthrough]];
        case Value::Data:
            mark(s, v.kind == Value::Text ? 0x50 : 0x40, v.bytes.size());
            s += v.bytes;
            break;
        case Value::Array:
            mark(s, 0xa0, v.array.size());
            for (const auto &child : v.array)
                put(s, add(child), 2);
            break;
        case Value::Dict:
            mark(s, 0xd0, v.fields.size());
            for (const auto &entry : v.fields)
                put(s, add(Value::text(entry.first)), 2);
            for (const auto &entry : v.fields)
                put(s, add(entry.second), 2);
            break;
        }
        objects[id] = std::move(s);
        return id;
    }

  public:
    std::string finish(const Value &root) {
        add(root);
        std::string out = "bplist00";
        std::vector<size_t> offsets;
        for (const auto &s : objects) {
            offsets.push_back(out.size());
            out += s;
        }
        size_t table = out.size(), w = width(table);
        for (auto pos : offsets)
            put(out, pos, w);
        out.append(6, 0);
        out.push_back(static_cast<char>(w));
        out.push_back(2);
        put(out, objects.size(), 8);
        put(out, 0, 8);
        put(out, table, 8);
        check(out.size() <= maxBytes);
        return out;
    }
};
} // namespace
Value decode(const std::string &bytes) { return Reader(bytes).parse(); }
std::string encode(const Value &root) { return Writer().finish(root); }
} // namespace castora::airplay::plist
