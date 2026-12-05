#include "wire.h"
#include "net.h"
#include <objbase.h>
#include <xmllite.h>
#include <shlwapi.h>
#include <wrl/client.h>
#include <algorithm>
#include <charconv>
#include <cstdio>

namespace dlna_sender {
using namespace media_sender;
const Xml *Xml::child(const std::string &key) const { for (auto &n : children) if (n.name == key) return &n; return nullptr; }
const Xml *Xml::find(const std::string &key) const {
    if (name == key) return this;
    for (auto &n : children) if (auto found = n.find(key)) return found;
    return nullptr;
}
std::string Xml::value(const std::string &key) const { auto n = child(key); return n ? net::trim(n->text) : ""; }
Xml parseXml(const std::string &text) {
    if (text.size() > 1024 * 1024 || text.find('\0') != text.npos) throw Error(ErrorCode::Receiver, "Invalid XML size or encoding");
    using Microsoft::WRL::ComPtr;
    ComPtr<IStream> input; input.Attach(SHCreateMemStream(reinterpret_cast<const BYTE *>(text.data()), UINT(text.size())));
    ComPtr<IXmlReader> reader;
    if (!input || FAILED(CreateXmlReader(__uuidof(IXmlReader), reinterpret_cast<void **>(reader.GetAddressOf()), nullptr)))
        throw Error(ErrorCode::Receiver, "Cannot create XML reader");
    reader->SetProperty(XmlReaderProperty_DtdProcessing, DtdProcessing_Prohibit);
    reader->SetProperty(XmlReaderProperty_MaxElementDepth, 32);
    if (FAILED(reader->SetInput(input.Get()))) throw Error(ErrorCode::Receiver, "Invalid XML input");
    Xml root; std::vector<Xml *> stack{&root}; XmlNodeType type{}; HRESULT result;
    while ((result = reader->Read(&type)) == S_OK) {
        if (type == XmlNodeType_Element) {
            const wchar_t *name{}; UINT length{}; reader->GetLocalName(&name, &length);
            if (stack.back()->children.size() >= 4096) throw Error(ErrorCode::Receiver, "XML element limit exceeded");
            stack.back()->children.push_back({net::utf8(std::wstring(name, length)), {}, {}});
            if (!reader->IsEmptyElement()) stack.push_back(&stack.back()->children.back());
        } else if (type == XmlNodeType_EndElement) {
            if (stack.size() < 2) throw Error(ErrorCode::Receiver, "Unbalanced XML"); stack.pop_back();
        } else if (type == XmlNodeType_Text || type == XmlNodeType_CDATA || type == XmlNodeType_Whitespace) {
            const wchar_t *value{}; UINT length{}; reader->GetValue(&value, &length);
            stack.back()->text += net::utf8(std::wstring(value, length));
        }
    }
    if (FAILED(result) || stack.size() != 1 || root.children.size() != 1) throw Error(ErrorCode::Receiver, "Malformed or prohibited XML");
    return std::move(root.children.front());
}
std::string escapeXml(const std::string &text) {
    std::string out;
    for (char c : text) switch (c) {
        case '&': out += "&amp;"; break; case '<': out += "&lt;"; break; case '>': out += "&gt;"; break;
        case '"': out += "&quot;"; break; case '\'': out += "&apos;"; break;
        default: if (static_cast<unsigned char>(c) < 32 && c != '\t' && c != '\n' && c != '\r')
                     throw Error(ErrorCode::File, "Invalid XML text");
                 out += c;
    }
    return out;
}
std::string didl(const MediaItem &item, const std::string &url) {
    return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
        "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"" + std::to_string(item.id) +
        "\" parentID=\"0\" restricted=\"1\"><dc:title>" + escapeXml(item.title) + "</dc:title><upnp:class>" +
        (item.kind == Kind::Image ? "object.item.imageItem.photo" : "object.item.videoItem") +
        "</upnp:class><res protocolInfo=\"http-get:*:" + escapeXml(item.mime) + ":*\" size=\"" + std::to_string(item.bytes) +
        "\">" + escapeXml(url) + "</res></item></DIDL-Lite>";
}
std::string timeText(int64_t milliseconds) {
    auto seconds = std::max<int64_t>(0, milliseconds / 1000);
    char text[64]{}; snprintf(text, sizeof(text), "%lld:%02lld:%02lld", seconds / 3600, seconds / 60 % 60, seconds % 60); return text;
}
int64_t timeValue(const std::string &value) {
    auto first = value.find(':'), second = value.find(':', first == value.npos ? 0 : first + 1);
    if (first == value.npos || second == value.npos) return -1;
    int64_t h{}, m{}, s{};
    auto parse = [](std::string_view v, int64_t &n) { auto r = std::from_chars(v.data(), v.data() + v.size(), n);
        return r.ec == std::errc{} && r.ptr == v.data() + v.size() && n >= 0; };
    std::string_view v(value); auto dot = value.find('.', second);
    if (!parse(v.substr(0, first), h) || !parse(v.substr(first + 1, second - first - 1), m) ||
        !parse(v.substr(second + 1, dot == value.npos ? value.npos : dot - second - 1), s) || h > 1000000 || m > 59 || s > 59) return -1;
    return (h * 3600 + m * 60 + s) * 1000;
}
const Route &routeOf(const Renderer &r) {
    auto route = dynamic_cast<const Route *>(r.route.get());
    if (!route) throw Error(ErrorCode::Receiver, "Invalid DLNA renderer route");
    return *route;
}
Xml action(const Route &route, const Service &service, const std::string &name,
           const std::map<std::string, std::string> &args, Cancellation c) {
    if (!service.actions.contains(name)) throw Error(ErrorCode::Unsupported, "Receiver does not support " + name);
    std::string xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
        "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:" + name + " xmlns:u=\"" + service.type + "\">";
    for (auto &[key, value] : args) xml += "<" + key + ">" + escapeXml(value) + "</" + key + ">";
    xml += "</u:" + name + "></s:Body></s:Envelope>";
    auto response = net::request(service.controlUrl, route.localAddress, "POST",
        {{"Content-Type", "text/xml; charset=\"utf-8\""}, {"SOAPAction", "\"" + service.type + "#" + name + "\""}}, xml, c);
    auto document = parseXml(response.body);
    if (auto fault = document.find("UPnPError")) throw Error(ErrorCode::Receiver, "DLNA " + fault->value("errorCode") + ": " + fault->value("errorDescription"));
    if (response.first.find(" 200 ") == std::string::npos) throw Error(ErrorCode::Receiver, "DLNA HTTP response: " + response.first);
    auto body = document.child("Body");
    auto result = body ? body->child(name + "Response") : nullptr;
    if (!result) throw Error(ErrorCode::Receiver, "Missing SOAP action response");
    return *result;
}
Renderer describe(const std::string &url, const std::string &local, Cancellation c) {
    auto origin = net::parseUrl(url);
    auto response = net::request(url, local, "GET", {}, "", c);
    if (response.first.find(" 200 ") == std::string::npos) throw Error(ErrorCode::Receiver, "Device description unavailable");
    auto document = parseXml(response.body); auto device = document.child("device");
    if (!device || device->value("deviceType").find(":device:MediaRenderer:") == std::string::npos)
        throw Error(ErrorCode::Unsupported, "Device is not a MediaRenderer");
    auto route = std::make_shared<Route>(); route->localAddress = local; route->receiverAddress = origin.host;
    auto base = document.value("URLBase"); if (base.empty()) base = url;
    if (net::parseUrl(base).host != origin.host) throw Error(ErrorCode::Receiver, "Device URLBase changes host");
    if (auto list = device->child("serviceList")) for (auto &node : list->children) {
        auto type = node.value("serviceType"); Service *service{};
        if (type.starts_with("urn:schemas-upnp-org:service:AVTransport:")) service = &route->transport;
        else if (type.starts_with("urn:schemas-upnp-org:service:RenderingControl:")) service = &route->rendering;
        else if (type.starts_with("urn:schemas-upnp-org:service:ConnectionManager:")) service = &route->connection;
        if (!service) continue;
        service->type = type; service->controlUrl = net::resolveUrl(base, node.value("controlURL"));
        auto scpd = net::resolveUrl(base, node.value("SCPDURL"));
        if (net::parseUrl(service->controlUrl).host != origin.host || net::parseUrl(scpd).host != origin.host)
            throw Error(ErrorCode::Receiver, "Service URL changes host");
        auto description = net::request(scpd, local, "GET", {}, "", c);
        if (description.first.find(" 200 ") == std::string::npos) throw Error(ErrorCode::Receiver, "Service description unavailable");
        auto xml = parseXml(description.body);
        if (auto actions = xml.child("actionList")) for (auto &a : actions->children) service->actions.insert(a.value("name"));
    }
    for (auto name : {"SetAVTransportURI", "Play", "Stop", "GetTransportInfo", "GetPositionInfo"})
        if (!route->transport.actions.contains(name)) throw Error(ErrorCode::Unsupported, "Renderer is missing required playback actions");
    auto id = device->value("UDN"), name = device->value("friendlyName");
    if (id.empty() || id.size() > 1024 || name.size() > 1024) throw Error(ErrorCode::Receiver, "Invalid renderer identity");
    return {id, name.empty() ? "DLNA renderer" : name, origin.host, route};
}
} // namespace dlna_sender
