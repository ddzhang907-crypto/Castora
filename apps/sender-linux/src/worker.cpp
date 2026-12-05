#include "app.h"
#include <QSocketNotifier>
#include <QTimer>
#include <cerrno>
#include <csignal>
#include <fcntl.h>
#include <iostream>
#include <sys/prctl.h>
#include <unistd.h>

namespace xcast::linux_sender {
Json optionsJson(const Options &o) {
    return {{"receiver", {{"id", o.receiver.id}, {"name", o.receiver.name}, {"address", o.receiver.address},
                          {"localAddress", o.receiver.localAddress}, {"port", o.receiver.port}}},
            {"display", o.display.id}, {"audio", o.audio}, {"encoder", o.encoder},
            {"maxHeight", o.maxHeight}, {"maxFps", o.maxFps}};
}
Options parseOptions(const Json &j) {
    Options o;
    auto r = j.at("receiver");
    int port = r.at("port").get<int>();
    if (port < 1 || port > 65535) throw std::runtime_error("控制端口无效");
    o.receiver = {r.value("id", ""), r.value("name", "XCast 接收端"), r.at("address").get<std::string>(),
                  r.value("localAddress", ""), uint16_t(port)};
    auto id = j.at("display").get<std::string>();
    bool found = false;
    if (id == "test") { o.display = {"test", "合成测试画面", 0, 0, 1920, 1080, false}; found = true; }
    else for (auto &d : displays()) if (d.id == id) { o.display = d; found = true; break; }
    if (!found) throw std::runtime_error("所选屏幕已不存在，请重新选择。");
    o.audio = j.value("audio", true);
    o.encoder = j.value("encoder", "auto");
    o.maxHeight = j.value("maxHeight", o.maxHeight);
    o.maxFps = j.value("maxFps", o.maxFps);
    return o;
}
int runWorker(QCoreApplication &app) {
    auto parent = getppid();
    if (parent <= 1 || prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent) return 2;
    // Media stays inside this child. IPC contains only bounded commands and snapshots.
    LinuxSender sender;
    bool begun = false, stopping = false;
    Micros stopAt = 0;
    auto stop = [&] { if (!stopping) { stopping = true; stopAt = now(); sender.stop(); } };
    Lifecycle lifecycle(stop);
    QByteArray pending;
    QSocketNotifier input(STDIN_FILENO, QSocketNotifier::Read);
    auto fail = [&](const std::string &message) {
        auto snapshot = sender.snapshot();
        snapshot.state = SessionState::Failed;
        snapshot.error = snapshot.status = message;
        std::cout << snapshotJson(snapshot, sender.diagnostics()).dump() << std::endl;
        stop();
        if (!begun) app.exit(2);
    };
    QObject::connect(&input, &QSocketNotifier::activated, [&] {
        char bytes[4096];
        auto n = ::read(STDIN_FILENO, bytes, sizeof(bytes));
        if (n <= 0) { input.setEnabled(false); stop(); return; }
        pending.append(bytes, int(n));
        if (pending.size() > 65536) { fail("工作进程命令超过长度上限"); pending.clear(); return; }
        for (;;) {
            auto line = pending.indexOf('\n');
            if (line < 0) break;
            auto data = pending.left(line); pending.remove(0, line + 1);
            try {
                auto command = Json::parse(data.constData(), data.constData() + data.size());
                auto type = command.at("type").get<std::string>();
                if (type == "start" && !begun && !stopping) {
                    auto options = parseOptions(command.at("options"));
                    sender.start(std::move(options)); begun = true;
                } else if (type == "stop") stop();
                else if (type == "mute" && begun) sender.mute(command.at("value").get<bool>());
                else throw std::runtime_error("无效的工作进程命令");
            } catch (const std::exception &e) { fail(e.what()); }
        }
    });
    QTimer timer;
    QObject::connect(&timer, &QTimer::timeout, [&] {
        auto s = sender.snapshot();
        std::cout << snapshotJson(s, sender.diagnostics()).dump() << std::endl;
        if ((begun && (s.state == SessionState::Idle || s.state == SessionState::Failed)) || (!begun && stopping))
            app.exit(s.state == SessionState::Failed ? 1 : 0);
        // Also bound shutdown when the parent exits while a native driver is stalled.
        if (stopping && now() - stopAt > 10000000) _exit(2);
    });
    timer.start(200);
    return app.exec();
}
} // namespace xcast::linux_sender
