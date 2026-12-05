#include "airplay.hpp"
#include "dacp.hpp"
#include <algorithm>
#include <set>

namespace castora::airplay {
namespace {
using Name = std::vector<std::string>;
const Name airplay{"_airplay", "_tcp", "local"}, raop{"_raop", "_tcp", "local"};
const Name enumeration{"_services", "_dns-sd", "_udp", "local"};
struct Record {
    Name owner;
    uint16_t type;
    Name target{};
    Service service = Service::AirPlay;
    uint32_t lifetime() const { return type == 12 || type == 16 ? 4500 : 120; }
};
uint16_t u16(const Bytes &b, size_t at) { return uint16_t(b.at(at)) << 8 | b.at(at + 1); }
void put16(Bytes &b, unsigned v) {
    b.push_back(v >> 8);
    b.push_back(v);
}
void put32(Bytes &b, uint32_t v) {
    put16(b, v >> 16);
    put16(b, v);
}
using NameOffsets = std::map<Name, uint16_t>;
void name(Bytes &b, const Name &labels, NameOffsets *offsets = nullptr) {
    for (auto at = labels.begin(); at != labels.end(); ++at) {
        if (offsets && b.size() < 0x4000) {
            auto [entry, inserted] = offsets->emplace(Name(at, labels.end()), static_cast<uint16_t>(b.size()));
            if (!inserted) {
                put16(b, 0xc000 | entry->second);
                return;
            }
        }
        const auto &l = *at;
        b.push_back(static_cast<uint8_t>(l.size()));
        b.insert(b.end(), l.begin(), l.end());
    }
    b.push_back(0);
}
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
void record(Bytes &b, const Identity &d, const Record &rec, uint32_t ttl_limit, bool flush, NameOffsets *offsets) {
    name(b, rec.owner, offsets);
    put16(b, rec.type);
    put16(b, rec.type == 12 || !flush ? 1 : 0x8001);
    put32(b, std::min(ttl_limit, rec.lifetime()));
    const auto length_at = b.size();
    put16(b, 0);
    switch (rec.type) {
    case 12:
        name(b, rec.target, offsets);
        break;
    case 33:
        put16(b, 0);
        put16(b, 0);
        put16(b, d.port);
        name(b, rec.target); // Also valid for legacy DNS clients that require an uncompressed SRV target.
        break;
    case 16: {
        auto txt = discovery_txt(d, rec.service);
        b.insert(b.end(), txt.begin(), txt.end());
        break;
    }
    case 1:
        b.insert(b.end(), d.address.begin(), d.address.end());
        break;
    }
    const auto length = b.size() - length_at - 2;
    b[length_at] = static_cast<uint8_t>(length >> 8);
    b[length_at + 1] = static_cast<uint8_t>(length);
}
std::vector<Record> records(const Identity &d, bool include_enumeration = false) {
    const Name host{d.host, "local"};
    std::vector<Record> all;
    for (auto service : {Service::AirPlay, Service::Raop}) {
        if (service == Service::Raop && !d.profile.has_raop())
            continue;
        const auto &type = service == Service::AirPlay ? airplay : raop;
        auto instance = type;
        instance.insert(instance.begin(), service == Service::AirPlay ? d.name : d.raop_name);
        all.push_back({type, 12, instance});
        all.push_back({instance, 33, host});
        all.push_back({instance, 16, {}, service});
        if (include_enumeration)
            all.push_back({enumeration, 12, type});
    }
    all.push_back({host, 1});
    return all;
}
Bytes packet(const Identity &d, const std::vector<Record> &rr, uint32_t ttl, size_t additional = 0,
             unsigned id = 0, const Bytes &questions = {}, unsigned count = 0) {
    Bytes b;
    put16(b, id);
    put16(b, 0x8400);
    put16(b, count);
    put16(b, rr.size() - additional);
    put16(b, 0);
    put16(b, additional);
    b.insert(b.end(), questions.begin(), questions.end());
    NameOffsets offsets;
    for (const auto &r : rr)
        record(b, d, r, ttl, count == 0, &offsets);
    return b;
}
} // namespace
Bytes announcement(const Identity &d, bool goodbye) { return packet(d, records(d), goodbye ? 0 : 4500); }
Bytes dacp_query(const std::string &id) {
    Bytes b{0,0,0,0,0,1,0,0,0,0,0,0};
    name(b, {"iTunes_Ctrl_" + id, "_dacp", "_tcp", "local"});
    put16(b, 33);
    put16(b, 1);
    return b;
}
std::optional<std::pair<uint16_t,uint32_t>> dacp_srv(const Bytes &b, const std::string &id) {
    if (b.size() < 12 || b.size() > 9000 || (u16(b,2) & 0xf80f) != 0x8000)
        return {};
    const auto questions=u16(b,4);
    const unsigned records=u16(b,6)+u16(b,8)+u16(b,10);
    if (questions>32 || records>96) return {};
    size_t p=12;
    for (unsigned i=0;i<questions;i++) {
        Name q;
        if (!readname(b,p,q) || p+4>b.size()) return {};
        p+=4;
    }
    std::optional<std::pair<uint16_t,uint32_t>> found;
    const Name instance{"iTunes_Ctrl_" + id, "_dacp", "_tcp", "local"};
    for (unsigned i=0;i<records;i++) {
        Name owner;
        if (!readname(b,p,owner) || p+10>b.size()) return {};
        auto type=u16(b,p), cl=u16(b,p+2), len=u16(b,p+8);
        uint32_t ttl=uint32_t(u16(b,p+4))<<16 | u16(b,p+6);
        p+=10;
        if (p+len>b.size()) return {};
        if (type==33 && (cl&0x7fff)==1 && equal(owner,instance)) {
            if (len<7 || found || u16(b,p+4)<1024) return {};
            size_t end=p+6;
            Name host;
            if (!readname(b,end,host) || host.empty() || end!=p+len) return {};
            found=std::make_pair(u16(b,p+4),ttl);
        }
        p+=len;
    }
    return p==b.size()?found:std::nullopt;
}
Bytes probe(const Identity &d) {
    const auto all = records(d);
    std::set<Name> owners;
    unsigned unique = 0;
    for (const auto &r : all) {
        if (r.type != 12) {
            owners.insert(r.owner);
            ++unique;
        }
    }
    Bytes b;
    for (unsigned word : {0u, 0u, static_cast<unsigned>(owners.size()), 0u, unique, 0u})
        put16(b, word);
    for (const auto &owner : owners) {
        name(b, owner);
        put16(b, 255);
        put16(b, 1);
    }
    for (const auto &r : all) {
        if (r.type != 12) {
            record(b, d, r, r.lifetime(), false, nullptr);
        }
    }
    return b;
}
DnsReply answer(const Bytes &b, const Identity &d, bool legacy) {
    if (b.size() < 12 || b.size() > 9000 || (u16(b, 2) & 0x7800))
        return {};
    bool response = (u16(b, 2) & 0x8000) != 0, multicast_question = false;
    unsigned questions = u16(b, 4), answers = u16(b, 6), authority = u16(b, 8), additional = u16(b, 10);
    if (questions > 32 || answers + authority + additional > 96)
        return {};
    const auto all = records(d, true);
    std::set<unsigned> requested, suppressed;
    Bytes echo;
    size_t p = 12;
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
            if (equal(n, all[k].owner) && (t == all[k].type || t == 255)) {
                requested.insert(k);
                if (!(cl & 0x8000))
                    multicast_question = true;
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
            if (equal(n, all[k].owner) && t == all[k].type) {
                bool same = false;
                if (t == 1)
                    same = len == 4 && std::equal(d.address.begin(), d.address.end(), b.begin() + p);
                else if (t == 33) {
                    size_t q = p + 6;
                    Name target;
                    same = len >= 7 && u16(b, p + 4) == d.port && readname(b, q, target) && q == p + len &&
                           equal(target, all[k].target);
                } else if (t == 12) {
                    size_t q = p;
                    Name target;
                    same = readname(b, q, target) && q == p + len && equal(target, all[k].target);
                } else if (t == 16) {
                    auto txt = discovery_txt(d, all[k].service);
                    same = txt.size() == len && std::equal(txt.begin(), txt.end(), b.begin() + p);
                }
                if (ttl &&
                    ((response && (t == 1 || t == 33)) ||
                     (!response && i >= answers && i < answers + authority && (t == 1 || t == 33))) &&
                    !same)
                    return {DnsRoute::Conflict, {}};
                if (!legacy && i < answers && same && ttl >= all[k].lifetime() / 2)
                    suppressed.insert(k);
            }
        p += len;
    }
    if (response || p != b.size())
        return {};
    std::vector<Record> rr;
    std::set<unsigned> related;
    for (auto k : requested) {
        if (suppressed.count(k))
            continue;
        const auto &direct = all[k];
        rr.push_back(direct);
        if (direct.type == 33 || (direct.type == 12 && direct.owner != enumeration)) {
            for (unsigned j = 0; j < all.size(); ++j)
                if (all[j].type == 1 || all[j].owner == direct.target)
                    related.insert(j);
        }
    }
    if (rr.empty())
        return {};
    const auto direct_count = rr.size();
    for (auto k : related)
        if (!requested.count(k) && !suppressed.count(k))
            rr.push_back(all[k]);
    return {legacy || !multicast_question ? DnsRoute::Unicast : DnsRoute::Multicast,
            packet(d, rr, legacy ? 10 : 4500, rr.size() - direct_count, legacy ? u16(b, 0) : 0,
                   echo, legacy ? questions : 0)};
}
} // namespace castora::airplay
