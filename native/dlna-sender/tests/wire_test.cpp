#include "wire.h"
#include "net.h"
#include <catch2/catch_test_macros.hpp>
using namespace dlna_sender;
using namespace media_sender;
TEST_CASE("DIDL survives nested SOAP escaping and preserves Unicode titles") {
    MediaItem item; item.id = 7; item.title = "旅行 & <夜景> 🎬"; item.mime = "video/mp4"; item.bytes = 5000000000ULL;
    auto metadata = didl(item, "http://127.0.0.1/media/token.mp4");
    auto envelope = parseXml("<args><CurrentURIMetaData>" + escapeXml(metadata) + "</CurrentURIMetaData></args>");
    auto document = parseXml(envelope.value("CurrentURIMetaData"));
    REQUIRE(document.child("item")->value("title") == item.title);
    REQUIRE(document.child("item")->value("class") == "object.item.videoItem");
}
TEST_CASE("XML parser rejects external entities and malformed documents") {
    REQUIRE_THROWS(parseXml("<!DOCTYPE x [<!ENTITY a SYSTEM 'file:///C:/private'>]><x>&a;</x>"));
    REQUIRE_THROWS(parseXml("<a><b></a>"));
    REQUIRE_THROWS(parseXml("<a/><b/>"));
    REQUIRE(parseXml("<s:Envelope xmlns:s='test'><s:Body><r>中文</r></s:Body></s:Envelope>").child("Body")->value("r") == "中文");
}
TEST_CASE("Device service URLs resolve relative paths without changing origin implicitly") {
    REQUIRE(net::resolveUrl("http://192.168.1.2:123/nested/device.xml", "../av/control") == "http://192.168.1.2:123/av/control");
    REQUIRE(net::resolveUrl("http://192.168.1.2:123/nested/", "control") == "http://192.168.1.2:123/nested/control");
    REQUIRE_THROWS(net::parseUrl("http://127.0.0.1:70000/path"));
    REQUIRE_THROWS(net::parseUrl("http://user@127.0.0.1/path"));
    REQUIRE_THROWS(net::parseUrl("http://127.0.0.1/path\r\nHost: other"));
}
TEST_CASE("Transport time mapping rejects unavailable or malformed positions") {
    REQUIRE(timeValue("12:34:56.123") == 45296000);
    REQUIRE(timeText(45296000) == "12:34:56");
    REQUIRE(timeValue("NOT_IMPLEMENTED") == -1); REQUIRE(timeValue("00:99:00") == -1);
    REQUIRE(timeValue("0:00:01junk") == -1);
}
