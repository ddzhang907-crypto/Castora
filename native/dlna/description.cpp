#include "protocol.hpp"
#include <algorithm>
#include <cctype>
#include <set>
#include <sstream>

namespace castora::dlna {
namespace {
const char *label(Service s) {
    switch (s) {
    case Service::Transport:
        return "AVTransport";
    case Service::Rendering:
        return "RenderingControl";
    case Service::Connection:
        return "ConnectionManager";
    }
    return "";
}
struct ActionSpec {
    const char *name;
    const char *in;
    const char *out;
};
// Each argument names its related UPnP state variable after '=' when the two differ.
const std::vector<ActionSpec> &actions(Service service) {
    static const std::vector<ActionSpec> av = {
        {"SetAVTransportURI", "InstanceID CurrentURI=AVTransportURI CurrentURIMetaData=AVTransportURIMetaData",
         ""},
        {"Play", "InstanceID Speed=TransportPlaySpeed", ""},
        {"Pause", "InstanceID", ""},
        {"Stop", "InstanceID", ""},
        {"Seek", "InstanceID Unit=A_ARG_TYPE_SeekMode Target=A_ARG_TYPE_SeekTarget", ""},
        {"Next", "InstanceID", ""},
        {"Previous", "InstanceID", ""},
        {"GetTransportInfo", "InstanceID",
         "CurrentTransportState=TransportState CurrentTransportStatus=TransportStatus "
         "CurrentSpeed=TransportPlaySpeed"},
        {"GetPositionInfo", "InstanceID",
         "Track=CurrentTrack TrackDuration=CurrentTrackDuration TrackMetaData=CurrentTrackMetaData "
         "TrackURI=CurrentTrackURI RelTime=RelativeTimePosition AbsTime=AbsoluteTimePosition "
         "RelCount=RelativeCounterPosition AbsCount=AbsoluteCounterPosition"},
        {"GetMediaInfo", "InstanceID",
         "NrTracks=NumberOfTracks MediaDuration=CurrentMediaDuration CurrentURI=AVTransportURI "
         "CurrentURIMetaData=AVTransportURIMetaData NextURI=NextAVTransportURI "
         "NextURIMetaData=NextAVTransportURIMetaData PlayMedium=PlaybackStorageMedium "
         "RecordMedium=RecordStorageMedium WriteStatus=RecordMediumWriteStatus"},
        {"GetDeviceCapabilities", "InstanceID",
         "PlayMedia=PossiblePlaybackStorageMedia RecMedia=PossibleRecordStorageMedia "
         "RecQualityModes=PossibleRecordQualityModes"},
        {"GetTransportSettings", "InstanceID",
         "PlayMode=CurrentPlayMode RecQualityMode=CurrentRecordQualityMode"},
        {"GetCurrentTransportActions", "InstanceID", "Actions=CurrentTransportActions"}};
    static const std::vector<ActionSpec> rc = {
        {"ListPresets", "InstanceID", "CurrentPresetNameList=PresetNameList"},
        {"SelectPreset", "InstanceID PresetName=A_ARG_TYPE_PresetName", ""},
        {"GetVolume", "InstanceID Channel", "CurrentVolume=Volume"},
        {"SetVolume", "InstanceID Channel DesiredVolume=Volume", ""},
        {"GetMute", "InstanceID Channel", "CurrentMute=Mute"},
        {"SetMute", "InstanceID Channel DesiredMute=Mute", ""}};
    static const std::vector<ActionSpec> cm = {
        {"GetProtocolInfo", "", "Source=SourceProtocolInfo Sink=SinkProtocolInfo"},
        {"GetCurrentConnectionIDs", "", "ConnectionIDs=CurrentConnectionIDs"},
        {"GetCurrentConnectionInfo", "ConnectionID=A_ARG_TYPE_ConnectionID",
         "RcsID=A_ARG_TYPE_RcsID AVTransportID=A_ARG_TYPE_AVTransportID ProtocolInfo=A_ARG_TYPE_ProtocolInfo "
         "PeerConnectionManager=A_ARG_TYPE_ConnectionManager PeerConnectionID=A_ARG_TYPE_ConnectionID "
         "Direction=A_ARG_TYPE_Direction Status=A_ARG_TYPE_ConnectionStatus"}};
    return service == Service::Transport ? av : service == Service::Rendering ? rc : cm;
}
std::string datatype(const std::string &v) {
    if (v == "A_ARG_TYPE_InstanceID" || v == "NumberOfTracks" || v == "CurrentTrack")
        return "ui4";
    if (v == "Volume")
        return "ui2";
    if (v == "Mute")
        return "boolean";
    if (v.find("CounterPosition") != v.npos || v == "A_ARG_TYPE_ConnectionID" ||
        v == "A_ARG_TYPE_AVTransportID" || v == "A_ARG_TYPE_RcsID")
        return "i4";
    if (v.size() >= 3 && v.substr(v.size() - 3) == "URI")
        return "uri";
    return "string";
}
std::string allowed(const std::string &v) {
    static const Fields values = {
        {"A_ARG_TYPE_Channel", "Master"},
        {"A_ARG_TYPE_PresetName", "FactoryDefaults"},
        {"A_ARG_TYPE_Direction", "Input Output"},
        {"A_ARG_TYPE_ConnectionStatus",
         "OK ContentFormatMismatch InsufficientBandwidth UnreliableChannel Unknown"},
        {"A_ARG_TYPE_SeekMode", "REL_TIME ABS_TIME"},
        {"TransportPlaySpeed", "1"},
        {"TransportStatus", "OK ERROR_OCCURRED"},
        {"TransportState", "STOPPED PLAYING TRANSITIONING PAUSED_PLAYBACK NO_MEDIA_PRESENT"},
        {"CurrentPlayMode", "NORMAL"},
        {"PlaybackStorageMedium", "NETWORK NONE"},
        {"RecordStorageMedium", "NOT_IMPLEMENTED"},
        {"RecordMediumWriteStatus", "NOT_IMPLEMENTED"}};
    if (v == "Volume")
        return "<allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></"
               "allowedValueRange>";
    auto it = values.find(v);
    if (it == values.end())
        return {};
    std::istringstream words(it->second);
    std::string result = "<allowedValueList>", word;
    while (words >> word)
        result += "<allowedValue>" + word + "</allowedValue>";
    return result + "</allowedValueList>";
}
} // namespace
std::string lower(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    return s;
}
std::string xml(const std::string &s) {
    std::string o;
    for (unsigned char c : s) {
        switch (c) {
        case '&':
            o += "&amp;";
            break;
        case '<':
            o += "&lt;";
            break;
        case '>':
            o += "&gt;";
            break;
        case '"':
            o += "&quot;";
            break;
        case '\'':
            o += "&apos;";
            break;
        default:
            if (c >= 32 || c == '\t' || c == '\n' || c == '\r')
                o += static_cast<char>(c);
        }
    }
    return o;
}
std::string type(Service s) { return std::string("urn:schemas-upnp-org:service:") + label(s) + ":1"; }
std::string path(Service s) { return std::string("/") + label(s); }
std::string sink_formats() {
    return "http-get:*:video/mp4:*,http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*,http-get:*:audio/aac:*,"
           "http-get:*:audio/wav:*,http-get:*:audio/x-wav:*,http-get:*:image/jpeg:*,http-get:*:image/png:*,"
           "http-get:*:application/vnd.apple.mpegurl:*,http-get:*:application/x-mpegurl:*";
}
std::string device_xml(const std::string &name, const std::string &uuid) {
    std::string out =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?><root "
        "xmlns=\"urn:schemas-upnp-org:device-1-0\"><specVersion><major>1</major><minor>0</minor></"
        "specVersion><device><deviceType>" +
        device_type + "</deviceType><friendlyName>" + xml(name) +
        "</friendlyName><manufacturer>Castora</manufacturer><modelName>Castora</modelName><UDN>uuid:" +
        xml(uuid) + "</UDN><serviceList>";
    for (auto s : {Service::Transport, Service::Rendering, Service::Connection}) {
        auto p = path(s);
        out += "<service><serviceType>" + type(s) +
               "</serviceType><serviceId>urn:upnp-org:serviceId:" + label(s) + "</serviceId><SCPDURL>" + p +
               "/service.xml</SCPDURL><controlURL>" + p + "/control</controlURL><eventSubURL>" + p +
               "/events</eventSubURL></service>";
    }
    return out + "</serviceList></device></root>";
}
std::string service_xml(Service s) {
    std::set<std::string> vars;
    std::string out = "<?xml version=\"1.0\" encoding=\"utf-8\"?><scpd "
                      "xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</"
                      "minor></specVersion><actionList>";
    for (const auto &a : actions(s)) {
        out += std::string("<action><name>") + a.name + "</name><argumentList>";
        for (bool input : {true, false}) {
            std::istringstream args(input ? a.in : a.out);
            std::string token;
            while (args >> token) {
                auto pos = token.find('=');
                auto n = token.substr(0, pos);
                std::string v = pos == token.npos ? n : token.substr(pos + 1);
                if (n == "InstanceID" || n == "Channel")
                    v = "A_ARG_TYPE_" + n;
                vars.insert(v);
                out += "<argument><name>" + n + "</name><direction>" + (input ? "in" : "out") +
                       "</direction><relatedStateVariable>" + v + "</relatedStateVariable></argument>";
            }
        }
        out += "</argumentList></action>";
    }
    if (s != Service::Connection)
        vars.insert("LastChange");
    out += "</actionList><serviceStateTable>";
    for (const auto &v : vars) {
        const bool event = v == "LastChange" || (s == Service::Connection && v.find("A_ARG_") != 0);
        out += std::string("<stateVariable sendEvents=\"") + (event ? "yes" : "no") + "\"><name>" + v +
               "</name><dataType>" + datatype(v) + "</dataType>" + allowed(v) + "</stateVariable>";
    }
    return out + "</serviceStateTable></scpd>";
}
} // namespace castora::dlna
