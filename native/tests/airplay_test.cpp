#include "airplay.hpp"
#include <iostream>
#include <stdexcept>
using namespace castora::airplay;
static void expect(bool ok, const char *what) {
    if (!ok)
        throw std::runtime_error(what);
}
int main() {
    auto id = identity("Living.Room", "72bc81ae-07ae-4300-a1ce-779954c18bf6", "127.0.0.1", 7368);
    expect(id.name == "Living.Room" && id.device_id == "72:BC:81:AE:07:AE", "DNS label and local identity");
    auto ours = announcement(id, 120);
    expect(answer(ours, id, false).route == DnsRoute::Ignore, "self announcement");
    auto other = id;
    other.host = "different-host";
    other.port = 7369;
    expect(answer(announcement(other, 120), id, false).route == DnsRoute::Conflict, "conflicting unique SRV");
    expect(answer(announcement(other, 0), id, false).route == DnsRoute::Ignore, "goodbye ignored for conflict");
    expect(answer(probe(other), id, false).route == DnsRoute::Conflict, "conflict in proposed records");
    for (size_t size = 0; size < ours.size(); ++size) {
        auto partial = Bytes(ours.begin(), ours.begin() + size);
        expect(answer(partial, id, false).route == DnsRoute::Ignore, "truncated DNS answer");
    }
    Bytes query{0x12, 0x34, 0, 0,   0,   1,   0,   0, 0,   0,   0,   0,   8,   '_', 'a', 'i', 'r', 'p', 'l',
                'a',  'y',  4, '_', 't', 'c', 'p', 5, 'l', 'o', 'c', 'a', 'l', 0,   0,   12,  0,   1};
    expect(answer(query, id, false).route == DnsRoute::Multicast, "QM query");
    auto qu = query;
    qu[qu.size() - 2] = 0x80;
    expect(answer(qu, id, false).route == DnsRoute::Unicast, "QU query");
    query[7] = 4;
    query.insert(query.end(), ours.begin() + 12, ours.end());
    expect(answer(query, id, false).route == DnsRoute::Ignore, "known answers suppressed");
    Request req;
    size_t used;
    expect(read_request("POST /play HTTP/1.1\r\nContent-Length: 3\r\n\r\nab", req, used) == 0, "partial body");
    expect(read_request("POST /play HTTP/1.1\r\nContent-Length: 0\r\nContent-Length: 1\r\n\r\n", req, used) ==
               400,
           "duplicate length");
    expect(read_request("GET / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n", req, used) == 400,
           "ambiguous framing");
    std::string msg = "OPTIONS * RTSP/1.0\r\nCSeq: 2\r\n\r\n";
    expect(read_request(msg + msg, req, used) == 200 && used == msg.size() && req.version == "RTSP/1.0",
           "pipelined request boundary");
    req.body = "Content-Location: http://example.org/a\r\nStart-Position: NaN\r\n";
    expect(!selection(req), "fraction must be finite");
    req.body = "Content-Location: http://example.org/a\r\nStart-Position: 1.1\r\n";
    expect(!selection(req), "fraction bounds");
    req.body = "Content-Location: http://example.org/a\r\nContent-Location: http://example.org/b\r\n";
    expect(!selection(req), "duplicate source");
    std::cout << "DNS-SD identity, conflicts, known answers, bounds, framing and selection passed\n";
}
