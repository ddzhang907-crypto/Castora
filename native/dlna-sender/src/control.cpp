#include "wire.h"
#include <algorithm>
#include <charconv>

namespace dlna_sender {
using namespace media_sender;
namespace {
class Control : public IRendererControl {
    void transport(const Renderer &r, const std::string &name, std::map<std::string, std::string> args, Cancellation c) {
        auto &route = routeOf(r); args["InstanceID"] = "0"; action(route, route.transport, name, args, c);
    }
    static int number(const std::string &s, int fallback) {
        int value{}; auto r = std::from_chars(s.data(), s.data() + s.size(), value);
        return r.ec == std::errc{} && r.ptr == s.data() + s.size() ? value : fallback;
    }
  public:
    PublicationRoute route(const Renderer &r) const override { auto &v = routeOf(r); return {v.localAddress, v.receiverAddress}; }
    void setMedia(const Renderer &r, const MediaItem &m, const std::string &url, Cancellation c) override {
        auto &v = routeOf(r);
        if (v.connection.actions.contains("GetProtocolInfo")) {
            auto info = action(v, v.connection, "GetProtocolInfo", {}, c).value("Sink");
            if (info.find(":" + m.mime + ":") == std::string::npos && info.find("http-get:*:*:") == std::string::npos)
                throw Error(ErrorCode::Unsupported, "Receiver does not advertise " + m.mime);
        }
        transport(r, "SetAVTransportURI", {{"CurrentURI", url}, {"CurrentURIMetaData", didl(m, url)}}, c);
    }
    void play(const Renderer &r, Cancellation c) override { transport(r, "Play", {{"Speed", "1"}}, c); }
    void pause(const Renderer &r, Cancellation c) override { transport(r, "Pause", {}, c); }
    void stop(const Renderer &r, Cancellation c) override { transport(r, "Stop", {}, c); }
    void seek(const Renderer &r, int64_t ms, Cancellation c) override { transport(r, "Seek", {{"Unit", "REL_TIME"}, {"Target", timeText(ms)}}, c); }
    void volume(const Renderer &r, int value, Cancellation c) override {
        auto &v = routeOf(r); action(v, v.rendering, "SetVolume", {{"InstanceID", "0"}, {"Channel", "Master"}, {"DesiredVolume", std::to_string(std::clamp(value, 0, 100))}}, c);
    }
    void mute(const Renderer &r, bool value, Cancellation c) override {
        auto &v = routeOf(r); action(v, v.rendering, "SetMute", {{"InstanceID", "0"}, {"Channel", "Master"}, {"DesiredMute", value ? "1" : "0"}}, c);
    }
    RemoteState query(const Renderer &r, Cancellation c) override {
        auto &v = routeOf(r); std::map<std::string, std::string> instance{{"InstanceID", "0"}};
        auto status = action(v, v.transport, "GetTransportInfo", instance, c);
        if (status.value("CurrentTransportStatus") == "ERROR_OCCURRED") throw Error(ErrorCode::Receiver, "Receiver reports a playback error; check media codec support");
        auto position = action(v, v.transport, "GetPositionInfo", instance, c);
        RemoteState out; auto state = status.value("CurrentTransportState");
        out.state = state == "PLAYING" ? State::Playing : state == "PAUSED_PLAYBACK" ? State::Paused : state == "TRANSITIONING" ? State::Preparing : State::Stopped;
        out.uri = position.value("TrackURI"); out.positionMs = std::max<int64_t>(0, timeValue(position.value("RelTime")));
        out.durationMs = timeValue(position.value("TrackDuration"));
        if (v.transport.actions.contains("GetCurrentTransportActions")) {
            auto actions = action(v, v.transport, "GetCurrentTransportActions", instance, c).value("Actions");
            out.canPause = v.transport.actions.contains("Pause") && actions.find("Pause") != actions.npos;
            out.canSeek = v.transport.actions.contains("Seek") && actions.find("Seek") != actions.npos && out.durationMs > 0;
        }
        auto channel = instance; channel["Channel"] = "Master";
        out.canVolume = v.rendering.actions.contains("GetVolume") && v.rendering.actions.contains("SetVolume");
        out.canMute = v.rendering.actions.contains("GetMute") && v.rendering.actions.contains("SetMute");
        if (out.canVolume) out.volume = std::clamp(number(action(v, v.rendering, "GetVolume", channel, c).value("CurrentVolume"), 100), 0, 100);
        if (out.canMute) { auto value = action(v, v.rendering, "GetMute", channel, c).value("CurrentMute"); out.muted = value == "1" || value == "true"; }
        return out;
    }
};
}
std::shared_ptr<IRendererControl> makeWindowsControl() { return std::make_shared<Control>(); }
}
