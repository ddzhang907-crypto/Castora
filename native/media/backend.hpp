#pragma once
#include <cstdint>
#include <functional>
#include <string>
namespace castora::media {
enum class Action { Load, Play, Pause, Stop, Seek, Volume, Mute };
struct Command {
    Action action;
    std::string uri, mime, title, artist;
    int64_t value = 0;
};
enum class State { Empty, Stopped, Buffering, Playing, Paused, Error, Ended };
struct Playback {
    State state = State::Empty;
    int64_t duration = -1, position = 0;
    int volume = 100;
    bool muted = false, seekable = false;
};
struct Backend {
    std::function<int(const Command &)>
        command; // 0 accepts the command; an adapter maps failures to its wire protocol.
    std::function<Playback()> playback;
};
} // namespace castora::media
