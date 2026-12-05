#pragma once
#include "dlna_sender/windows.h"
#include <map>
#include <set>

namespace dlna_sender {
struct Xml {
    std::string name, text;
    std::vector<Xml> children;
    const Xml *child(const std::string &) const;
    const Xml *find(const std::string &) const;
    std::string value(const std::string &) const;
};
Xml parseXml(const std::string &);
std::string escapeXml(const std::string &);
std::string didl(const media_sender::MediaItem &, const std::string &url);
std::string timeText(int64_t milliseconds);
int64_t timeValue(const std::string &);
struct Service {
    std::string type, controlUrl;
    std::set<std::string> actions;
};
struct Route : media_sender::RendererRoute {
    std::string localAddress, receiverAddress;
    Service transport, rendering, connection;
    std::vector<std::shared_ptr<const Route>> alternatives;
};
const Route &routeOf(const media_sender::Renderer &);
Xml action(const Route &, const Service &, const std::string &name,
           const std::map<std::string, std::string> &, media_sender::Cancellation);
} // namespace dlna_sender
