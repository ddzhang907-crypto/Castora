#include "xcast/protocol.h"
#include <catch2/catch_test_macros.hpp>
#include <fstream>

using namespace xcast;
TEST_CASE("discovery identity, UTF8 and strict datagram boundaries") {
    Announcement a{"receiver-id", "电视 / TV", "instance-1", 42, 45890, true};
    auto bytes = encodeAnnouncement(a);
    REQUIRE(read32(bytes, 0) == 0x58434401);
    auto decoded = decodeAnnouncement(bytes);
    REQUIRE(decoded);
    CHECK(decoded->name == a.name);
    CHECK(decoded->sequence == 42);
    CHECK(decoded->port == 45890);
    for (size_t n = 0; n < bytes.size(); ++n)
        CHECK_FALSE(decodeAnnouncement(std::span(bytes).first(n)));
    bytes.push_back(0);
    CHECK_FALSE(decodeAnnouncement(bytes));
    CHECK(discoveryQuery() == Bytes{0x58, 0x43, 0x44, 1, 1});
    CHECK(sameSubnet(0xc0a80102, 24, 0xc0a801fe));
    CHECK_FALSE(sameSubnet(0xc0a80102, 24, 0xc0a80201));
}
TEST_CASE("directory ignores retired generations and does not renew duplicate announcements") {
    DeviceDirectory d;
    Announcement a{"id", "TV", "first", 1, 1234, true};
    d.update(a, "192.168.1.2", "192.168.1.1", 0);
    d.update(a, "192.168.1.2", "192.168.1.1", 11000000);
    d.expire(12000000);
    CHECK(d.devices().empty());
    a.sequence = 2;
    d.update(a, "192.168.1.2", "192.168.1.1", 13000000);
    auto newer = a;
    newer.instance = "second";
    d.update(newer, "192.168.1.2", "192.168.1.1", 14000000);
    a.alive = false;
    a.sequence = 3;
    d.update(a, "192.168.1.2", "192.168.1.1", 15000000);
    REQUIRE(d.devices().size() == 1);
    newer.alive = false;
    newer.sequence = 3;
    d.update(newer, "192.168.1.2", "192.168.1.1", 16000000);
    CHECK(d.devices().empty());
    newer.alive = true;
    newer.sequence = 4;
    d.update(newer, "192.168.1.2", "192.168.1.1", 17000000);
    CHECK(d.devices().empty());
}
TEST_CASE("control reader preserves partial messages and accepts concatenated frames") {
    auto b = encodeControl({"HELLO", 1, {}, {{"name", "电脑"}}});
    ControlFramer parser;
    std::vector<Message> messages;
    for (auto byte : b) {
        auto next = parser.feed(std::span(&byte, 1));
        messages.insert(messages.end(), next.begin(), next.end());
    }
    REQUIRE(messages.size() == 1);
    CHECK(messages[0].body["name"] == "电脑");
    parser.eof();
    auto joined = b;
    joined.insert(joined.end(), b.begin(), b.end());
    CHECK(parser.feed(joined).size() == 2);
    ControlFramer incomplete;
    incomplete.feed(std::span(b).first(5));
    CHECK_THROWS(incomplete.eof());
    ControlFramer invalid;
    CHECK_THROWS(invalid.feed(Bytes{0, 1, 0, 1}));
    CHECK(ControlIdle{100}.state(30000099) == ControlHealth::Healthy);
    CHECK(ControlIdle{100}.state(30000100) == ControlHealth::Suspect);
    CHECK(ControlIdle{100}.state(60000100) == ControlHealth::Expired);
}
TEST_CASE("control rejects malformed UTF8, excessive depth and non-integral identifiers") {
    CHECK_FALSE(validUtf8(Bytes{0xc0, 0x80}));
    CHECK_FALSE(validUtf8(Bytes{0xed, 0xa0, 0x80}));
    CHECK(validUtf8(Bytes{0xf0, 0x9f, 0x98, 0x80}));
    std::string s = R"({"v":1,"type":"PING","id":1.5,"body":{}})";
    CHECK_THROWS(decodeControl({reinterpret_cast<const uint8_t*>(s.data()), s.size()}));
    s = std::string(17, '[') + "0" + std::string(17, ']');
    CHECK_THROWS(decodeControl({reinterpret_cast<const uint8_t*>(s.data()), s.size()}));
}
TEST_CASE("exact video negotiation keeps aspect, level and bandwidth intersection") {
    Capabilities a{videoCandidates(2560, 1440), true, true};
    auto roundtrip = parseCapabilities(capabilitiesJson(a));
    CHECK(roundtrip.video.size() < a.video.size());
    for (const auto& mode : roundtrip.video) {
        CHECK(mode.width <= 1920); CHECK(mode.height <= 1080); CHECK(mode.maximum <= 16000000);
    }
    CHECK(parseCapabilities(capabilitiesJson(a, false, true), true).video == a.video);
    auto ladder = selectLadder(a, roundtrip, 2560, 1440);
    REQUIRE(ladder.size() == 4);
    CHECK(ladder.back().mode.height == 720);
    CHECK(ladder.front().mode.width == 1920);
    CHECK(ladder.front().mode.fps == 60);
    CHECK(ladder.front().bitrate == 8000000);
    CHECK(ladder.back().mode.fps == 30);
    auto legacy = parseCapabilities(capabilitiesJson(a, true));
    for (auto& m : legacy.video) {
        CHECK(m.fps == 30);
        CHECK(m.level == 31);
        CHECK(m.maximum <= 6000000);
    }
    CHECK(avcLevel(1920, 1080, 60) == 42);
    CHECK(avcLevel(1280, 720, 30) == 31);
}
TEST_CASE("UHD and QHD ladder preserves stable IDs rates source bounds and legacy capabilities") {
    for (bool hevc : {false, true}) {
        Capabilities caps{videoCandidates(3840, 2160), true, true};
        if (hevc) for (auto& m : caps.video) {
            m.mime = "video/hevc"; m.profile = 1; m.level = hevcLevel(m.width, m.height, m.fps);
        }
        auto ladder = selectLadder(caps, caps, 3840, 2160);
        REQUIRE(ladder.size() == 8);
        const int ids[]{4,5,6,7,0,1,2,3};
        const int avcRates[]{32000000,20000000,14000000,8000000,8000000,5000000,4000000,2500000};
        const int hevcRates[]{20000000,12000000,10000000,6000000,8000000,5000000,4000000,2500000};
        for (size_t i = 0; i < ladder.size(); ++i) {
            CHECK(ladder[i].tier == ids[i]);
            CHECK(ladder[i].bitrate == (hevc ? hevcRates[i] : avcRates[i]));
        }
        CHECK(parseCapabilities(capabilitiesJson(caps, false, true), true).video == caps.video);
        for (auto& m : parseCapabilities(capabilitiesJson(caps)).video) {
            CHECK(m.mime == "video/avc"); CHECK(m.width <= 1920); CHECK(m.height <= 1080);
        }
    }
    for (auto [w, h] : {std::pair{2560,1440}, std::pair{1440,2560}}) {
        Capabilities caps{videoCandidates(w, h), true, true};
        auto ladder = selectLadder(caps, caps, w, h);
        REQUIRE(ladder.size() == 6);
        CHECK(ladder.front().tier == 6);
        CHECK(ladder.front().bitrate == 14000000);
        for (auto& s : ladder) { CHECK(s.mode.width <= w); CHECK(s.mode.height <= h); }
    }
}
TEST_CASE("HEVC Main UHD parameters and RFC7798 packets match shared Kotlin vectors") {
    std::ifstream input(std::string(XCAST_TEST_DATA)+"/hevc-main-4k60.json");
    Json j=Json::parse(input);
    AvcFormat f{unbase64(j.at("sps")),unbase64(j.at("pps")),unbase64(j.at("vps"))};
    VideoMode mode{"hardware",3840,2160,60,500000,40000000,1,153,"video/hevc"};
    CHECK_NOTHROW(validateVideo(f,mode));
    auto invalid=mode; invalid.width=1920;
    CHECK_THROWS(validateVideo(f,invalid));
    Capabilities caps{{mode},false,false};
    CHECK(parseCapabilities(capabilitiesJson(caps)).video.empty());
    CHECK(parseCapabilities(capabilitiesJson(caps,false,true),true).video==caps.video);
    CHECK_THROWS(parseCapabilities(capabilitiesJson(caps,false,true)));
    Bytes au;
    for (const auto& nal : {f.vps,f.sps,f.pps,unbase64(j.at("irap"))}) {
        au.insert(au.end(),{0,0,0,1}); au.insert(au.end(),nal.begin(),nal.end());
    }
    auto packets=VideoPacketizer(7,65534,1200,true).packetize(au,0xfffffff0);
    REQUIRE(packets.size()==j.at("rtp").size());
    for (size_t i=0;i<packets.size();++i) CHECK(base64(packets[i].bytes)==j["rtp"][i].get<std::string>());
}
TEST_CASE("AVC FU-A fragmentation preserves sample, marker and wrapped sequence") {
    Bytes au{0, 0, 0, 1, 0x65};
    for (int i = 0; i < 5000; ++i)
        au.push_back(uint8_t(i));
    VideoPacketizer packetizer(7, 65535);
    auto packets = packetizer.packetize(au, 0xfffffff0);
    REQUIRE(packets.size() == 5);
    CHECK(packets.front().sequence == 65535);
    CHECK(packets[1].sequence == 0);
    Bytes reconstructed{uint8_t((packets[0].bytes[12] & 0xe0) | (packets[0].bytes[13] & 31))};
    for (size_t i = 0; i < packets.size(); ++i) {
        auto& p = packets[i];
        CHECK(p.bytes.size() <= 1200);
        CHECK(bool(p.bytes[1] & 0x80) == (i + 1 == packets.size()));
        reconstructed.insert(reconstructed.end(), p.bytes.begin() + 14, p.bytes.end());
    }
    CHECK(reconstructed == Bytes(au.begin() + 4, au.end()));
    CHECK(unwrap(0, 65535, 16) == 65536);
    CHECK(unwrap(0, 0xffffffffLL, 32) == 0x100000000LL);
}
TEST_CASE("AAC hbr and Opus retain their distinct RTP payload layouts") {
    Bytes au{1, 2, 3, 4};
    auto a = audioPacket(au, false, 7, 2, 3);
    CHECK(a.bytes.size() == 20);
    CHECK((a.bytes[1] & 127) == 97);
    CHECK(read16(a.bytes, 12) == 16);
    CHECK(read16(a.bytes, 14) == 32);
    auto o = audioPacket(au, true, 7, 2, 3);
    CHECK(o.bytes.size() == 16);
    CHECK((o.bytes[1] & 127) == 98);
    CHECK(opusHeader().size() == 19);
    CHECK(unbase64(base64(au)) == au);
}
TEST_CASE("RTCP compound is atomic and requires CNAME") {
    auto bytes = senderReport(7, 0x1122334455667788ULL, 123, 4, 100, "test");
    auto parsed = parseFeedback(bytes);
    REQUIRE(parsed);
    CHECK(parsed->sender == 7);
    bytes.push_back(0);
    CHECK_FALSE(parseFeedback(bytes));
    auto missing = senderReport(7, 0, 0, 0, 0, "test");
    missing.resize(28);
    CHECK_FALSE(parseFeedback(missing));
}
TEST_CASE("encoder SPS validates dimensions and rejects truncated syntax") {
    AvcFormat f{unbase64("Z0IEKtlAbAIn5f/AAEAAUIAAASAAAAMAIAAADxHhEIyw"), unbase64("aM48gA==")};
    VideoMode mode{"AMD", 1728, 1080, 60, 500000, 16000000, 66, 42};
    CHECK_NOTHROW(validateAvc(f, mode));
    mode.width = 1920;
    CHECK_THROWS(validateAvc(f, mode));
    mode.width = 1728;
    f.sps.resize(4);
    CHECK_THROWS(validateAvc(f, mode));
}
