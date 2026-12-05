#include "app.h"
#include <QCommandLineParser>
#include <QTimer>
#include <csignal>
#include <algorithm>
#include <thread>
#include <unistd.h>
#include <iostream>
#include <sstream>

namespace {
volatile std::sig_atomic_t interrupted = 0;
void signalHandler(int) { interrupted = 1; }
int number(const QString &s, int low, int high) {
    bool ok = false;
    int value = s.toInt(&ok);
    if (!ok || value < low || value > high) throw std::runtime_error("命令行数字参数无效");
    return value;
}
}
int main(int argc, char **argv) {
    using namespace xcast;
    using namespace xcast::linux_sender;
    try {
        initializeMedia(); // XInitThreads must precede Qt and any other Xlib user.
        if (argc == 1) return runWindow(argc, argv);
        if (argc == 3 && std::string(argv[1]) == "--ui-preview") return runWindow(argc, argv, argv[2]);
        QCoreApplication app(argc, argv);
        app.setApplicationName("xcast-sender");
        app.setApplicationVersion("0.1.0");
        QCommandLineParser parser;
        parser.setApplicationDescription("Castora Linux 发送端：自动协商 H.264/H.265 和最高 4K60；在图形桌面会话中运行。");
        parser.addHelpOption(); parser.addVersionOption();
        parser.addOptions({
            {"worker", "内部工作进程"}, {"probe", "实际采集并验证 H.264 关键帧"},
            {"list-displays", "列出可共享屏幕"}, {"discover", "发现局域网接收端", "seconds"},
            {"cast", "向同子网接收端投屏", "IPv4:port"}, {"display", "屏幕 ID 或编号", "id", "0"},
            {"seconds", "每轮投屏时长，0 表示持续", "seconds", "30"},
            {"cycles", "重复开始/停止次数", "count", "1"},
            {"mute", "禁用当前测试声音"}, {"toggle-audio", "第 N 秒静音，第 2N 秒恢复", "seconds", "0"},
            {"encoder", "auto（VA-API→NVENC→软件）；或指定 x264enc/vah264enc/nvh264enc", "name", "auto"},
            {"max-height", "720、1080 或 2160", "pixels", QString::number(Options{}.maxHeight)},
            {"max-fps", "30 或 60", "fps", QString::number(Options{}.maxFps)},
            {"test-source", "仅使用合成画面，不采集屏幕；用于自动化验证"}});
        parser.process(app);
        if (parser.isSet("worker")) return runWorker(app);
        std::signal(SIGINT, signalHandler); std::signal(SIGTERM, signalHandler);
        if (parser.isSet("discover")) {
            Discovery discovery;
            QTimer::singleShot(number(parser.value("discover"), 1, 120) * 1000, [&] {
                Json output = Json::array();
                for (auto &d : discovery.devices()) output.push_back({{"id", d.id}, {"name", d.name},
                    {"address", d.address}, {"port", d.port}, {"localAddress", d.localAddress}});
                std::cout << Json{{"devices", output}, {"error", discovery.error()}}.dump(2) << std::endl;
                app.quit();
            });
            return app.exec();
        }
        std::vector<Display> screens = parser.isSet("test-source")
            ? std::vector<Display>{{"test", "合成测试画面", 0, 0, 1920, 1080, false}} : displays();
        if (parser.isSet("list-displays")) {
            Json output = Json::array();
            for (auto &d : screens) output.push_back({{"id", d.id}, {"name", d.name}, {"width", d.width},
                {"height", d.height}, {"portal", d.portal}});
            std::cout << output.dump(2) << std::endl;
            return 0;
        }
        Options options;
        auto requested = parser.value("display").toStdString();
        auto selected = std::find_if(screens.begin(), screens.end(), [&](auto &s) { return s.id == requested; });
        if (selected != screens.end()) options.display = *selected;
        else options.display = screens.at(number(parser.value("display"), 0, int(screens.size()) - 1));
        options.audio = !parser.isSet("mute");
        options.encoder = parser.value("encoder").toStdString();
        options.maxHeight = number(parser.value("max-height"), 720, 2160);
        options.maxFps = number(parser.value("max-fps"), 30, 60);
        if ((options.maxHeight != 720 && options.maxHeight != 1080 && options.maxHeight != 2160) ||
            (options.maxFps != 30 && options.maxFps != 60)) throw std::runtime_error("无效的画质上限");
        if (parser.isSet("probe")) {
            std::atomic_bool cancelled{};
            std::jthread watcher([&](std::stop_token token) {
                while (!token.stop_requested()) {
                    if (interrupted) cancelled = true;
                    std::this_thread::sleep_for(std::chrono::milliseconds(20));
                }
            });
            std::cout << probe(options, cancelled).dump(2) << std::endl;
            return 0;
        }
        if (!parser.isSet("cast")) parser.showHelp(2);
        auto endpoint = parser.value("cast");
        auto colon = endpoint.lastIndexOf(':');
        if (colon <= 0) throw std::runtime_error("请使用 --cast IPv4:控制端口");
        options.receiver = {"", "Castora 接收端", endpoint.left(colon).toStdString(), "",
                            uint16_t(number(endpoint.mid(colon + 1), 1, 65535))};
        int seconds = number(parser.value("seconds"), 0, 86400);
        int cycles = number(parser.value("cycles"), 1, 1000);
        int toggle = number(parser.value("toggle-audio"), 0, 86400);
        LinuxSender sender;
        sender.start(options);
        bool stopping = false;
        Micros streamingAt = 0, stopAt = 0;
        int phase = 0, completed = 0;
        auto stop = [&] { if (!stopping) { sender.stop(); stopping = true; stopAt = now(); } };
        Lifecycle lifecycle(stop);
        QTimer timer;
        QObject::connect(&timer, &QTimer::timeout, [&] {
            if (interrupted) stop();
            auto s = sender.snapshot();
            if (s.state == SessionState::Streaming && !streamingAt) streamingAt = now();
            auto elapsed = streamingAt ? (now() - streamingAt) / 1000000 : 0;
            if (toggle && phase < 2 && elapsed >= toggle * (phase + 1)) sender.mute(++phase == 1);
            if (streamingAt && seconds && elapsed >= seconds) stop();
            std::cout << snapshotJson(s, sender.diagnostics()).dump() << std::endl;
            if (s.state == SessionState::Failed) { app.exit(1); return; }
            if (s.state == SessionState::Idle) {
                if (!interrupted && ++completed < cycles) {
                    streamingAt = stopAt = 0; phase = 0; stopping = false;
                    sender.start(options);
                } else app.quit();
            }
            if (stopping && now() - stopAt > 10000000) _exit(2);
        });
        timer.start(500);
        return app.exec();
    } catch (const std::exception &e) {
        std::cerr << xcast::Json{{"error", e.what()}}.dump() << std::endl;
        return 1;
    }
}
