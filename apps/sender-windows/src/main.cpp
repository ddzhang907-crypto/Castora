#include <windows.h>
#include "xcast/windows.h"
#include "../../../native/xcast-sender/src/windows/compat.h"
#include "window.h"
#include "localization_windows.h"
#include "media_cli.h"
#include <cstdio>
#include <iostream>
#include <psapi.h>
#include <shellapi.h>
#include <thread>
#include <wtsapi32.h>

using namespace xcast;
using namespace xcast::windows;
namespace {
void console() {
    if (GetStdHandle(STD_OUTPUT_HANDLE) && GetStdHandle(STD_OUTPUT_HANDLE) != INVALID_HANDLE_VALUE)
        return;
    if (!AttachConsole(ATTACH_PARENT_PROCESS))
        return;
    FILE *stream;
    freopen_s(&stream, "CONOUT$", "w", stdout);
    freopen_s(&stream, "CONOUT$", "w", stderr);
    SetConsoleOutputCP(CP_UTF8);
}
int cli(const std::vector<std::wstring> &args) {
    if (args[1] == L"--dlna-discover" || args[1] == L"--dlna-cast") return runMediaCli(args);
    auto screens = displays();
    if (args[1] == L"--discover") {
        int seconds = args.size() > 2 ? std::stoi(args[2]) : 8;
        Discovery browser;
        std::this_thread::sleep_for(std::chrono::seconds(seconds));
        Json devices = Json::array();
        for (auto &d : browser.devices())
            devices.push_back({{"id", d.id},
                               {"name", d.name},
                               {"address", d.address},
                               {"localAddress", d.localAddress},
                               {"port", d.port}});
        std::cout << Json({{"devices", devices}, {"error", browser.error()}}).dump(2) << std::endl;
        return 0;
    }
    if (screens.empty())
        throw std::runtime_error("No interactive display available");
    if (args[1] == L"--probe") {
        std::string backend = "auto";
        if (args.size() == 4 && args[2] == L"--capture-backend")
            backend = utf8(args[3]);
        else if (args.size() != 2)
            throw std::runtime_error("Use --probe [--capture-backend auto|wgc|gdi]");
        auto result = probe(screens.front(), backend);
        std::cout << result.dump(2) << std::endl;
        if (!result.value("encodingVerified", false))
            return 1;
        return 0;
    }
    if (args[1] == L"--cast" && args.size() >= 3) {
        auto endpointText = utf8(args[2]);
        auto colon = endpointText.find(':');
        if (colon == std::string::npos)
            throw std::runtime_error("Use IPv4:port");
        int port = std::stoi(endpointText.substr(colon + 1));
        if (port < 1 || port > 65535)
            throw std::runtime_error("Invalid port");
        int seconds = 30, display = 0, cycles = 1, toggleAudio = 0;
        bool audio = true;
        std::string backend = "auto";
        for (size_t i = 3; i < args.size(); ++i) {
            if (args[i] == L"--seconds" && i + 1 < args.size())
                seconds = std::stoi(args[++i]);
            else if (args[i] == L"--display" && i + 1 < args.size())
                display = std::stoi(args[++i]);
            else if (args[i] == L"--capture-backend" && i + 1 < args.size())
                backend = utf8(args[++i]);
            else if (args[i] == L"--mute")
                audio = false;
            else if (args[i] == L"--cycles" && i + 1 < args.size())
                cycles = std::stoi(args[++i]);
            else if (args[i] == L"--toggle-audio" && i + 1 < args.size())
                toggleAudio = std::stoi(args[++i]);
            else
                throw std::runtime_error("Unknown command argument");
        }
        if (display < 0 || size_t(display) >= screens.size() || seconds < 1 || seconds > 3600 || cycles < 1 ||
            cycles > 100 || toggleAudio < 0)
            throw std::runtime_error("Invalid display or duration");
        WindowsSender sender;
        for (int cycle = 1; cycle <= cycles; ++cycle) {
            sender.start({{"", "CLI receiver", endpointText.substr(0, colon), "", uint16_t(port)},
                          screens[display],
                          audio,
                          backend});
            auto end = now() + int64_t(seconds + 20) * 1000000;
            Micros started = 0;
            int toggles = 0;
            bool streamed = false, failed = false;
            while (now() < end) {
                std::this_thread::sleep_for(std::chrono::milliseconds(500));
                auto s = sender.snapshot();
                if (!started && s.state == SessionState::Streaming) {
                    started = now();
                    end = started + int64_t(seconds) * 1000000;
                }
                if (started && toggleAudio && toggles < 2 &&
                    now() - started >= int64_t(toggleAudio) * (toggles + 1) * 1000000) {
                    sender.mute(toggles == 0);
                    ++toggles;
                }
                streamed |= s.state == SessionState::Streaming;
                std::cout << Json({{"state", int(s.state)},
                                   {"cycle", cycle},
                                   {"status", s.status},
                                   {"videoFrames", s.videoFrames},
                                   {"audioFrames", s.audioFrames},
                                   {"sentBytes", s.sentBytes},
                                   {"droppedFrames", s.droppedFrames},
                                   {"queueAgeUs", s.queueAge},
                                   {"bitrate", s.bitrate},
                                   {"networkBudget", s.networkBudget},
                                   {"firstOutput", s.firstOutput},
                                   {"error", s.error}})
                                 .dump()
                          << std::endl;
                if (s.state == SessionState::Failed) {
                    failed = true;
                    break;
                }
            }
            sender.stop();
            auto stopDeadline = now() + 10000000;
            while (now() < stopDeadline) {
                auto state = sender.snapshot().state;
                if (state == SessionState::Idle || state == SessionState::Failed)
                    break;
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
            auto final = sender.snapshot();
            DWORD handles = 0;
            PROCESS_MEMORY_COUNTERS memory{};
            memory.cb = sizeof(memory);
            GetProcessHandleCount(GetCurrentProcess(), &handles);
            GetProcessMemoryInfo(GetCurrentProcess(), &memory, sizeof(memory));
            std::cout << Json({{"cycleComplete", cycle},
                               {"handles", handles},
                               {"workingSetBytes", memory.WorkingSetSize},
                               {"state", int(final.state)},
                               {"videoFrames", final.videoFrames},
                               {"error", final.error}})
                             .dump()
                      << std::endl;
            if (!streamed || failed || final.state != SessionState::Idle || !final.videoFrames)
                return 1;
        }
        return 0;
    }
    std::cout << "XCastSender --probe | --discover [seconds] | --cast IPv4:port [--seconds 30] [--display 0] "
                 "[--mute] [--cycles 1] [--toggle-audio 3] [--capture-backend auto|wgc|gdi]\n";
    return 0;
}
} // namespace
int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR, int show) {
    ui::initializeDisplayLanguage();
    try {
        enableDpiAwareness();
        int argc = 0;
        auto argv = CommandLineToArgvW(GetCommandLineW(), &argc);
        std::vector<std::wstring> args(argv, argv + argc);
        LocalFree(argv);
        PlatformLifetime platform(args.size() == 1 || args[1] == L"--ui-preview");
        if (args.size() == 3 && args[1] == L"--ui-preview") {
            int dpi = std::stoi(args[2]);
            if (dpi < 96 || dpi > 240)
                throw std::runtime_error("Preview DPI must be 96..240");
            return runWindow(instance, show, UINT(dpi));
        }
        if (args.size() > 1) {
            if (args[1] == L"--session-worker")
                return runSessionWorker();
            console();
            try {
                return cli(args);
            } catch (const std::exception &e) {
                std::cerr << e.what() << std::endl;
                return 1;
            }
        }
        return runWindow(instance, show);
    } catch (const std::exception &e) {
        log(e.what());
        MessageBoxW(nullptr, ui::diagnosticText(e.what()).c_str(), L"Castora", MB_ICONERROR);
        return 1;
    }
}
