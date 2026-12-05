#include "platform.h"
#include "compat.h"
#include <algorithm>
#include <wtsapi32.h>

namespace xcast {
NLOHMANN_DEFINE_TYPE_NON_INTRUSIVE(SessionSnapshot, state, status, receiver, error, width, height, fps,
                                   bitrate, networkBudget, audio, muted, firstOutput, sentBytes, videoFrames,
                                   audioFrames, droppedFrames, retransmissions, queueAge)
NLOHMANN_DEFINE_TYPE_NON_INTRUSIVE(Device, id, name, address, localAddress, port)
} // namespace xcast
namespace xcast::windows {
NLOHMANN_DEFINE_TYPE_NON_INTRUSIVE(Display, handle, name, width, height, primary, hdr)
NLOHMANN_DEFINE_TYPE_NON_INTRUSIVE_WITH_DEFAULT(Options, receiver, display, audio, captureBackend)
NLOHMANN_DEFINE_TYPE_NON_INTRUSIVE_WITH_DEFAULT(Diagnostics, captureBackend, captureReason, encoder)
namespace {
void pipeWrite(HANDLE pipe, const Json &message) {
    auto text = message.dump();
    if (text.empty() || text.size() > 65536)
        throw std::runtime_error("Invalid worker message size");
    Bytes frame{uint8_t(text.size() >> 24), uint8_t(text.size() >> 16), uint8_t(text.size() >> 8),
                uint8_t(text.size())};
    frame.insert(frame.end(), text.begin(), text.end());
    DWORD written{};
    if (!WriteFile(pipe, frame.data(), DWORD(frame.size()), &written, nullptr) || written != frame.size())
        throw std::runtime_error("Session worker pipe closed");
}
struct PipeReader {
    Bytes pending;
    bool closed{};
    std::vector<Json> poll(HANDLE pipe) {
        DWORD available{};
        std::vector<Json> messages;
        if (!PeekNamedPipe(pipe, nullptr, 0, nullptr, &available, nullptr)) {
            closed = true;
            return messages;
        }
        if (available) {
            std::array<uint8_t, 8192> bytes;
            DWORD count{};
            if (!ReadFile(pipe, bytes.data(), std::min(available, DWORD(bytes.size())), &count, nullptr)) {
                closed = true;
                return messages;
            }
            pending.insert(pending.end(), bytes.begin(), bytes.begin() + count);
        }
        while (pending.size() >= 4) {
            auto n = (uint32_t(pending[0]) << 24) | (uint32_t(pending[1]) << 16) |
                     (uint32_t(pending[2]) << 8) | pending[3];
            if (n == 0 || n > 65536)
                throw std::runtime_error("Invalid worker frame length");
            if (pending.size() < n + 4)
                break;
            messages.push_back(Json::parse(pending.begin() + 4, pending.begin() + n + 4));
            pending.erase(pending.begin(), pending.begin() + n + 4);
        }
        return messages;
    }
};
struct AttributeList {
    std::vector<uint8_t> bytes;
    LPPROC_THREAD_ATTRIBUTE_LIST list{};
    explicit AttributeList(std::span<HANDLE> handles) {
        SIZE_T size{};
        InitializeProcThreadAttributeList(nullptr, 1, 0, &size);
        bytes.resize(size);
        list = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(bytes.data());
        if (!InitializeProcThreadAttributeList(list, 1, 0, &size)) {
            list = nullptr;
            throw std::runtime_error("Cannot initialize worker handle list");
        }
        if (!UpdateProcThreadAttribute(list, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, handles.data(),
                                       handles.size_bytes(), nullptr, nullptr)) {
            DeleteProcThreadAttributeList(list);
            list = nullptr;
            throw std::runtime_error("Cannot restrict inherited worker handles");
        }
    }
    ~AttributeList() {
        if (list)
            DeleteProcThreadAttributeList(list);
    }
};
struct SessionLifecycle {
    SessionWorker &sender;
    HWND window{};
    bool interrupted{};
    static LRESULT CALLBACK receive(HWND window, UINT message, WPARAM w, LPARAM l) {
        auto *self = reinterpret_cast<SessionLifecycle *>(GetWindowLongPtrW(window, GWLP_USERDATA));
        if (message == WM_NCCREATE) {
            self = static_cast<SessionLifecycle *>(reinterpret_cast<CREATESTRUCTW *>(l)->lpCreateParams);
            SetWindowLongPtrW(window, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(self));
        }
        if (self && ((message == WM_WTSSESSION_CHANGE && w == WTS_SESSION_LOCK) ||
                     (message == WM_POWERBROADCAST && w == PBT_APMSUSPEND) || message == WM_DISPLAYCHANGE ||
                     message == WM_QUERYENDSESSION)) {
            self->interrupted = true;
            self->sender.stop();
            return TRUE;
        }
        return DefWindowProcW(window, message, w, l);
    }
    explicit SessionLifecycle(SessionWorker &s) : sender(s) {
        WNDCLASSW type{};
        type.hInstance = GetModuleHandleW(nullptr);
        type.lpszClassName = L"XCastSessionLifecycle";
        type.lpfnWndProc = receive;
        if (!RegisterClassW(&type))
            throw std::runtime_error("Cannot register session lifecycle window");
        // A hidden top-level window receives power/display broadcasts for CLI too.
        window = CreateWindowExW(0, type.lpszClassName, L"", 0, 0, 0, 0, 0, nullptr, nullptr, type.hInstance,
                                 this);
        if (!window || !WTSRegisterSessionNotification(window, NOTIFY_FOR_THIS_SESSION)) {
            if (window)
                DestroyWindow(window);
            throw std::runtime_error("Cannot observe session lock notifications");
        }
    }
    ~SessionLifecycle() {
        WTSUnRegisterSessionNotification(window);
        DestroyWindow(window);
    }
    void poll() {
        MSG message;
        while (PeekMessageW(&message, nullptr, 0, 0, PM_REMOVE)) {
            TranslateMessage(&message);
            DispatchMessageW(&message);
        }
    }
};
} // namespace

struct WindowsSender::Impl {
    mutable std::mutex mutex;
    SessionSnapshot snapshot;
    Diagnostics diagnostics;
    std::atomic_bool cancelled{}, muted{};
    std::jthread worker;
    ~Impl() {
        cancelled = true;
        if (worker.joinable())
            worker.join();
    }
    void start(Options options) {
        cancelled = true;
        if (worker.joinable())
            worker.join();
        cancelled = false;
        muted = !options.audio;
        {
            std::lock_guard lock(mutex);
            snapshot = {};
            snapshot.receiver = options.receiver.name;
            snapshot.state = SessionState::Connecting;
            diagnostics = {};
            snapshot.status = "正在启动投屏…";
        }
        worker = std::jthread([this, options = std::move(options)] { run(options); });
    }
    void run(const Options &options) {
        try {
            SECURITY_ATTRIBUTES security{sizeof(security), nullptr, TRUE};
            Handle childInput, parentInput, parentOutput, childOutput;
            if (!CreatePipe(&childInput.value, &parentInput.value, &security, 65536) ||
                !CreatePipe(&parentOutput.value, &childOutput.value, &security, 65536))
                throw std::runtime_error("Cannot create session worker pipes");
            SetHandleInformation(parentInput, HANDLE_FLAG_INHERIT, 0);
            SetHandleInformation(parentOutput, HANDLE_FLAG_INHERIT, 0);
            Handle job{CreateJobObjectW(nullptr, nullptr)};
            JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            if (!job.value ||
                !SetInformationJobObject(job, JobObjectExtendedLimitInformation, &limits, sizeof(limits)))
                throw std::runtime_error("Cannot create session lifetime job");
            std::array<HANDLE, 2> inherited{childInput.value, childOutput.value};
            AttributeList attributes(inherited);
            STARTUPINFOEXW startup{};
            startup.StartupInfo.cb = sizeof(startup);
            startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES | STARTF_USESHOWWINDOW;
            startup.StartupInfo.wShowWindow = SW_HIDE;
            startup.StartupInfo.hStdInput = childInput;
            startup.StartupInfo.hStdOutput = startup.StartupInfo.hStdError = childOutput;
            startup.lpAttributeList = attributes.list;
            std::wstring executable(32768, L'\0');
            auto length = GetModuleFileNameW(nullptr, executable.data(), DWORD(executable.size()));
            if (!length || length >= executable.size())
                throw std::runtime_error("Cannot locate session executable");
            executable.resize(length);
            auto command = L"\"" + executable + L"\" --session-worker";
            PROCESS_INFORMATION process{};
            DWORD flags = EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW | CREATE_SUSPENDED;
            BOOL inJob = FALSE;
            if (!windowsAtLeast(6, 2) && IsProcessInJob(GetCurrentProcess(), nullptr, &inJob) && inJob) {
                JOBOBJECT_EXTENDED_LIMIT_INFORMATION parent{};
                if (!QueryInformationJobObject(nullptr, JobObjectExtendedLimitInformation, &parent,
                                               sizeof(parent), nullptr))
                    throw std::runtime_error("Cannot inspect parent job on Windows 7");
                if (parent.BasicLimitInformation.LimitFlags & JOB_OBJECT_LIMIT_BREAKAWAY_OK)
                    flags |= CREATE_BREAKAWAY_FROM_JOB;
                else if (!(parent.BasicLimitInformation.LimitFlags & JOB_OBJECT_LIMIT_SILENT_BREAKAWAY_OK))
                    throw std::runtime_error(
                        "Windows 7: launch XCast directly outside the parent application's job");
            }
            if (!CreateProcessW(executable.c_str(), command.data(), nullptr, nullptr, TRUE, flags, nullptr,
                                nullptr, &startup.StartupInfo, &process))
                throw std::runtime_error("Cannot start isolated session worker");
            Handle processHandle{process.hProcess}, threadHandle{process.hThread};
            if (!AssignProcessToJobObject(job, processHandle)) {
                TerminateProcess(processHandle, 1);
                throw std::runtime_error("Cannot attach session worker to lifetime job");
            }
            ResumeThread(threadHandle);
            CloseHandle(childInput.value);
            childInput.value = nullptr;
            CloseHandle(childOutput.value);
            childOutput.value = nullptr;
            pipeWrite(parentInput, Json{{"command", "start"}, {"options", options}});
            PipeReader reader;
            bool stopped{}, audioMuted = !options.audio, finalSeen{};
            Micros stopDeadline{}, lastMessage = now();
            SessionSnapshot final;
            while (true) {
                if (cancelled && !stopped) {
                    pipeWrite(parentInput, {{"command", "stop"}});
                    stopped = true;
                    stopDeadline = now() + 10000000;
                }
                if (!stopped && muted != audioMuted) {
                    audioMuted = muted;
                    pipeWrite(parentInput, {{"command", "mute"}, {"value", audioMuted}});
                }
                for (auto &message : reader.poll(parentOutput)) {
                    if (message.contains("diagnostics")) {
                        std::lock_guard lock(mutex);
                        diagnostics = message.at("diagnostics").get<Diagnostics>();
                    }
                    auto next = message.at("snapshot").get<SessionSnapshot>();
                    if (next.state < SessionState::Idle || next.state > SessionState::Failed)
                        throw std::runtime_error("Invalid session worker state");
                    lastMessage = now();
                    if (message.value("final", false)) {
                        final = next;
                        finalSeen = true;
                    } else {
                        std::lock_guard lock(mutex);
                        snapshot = std::move(next);
                    }
                }
                bool exited = WaitForSingleObject(processHandle, 0) == WAIT_OBJECT_0;
                if (exited && reader.closed) {
                    DWORD code{};
                    GetExitCodeProcess(processHandle, &code);
                    if (!finalSeen || code != 0)
                        throw std::runtime_error("投屏工作进程异常退出，请重新开始。代码 " +
                                                 std::to_string(code));
                    std::lock_guard lock(mutex);
                    snapshot = std::move(final);
                    break;
                }
                if ((stopped && now() >= stopDeadline) || now() - lastMessage > 20000000)
                    throw std::runtime_error("投屏工作进程无响应，已结束本次投屏。");
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
        } catch (const std::exception &e) {
            log(e.what());
            std::lock_guard lock(mutex);
            snapshot.state = cancelled ? SessionState::Idle : SessionState::Failed;
            snapshot.status = cancelled ? "投屏已停止" : e.what();
            snapshot.error = cancelled ? "" : e.what();
            snapshot.audio = false;
        }
    }
};
WindowsSender::WindowsSender() : impl_(std::make_unique<Impl>()) {}
WindowsSender::~WindowsSender() = default;
void WindowsSender::start(Options options) {
    impl_->start(std::move(options));
}
void WindowsSender::stop() {
    impl_->cancelled = true;
}
void WindowsSender::mute(bool value) {
    impl_->muted = value;
}
Diagnostics WindowsSender::diagnostics() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->diagnostics;
}
SessionSnapshot WindowsSender::snapshot() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->snapshot;
}

