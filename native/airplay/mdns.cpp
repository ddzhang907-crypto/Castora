#include "../net/socket.hpp"
#include "airplay.hpp"
#include <algorithm>
#include <cctype>
#include <set>
#include <stdexcept>

namespace castora::airplay {
namespace {
using Name = std::vector<std::string>;
const Name service{"_airplay", "_tcp", "local"}, enumeration{"_services", "_dns-sd", "_udp", "local"};
using Record = std::pair<Name, uint16_t>;
uint16_t u16(const Bytes &b, size_t at) { return uint16_t(b.at(at)) << 8 | b.at(at + 1); }
void put16(Bytes &b, unsigned v) {
    b.push_back(v >> 8);
    b.push_back(v);
}
void put32(Bytes &b, uint32_t v) {
    put16(b, v >> 16);
    put16(b, v);
}
void name(Bytes &b, const Name &labels) {
    for (const auto &l : labels) {
        b.push_back(static_cast<uint8_t>(l.size()));
        b.insert(b.end(), l.begin(), l.end());
    }
    b.push_back(0);
}
Name instance(const Identity &d) { return {d.name, service[0], service[1], service[2]}; }
Name host(const Identity &d) { return {d.host, "local"}; }
std::string fold(std::string s) {
    for (auto &c : s)
        if (c >= 'A' && c <= 'Z')
            c += 32;
    return s;
}
bool equal(const Name &a, const Name &b) {
    return a.size() == b.size() &&
           std::equal(a.begin(), a.end(), b.begin(), [](auto &x, auto &y) { return fold(x) == fold(y); });
}
bool readname(const Bytes &b, size_t &at, Name &out) {
    size_t p = at, bytes = 1;
    bool jumped = false;
    for (unsigned hops = 0; hops < 64 && p < b.size(); hops++) {
        auto n = b[p++];
        if (!n) {
            if (!jumped)
                at = p;
            return true;
        }
        if ((n & 0xc0) == 0xc0) {
            if (p >= b.size())
                return false;
            size_t to = ((n & 63) << 8) | b[p++];
            if (to >= p - 2)
                return false;
            if (!jumped)
                at = p;
            jumped = true;
            p = to;
            continue;
        }
        if (n > 63 || p + n > b.size() || (bytes += n + 1) > 255)
            return false;
        out.emplace_back(reinterpret_cast<const char *>(b.data() + p), n);
        p += n;
    }
    return false;
}
Bytes record(const Identity &d, const Record &rec, uint32_t ttl, bool flush = true) {
    Bytes data;
    const auto &n = rec.first;
    auto t = rec.second;
    if (t == 12)
        name(data, equal(n, enumeration) ? service : instance(d));
    else if (t == 33) {
        put16(data, 0);
        put16(data, 0);
        put16(data, d.port);
        name(data, host(d));
    } else if (t == 16) {
        for (const std::string &value : std::vector<std::string>{
                 "deviceid=" + d.device_id, "features=0x11", "model=Castora1,1", "srcvers=1.0", "pw=false"}) {
            data.push_back(static_cast<uint8_t>(value.size()));
            data.insert(data.end(), value.begin(), value.end());
        }
    } else if (t == 1)
        data.insert(data.end(), d.address.begin(), d.address.end());
    Bytes rr;
    name(rr, n);
    put16(rr, t);
    put16(rr, t == 12 || !flush ? 1 : 0x8001);
    put32(rr, ttl);
    put16(rr, data.size());
    rr.insert(rr.end(), data.begin(), data.end());
    return rr;
}
std::vector<Record> records(const Identity &d) {
    return {{service, 12}, {instance(d), 33}, {instance(d), 16}, {host(d), 1}};
}
Bytes packet(const Identity &d, const std::vector<Record> &rr, uint32_t ttl, unsigned id = 0,
             const Bytes &questions = {}, unsigned count = 0) {
    Bytes b;
    put16(b, id);
    put16(b, 0x8400);
    put16(b, count);
    put16(b, rr.size());
    put16(b, 0);
    put16(b, 0);
    b.insert(b.end(), questions.begin(), questions.end());
    for (const auto &r : rr) {
        auto bytes = record(d, r, ttl, count == 0);
        b.insert(b.end(), bytes.begin(), bytes.end());
    }
    return b;
}
} // namespace
Identity identity(std::string display, const std::string &uuid, const std::string &ip, int port) {
    std::string hex;
    for (char c : uuid)
        if (c != '-') {
            if (!std::isxdigit(static_cast<unsigned char>(c)))
                throw std::invalid_argument("Invalid identity");
            hex += c;
        }
    if (hex.size() != 32 || port <= 0 || port > 65535)
        throw std::invalid_argument("Invalid identity");
    display.erase(
        std::remove_if(display.begin(), display.end(), [](unsigned char c) { return c < 32 || c == 127; }),
        display.end());
    if (display.empty())
        display = "Castora";
    if (display.size() > 57) {
        size_t n = 57;
        while (n && (static_cast<unsigned char>(display[n]) & 0xc0) == 0x80)
            --n;
        display.resize(n);
    }
    std::string mac;
    for (int i = 0; i < 6; i++) {
        auto v = std::stoi(hex.substr(i * 2, 2), nullptr, 16);
        if (!i)
            v = (v & 0xfc) | 2;
        const char *digits = "0123456789ABCDEF";
        if (i)
            mac += ':';
        mac += digits[v >> 4];
        mac += digits[v & 15];
    }
    uint32_t addr = ntohl(net::address(ip, 0).sin_addr.s_addr);
    return {display,
            "castora-" + hex.substr(0, 12),
            mac,
            {uint8_t(addr >> 24), uint8_t(addr >> 16), uint8_t(addr >> 8), uint8_t(addr)},
            uint16_t(port)};
}
Bytes announcement(const Identity &d, uint32_t ttl) { return packet(d, records(d), ttl); }
Bytes probe(const Identity &d) {
    Bytes b;
    put16(b, 0);
    put16(b, 0);
    put16(b, 2);
    put16(b, 0);
    put16(b, 3);
    put16(b, 0);
    for (auto n : {instance(d), host(d)}) {
        name(b, n);
        put16(b, 255);
        put16(b, 1);
    }
    for (auto r : records(d))
        if (r.second != 12) {
            auto data = record(d, r, 120, false);
            b.insert(b.end(), data.begin(), data.end());
        }
    return b;
}
DnsReply answer(const Bytes &b, const Identity &d, bool legacy) {
    if (b.size() < 12 || b.size() > 9000 || (u16(b, 2) & 0x7800))
        return {};
    bool response = (u16(b, 2) & 0x8000) != 0, unicast = legacy;
    unsigned questions = u16(b, 4), answers = u16(b, 6), authority = u16(b, 8), additional = u16(b, 10);
    if (questions > 32 || answers + authority + additional > 96)
        return {};
    auto all = records(d);
    all.push_back({enumeration, 12});
    std::set<unsigned> requested, suppressed;
    Bytes echo;
    size_t p = 12;
    bool matched = false;
    for (unsigned i = 0; i < questions; i++) {
        Name n;
        if (!readname(b, p, n) || p + 4 > b.size())
            return {};
        auto t = u16(b, p), cl = u16(b, p + 2);
        p += 4;
        if (legacy) {
            name(echo, n);
            put16(echo, t);
            put16(echo, cl);
        }
        if ((cl & 0x7fff) != 1)
            continue;
        for (unsigned k = 0; k < all.size(); k++)
            if (equal(n, all[k].first) && (t == all[k].second || t == 255)) {
                matched = true;
                requested.insert(k);
                if (cl & 0x8000)
                    unicast = true;
                if (k == 0 || k == 1) {
                    requested.insert(1);
                    requested.insert(2);
                    requested.insert(3);
                }
            }
    }
    for (unsigned i = 0; i < answers + authority + additional; i++) {
        Name n;
        if (!readname(b, p, n) || p + 10 > b.size())
            return {};
        auto t = u16(b, p), cl = u16(b, p + 2);
        uint32_t ttl = uint32_t(u16(b, p + 4)) << 16 | u16(b, p + 6);
        unsigned len = u16(b, p + 8);
        p += 10;
        if (p + len > b.size())
            return {};
        for (unsigned k = 0; k < all.size() && (cl & 0x7fff) == 1; k++)
            if (equal(n, all[k].first) && t == all[k].second) {
                bool same = false;
                if (t == 1)
                    same = len == 4 && std::equal(d.address.begin(), d.address.end(), b.begin() + p);
                else if (t == 33) {
                    size_t q = p + 6;
                    Name target;
                    same = len >= 7 && u16(b, p + 4) == d.port && readname(b, q, target) && q == p + len &&
                           equal(target, host(d));
                } else if (t == 12) {
                    size_t q = p;
                    Name target;
                    same =
                        readname(b, q, target) && q == p + len && equal(target, k == 4 ? service : instance(d));
                } else if (t == 16) {
                    auto rr = record(d, all[k], ttl);
                    Bytes prefix;
                    name(prefix, n);
                    auto offset = prefix.size() + 10;
                    same = rr.size() == offset + len &&
                           std::equal(b.begin() + p, b.begin() + p + len, rr.begin() + offset);
                }
                if (ttl &&
                    ((response && (t == 1 || t == 33)) ||
                     (!response && i >= answers && i < answers + authority && (t == 1 || t == 33))) &&
                    !same)
                    return {DnsRoute::Conflict, {}};
                if (i < answers && same && ttl >= 60)
                    suppressed.insert(k);
            }
        p += len;
    }
    if (response || !matched || p != b.size())
        return {};
    std::vector<Record> rr;
    for (auto k : requested)
        if (!suppressed.count(k))
            rr.push_back(all[k]);
    if (rr.empty())
        return {};
    return {unicast ? DnsRoute::Unicast : DnsRoute::Multicast,
            packet(d, rr, legacy ? 10 : 120, legacy ? u16(b, 0) : 0, echo, legacy ? questions : 0)};
}
} // namespace castora::airplay
