#include "media_cli.h"
#include "media_composition.h"
#include <nlohmann/json.hpp>
#include <iostream>
#include <thread>

using namespace media_sender;
int runMediaCli(const std::vector<std::wstring> &args) {
    using Json = nlohmann::json;
    using Clock = std::chrono::steady_clock;
    auto utf8 = [](const std::wstring &value) { auto u = std::filesystem::path(value).u8string(); return std::string(u.begin(), u.end()); };
    if (args[1] == L"--dlna-discover") {
        auto discovery = dlna_sender::makeWindowsDiscovery();
        int seconds = args.size() > 2 ? std::stoi(args[2]) : 8;
        if (seconds < 1 || seconds > 60) throw std::runtime_error("Discovery seconds must be 1..60");
        std::this_thread::sleep_for(std::chrono::seconds(seconds));
        auto found = discovery->snapshot(); Json devices = Json::array();
        for (auto &r : found.devices) devices.push_back({{"id", r.id}, {"name", r.name}, {"address", r.address}});
        std::cout << Json({{"devices", devices}, {"searching", found.searching}, {"error", found.error}}).dump() << std::endl;
        return found.error.empty() ? 0 : 1;
    }
    std::string url, local; std::filesystem::path file; int seconds = 8, seekAt = -1; bool pause = false;
    for (size_t i = 2; i < args.size(); ++i) {
        if (args[i] == L"--url" && i + 1 < args.size()) url = utf8(args[++i]);
        else if (args[i] == L"--source" && i + 1 < args.size()) local = utf8(args[++i]);
        else if (args[i] == L"--file" && i + 1 < args.size()) file = args[++i];
        else if (args[i] == L"--seconds" && i + 1 < args.size()) seconds = std::stoi(args[++i]);
        else if (args[i] == L"--seek" && i + 1 < args.size()) seekAt = std::stoi(args[++i]);
        else if (args[i] == L"--pause") pause = true;
        else throw std::runtime_error("Unknown DLNA diagnostic argument");
    }
    if (url.empty() || local.empty() || file.empty() || seconds < 1 || seconds > 3600)
        throw std::runtime_error("Use --dlna-cast --url http://IPv4:port/description.xml --source localIPv4 --file path [--seconds 8] [--pause] [--seek seconds]");
    auto renderer = dlna_sender::describe(url, local);
    MediaCastSession session(dlna_sender::makeWindowsControl(), makeWindowsPublisher(), makeWindowsCatalog());
    auto ext = file.extension().wstring(); for (auto &c : ext) c = wchar_t(towlower(c));
    auto kind = ext == L".mp4" ? Kind::Video : Kind::Image;
    session.addFiles({file}, kind);
    auto deadline = Clock::now() + std::chrono::seconds(20);
    uint64_t id{};
    while (Clock::now() < deadline) {
        auto s = session.snapshot(); auto &items = kind == Kind::Video ? s.videos : s.images;
        if (!items.empty()) { id = items.front().id; break; }
        if (!s.importError.empty()) throw std::runtime_error(s.importError);
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    if (!id) throw std::runtime_error("Media import timed out");
    session.start(renderer, id);
    deadline = Clock::now() + std::chrono::seconds(20 + seconds);
    Clock::time_point started{};
    bool played = false, paused = false, resumed = false, sought = false, failed = false;
    while (Clock::now() < deadline) {
        auto s = session.snapshot();
        if (!played && s.state == State::Playing) { played = true; started = Clock::now(); deadline = started + std::chrono::seconds(seconds); }
        auto elapsed = played ? std::chrono::duration_cast<std::chrono::seconds>(Clock::now() - started).count() : 0;
        if (pause && played && elapsed >= 1 && !paused) { session.playPause(); paused = true; }
        if (pause && paused && elapsed >= 3 && s.state == State::Paused && !resumed) { session.playPause(); resumed = true; }
        if (seekAt >= 0 && played && elapsed >= 4 && !sought && s.remote.canSeek) { session.seek(int64_t(seekAt) * 1000); sought = true; }
        std::cout << Json({{"state", int(s.state)}, {"receiverReportedPlaying", s.state == State::Playing}, {"positionMs", s.remote.positionMs},
            {"durationMs", s.remote.durationMs}, {"error", s.error}}).dump() << std::endl;
        if (s.state == State::Failed) { failed = true; break; }
        std::this_thread::sleep_for(std::chrono::milliseconds(500));
    }
    session.stop(); deadline = Clock::now() + std::chrono::seconds(8);
    while (Clock::now() < deadline && session.snapshot().state == State::Stopping) std::this_thread::sleep_for(std::chrono::milliseconds(50));
    auto final = session.snapshot();
    std::cout << Json({{"stopped", final.state == State::Idle}, {"error", final.error}}).dump() << std::endl;
    return played && !failed && final.state == State::Idle && final.error.empty() && (!pause || resumed) && (seekAt < 0 || sought) ? 0 : 1;
}