int runSessionWorker() {
    // The parent creates a fresh process for each session. GPU driver allocations
    // cannot accumulate in the GUI, and closing the parent job kills this process.
    auto input = GetStdHandle(STD_INPUT_HANDLE), output = GetStdHandle(STD_OUTPUT_HANDLE);
    if (GetFileType(input) != FILE_TYPE_PIPE || GetFileType(output) != FILE_TYPE_PIPE)
        return 2;
    SessionWorker sender;
    PipeReader reader;
    bool started{}, active{}, stopped{};
    Micros startedAt = now(), lastReport{};
    try {
        SessionLifecycle lifecycle(sender);
        while (true) {
            lifecycle.poll();
            stopped = stopped || lifecycle.interrupted;
            for (const auto &message : reader.poll(input)) {
                auto command = message.at("command").get<std::string>();
                if (command == "start" && !started) {
                    if (lifecycle.interrupted)
                        throw std::runtime_error("桌面状态已改变，本次投屏已取消。");
                    auto options = message.at("options").get<Options>();
                    auto available = displays();
                    auto display = std::find_if(available.begin(), available.end(), [&](const auto &d) {
                        return d.name == options.display.name && d.width == options.display.width &&
                               d.height == options.display.height;
                    });
                    if (display == available.end())
                        throw std::runtime_error("所选显示器已改变，请重新选择。");
                    options.display = *display;
                    sender.start(std::move(options));
                    started = true;
                } else if (command == "stop") {
                    sender.stop();
                    stopped = true;
                } else if (command == "mute" && started)
                    sender.mute(message.at("value").get<bool>());
                else
                    throw std::runtime_error("Invalid worker command");
            }
            if (reader.closed)
                return 0;
            auto snapshot = sender.snapshot();
            active = active || snapshot.state != SessionState::Idle;
            bool final = started && (active || stopped) &&
                         (snapshot.state == SessionState::Idle || snapshot.state == SessionState::Failed);
            if (now() - lastReport >= 100000 || final) {
                // Do not publish the initial Idle race as a completed session.
                if (!active && !final) {
                    snapshot.state = SessionState::Connecting;
                    snapshot.status = "正在准备投屏…";
                }
                pipeWrite(output,
                          {{"snapshot", snapshot}, {"diagnostics", sender.diagnostics()}, {"final", final}});
                lastReport = now();
            }
            if (final)
                return 0;
            if (!started && now() - startedAt > 5000000)
                throw std::runtime_error("Session worker start timed out");
            std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }
    } catch (const std::exception &e) {
        sender.stop();
        SessionSnapshot failed;
        failed.state = SessionState::Failed;
        failed.error = failed.status = e.what();
        try {
            pipeWrite(output, {{"snapshot", failed}, {"final", true}});
        } catch (...) {
        }
        return 0;
    }
}
} // namespace xcast::windows
