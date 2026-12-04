#include "protocol.hpp"
#include <cstdlib>
#include <iostream>
using namespace castora::dlna;
static void check(bool ok, const char *why) {
    if (!ok) {
        std::cerr << why << '\n';
        std::exit(1);
    }
}
int main() {
    Http h;
    check(parse_http("POST / HTTP/1.1\r\nContent-Length: 2\r\n\r\nx", h) == 0, "partial body");
    check(parse_http("POST / HTTP/1.1\r\nContent-Length: 999999\r\n\r\n", h) == 413, "bounded body");
    check(parse_http("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", h) == 400, "ambiguous headers");
    check(parse_http(std::string(9000, 'a'), h) == 431, "bounded headers");
    Renderer r("A&B", "abc");
    check(device_xml(r.name, r.uuid).find("A&amp;B") != std::string::npos, "escaped device name");
    Playback state;
    int loads = 0;
    Command seen{Action::Stop};
    Backend b{[&](const Command &c) {
                  seen = c;
                  if (c.action == Action::Load) {
                      ++loads;
                      state.state = State::Stopped;
                  }
                  if (c.action == Action::Stop)
                      state.state = State::Empty;
                  return 0;
              },
              [&] { return state; }};
    auto invoke = [&](std::string name, std::string args, std::string peer = "lan-a") {
        auto service = type(Service::Transport);
        auto body = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:" + name +
                    " xmlns:u=\"" + service + "\"><InstanceID>0</InstanceID>" + args + "</u:" + name +
                    "></s:Body></s:Envelope>";
        return r.control({"POST", "/AVTransport/control", body, {{"soapaction", service + "#" + name}}}, peer,
                         b);
    };
    check(invoke("Stop", "").code == 200, "idle stop");
    std::string meta = "<DIDL-Lite><item><title>First &amp; last</title><res "
                       "protocolInfo=\"http-get:*:image/jpeg:*\">cover</res><res "
                       "protocolInfo=\"http-get:*:audio/mpeg:*\">http://media/track</res></item></DIDL-Lite>";
    auto args =
        "<CurrentURI>http://media/track</CurrentURI><CurrentURIMetaData>" + xml(meta) + "</CurrentURIMetaData>";
    check(invoke("SetAVTransportURI", args).code == 200 && seen.mime == "audio/mpeg" &&
              seen.title == "First & last",
          "matched DIDL resource");
    check(invoke("SetAVTransportURI", args).code == 200 && loads == 1, "duplicate preserves playback");
    check(invoke("Pause", "", "lan-b").body.find("705") != std::string::npos, "owner isolation");
    check(invoke("Seek", "<Unit>REL_TIME</Unit><Target>0:00:02</Target>").body.find("710") != std::string::npos,
          "seek capability");
    state.seekable = true;
    state.duration = 9000;
    check(invoke("Seek", "<Unit>REL_TIME</Unit><Target>0:00:02.5</Target>").code == 200 && seen.value == 2500,
          "fractional seek");
    check(invoke("Stop", "").code == 200 && invoke("Play", "<Speed>1</Speed>").code == 200 && loads == 2,
          "replay retained URI");
    state.state = State::Empty;
    r.refresh(state);
    check(invoke("Play", "<Speed>1</Speed>").code == 500, "local end clears source");
    check(invoke("SetAVTransportURI", "<CurrentURI>file:///a</CurrentURI>").code == 500,
          "non-network URI rejected");
    std::cout << "DLNA parser, ownership, capabilities and lifecycle passed\n";
}
