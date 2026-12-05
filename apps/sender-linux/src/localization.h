#pragma once
#include <QCoreApplication>
#include <QLocale>
#include <QTranslator>
#include <algorithm>
#include <deque>
#include "xcast/linux.h"

namespace xcast::linux_sender {
inline bool isChineseUi(const QString &language) {
    return language.compare("zh", Qt::CaseInsensitive) == 0 || language.startsWith("zh-", Qt::CaseInsensitive)
        || language.startsWith("zh_", Qt::CaseInsensitive);
}
inline void installDisplayTranslation(QCoreApplication &app, QTranslator &translator, bool preview = false) {
    const auto languages = QLocale::system().uiLanguages();
    QString language = languages.isEmpty() ? QStringLiteral("en") : languages.first();
    if (preview && qEnvironmentVariableIsSet("XCAST_UI_PREVIEW_LANGUAGE"))
        language = qEnvironmentVariable("XCAST_UI_PREVIEW_LANGUAGE");
    if (translator.load(isChineseUi(language) ? ":/i18n/xcast_zh.qm" : ":/i18n/xcast_en.qm"))
        app.installTranslator(&translator);
}
// The worker's messages remain untouched. Translate only while presenting them.
inline QString displayMessage(const std::string &raw) {
    if (raw.empty()) return {};
    const auto value = QString::fromStdString(raw);
    struct Message { const char *raw; const char *source; };
    static constexpr Message messages[] = {
        {"正在连接…", QT_TRANSLATE_NOOP("XCast", "Connecting…")},
        {"正在检查屏幕与编码能力…", QT_TRANSLATE_NOOP("XCast", "Checking the screen and encoder…")},
        {"未找到支持当前显示器比例的 H.264 Baseline 编码器。", QT_TRANSLATE_NOOP("XCast", "No H.264 Baseline encoder supports this display aspect ratio.")},
        {"已取消连接", QT_TRANSLATE_NOOP("XCast", "Connection cancelled")},
        {"正在连接接收端…", QT_TRANSLATE_NOOP("XCast", "Connecting to the receiver…")},
        {"接收端尚未支持镜像。", QT_TRANSLATE_NOOP("XCast", "The receiver does not support screen mirroring.")},
        {"接收端正在使用中。", QT_TRANSLATE_NOOP("XCast", "The receiver is busy.")},
        {"双方没有兼容的显示尺寸、帧率或编码能力。", QT_TRANSLATE_NOOP("XCast", "The devices have no compatible resolution, frame rate or codec.")},
        {"正在准备屏幕与声音…", QT_TRANSLATE_NOOP("XCast", "Preparing screen and audio…")},
        {"当前编码模式不可用，正在尝试兼容模式…", QT_TRANSLATE_NOOP("XCast", "This encoding mode is unavailable. Trying compatibility mode…")},
        {"正在投屏，系统声音已开启", QT_TRANSLATE_NOOP("XCast", "Casting with system audio")},
        {"正在无声投屏", QT_TRANSLATE_NOOP("XCast", "Casting without audio")},
        {"接收端控制连接已断开。", QT_TRANSLATE_NOOP("XCast", "The receiver control connection was disconnected.")},
        {"正在停止并释放资源…", QT_TRANSLATE_NOOP("XCast", "Stopping and releasing resources…")},
        {"投屏已停止", QT_TRANSLATE_NOOP("XCast", "Casting stopped")},
        {"连接已取消", QT_TRANSLATE_NOOP("XCast", "Connection cancelled")},
        {"正在启动投屏…", QT_TRANSLATE_NOOP("XCast", "Starting casting…")},
        {"正在准备投屏…", QT_TRANSLATE_NOOP("XCast", "Preparing to cast…")},

        {"系统随机数不可用", QT_TRANSLATE_NOOP("XCast", "System random data is unavailable.")},
        {"缺少用户数据目录", QT_TRANSLATE_NOOP("XCast", "The user data directory is missing.")},
        {"无法读取安装身份", QT_TRANSLATE_NOOP("XCast", "Cannot read the installation identity.")},
        {"无法保存安装身份", QT_TRANSLATE_NOOP("XCast", "Cannot save the installation identity.")},
        {"无效的 IPv4 地址", QT_TRANSLATE_NOOP("XCast", "Invalid IPv4 address.")},
        {"无法配置网络连接", QT_TRANSLATE_NOOP("XCast", "Cannot configure the network connection.")},
        {"无法读取局域网接口", QT_TRANSLATE_NOOP("XCast", "Cannot read local network interfaces.")},
        {"接收端控制端口无效", QT_TRANSLATE_NOOP("XCast", "Invalid receiver control port.")},
        {"接收端不在直连局域网内；虚拟机请使用桥接网络。", QT_TRANSLATE_NOOP("XCast", "The receiver is not on a directly connected network. Use bridged networking for virtual machines.")},
        {"系统授权的屏幕共享", QT_TRANSLATE_NOOP("XCast", "System-authorized screen sharing")},
        {"本地画面采集", QT_TRANSLATE_NOOP("XCast", "Local screen capture")},
        {"等待编码器关键帧验证", QT_TRANSLATE_NOOP("XCast", "Waiting to verify an encoder keyframe")},
        {"系统已休眠，请重新开始投屏。", QT_TRANSLATE_NOOP("XCast", "The system went to sleep. Start casting again.")},
        {"屏幕或显示模式已改变，请重新开始投屏。", QT_TRANSLATE_NOOP("XCast", "The screen or display mode changed. Start casting again.")},
        {"仅支持 720p/1080p/2160p 与 30/60fps 上限", QT_TRANSLATE_NOOP("XCast", "Supported limits are 720p, 1080p or 2160p at 30 or 60 fps.")},
        {"无法请求桌面共享", QT_TRANSLATE_NOOP("XCast", "Cannot request desktop sharing.")},
        {"桌面 Portal 返回了不匹配的请求标识", QT_TRANSLATE_NOOP("XCast", "The desktop portal returned a mismatched request ID.")},
        {"屏幕共享已取消", QT_TRANSLATE_NOOP("XCast", "Screen sharing was cancelled.")},
        {"屏幕共享授权超时", QT_TRANSLATE_NOOP("XCast", "Screen sharing permission timed out.")},
        {"屏幕共享被取消或拒绝，请重新开始并选择屏幕。", QT_TRANSLATE_NOOP("XCast", "Screen sharing was cancelled or denied. Start again and choose a screen.")},
        {"无法连接桌面会话，请在 Ubuntu 已登录桌面内运行", QT_TRANSLATE_NOOP("XCast", "Cannot connect to the desktop session. Run the app from your Ubuntu desktop.")},
        {"Portal 未返回屏幕共享会话", QT_TRANSLATE_NOOP("XCast", "The portal did not return a screen sharing session.")},
        {"Portal 会话路径无效", QT_TRANSLATE_NOOP("XCast", "Invalid portal session path.")},
        {"请选择一个共享屏幕", QT_TRANSLATE_NOOP("XCast", "Choose a screen to share.")},
        {"无法取得 PipeWire 共享流", QT_TRANSLATE_NOOP("XCast", "Cannot access the PipeWire sharing stream.")},
        {"PipeWire 描述符无效", QT_TRANSLATE_NOOP("XCast", "Invalid PipeWire descriptor.")},
        {"没有可用的局域网接口；请连接 Wi-Fi 或有线网络。", QT_TRANSLATE_NOOP("XCast", "No local network interface available. Connect to Wi-Fi or Ethernet.")},
        {"无法创建媒体管线", QT_TRANSLATE_NOOP("XCast", "Cannot create the media pipeline.")},
        {"无法启动采集管线：", QT_TRANSLATE_NOOP("XCast", "Cannot start the capture pipeline.")},
        {"采集流已结束", QT_TRANSLATE_NOOP("XCast", "The capture stream ended.")},
        {"采集流缺少有效时间戳", QT_TRANSLATE_NOOP("XCast", "The capture stream has no valid timestamp.")},
        {"采集时间戳不在当前时间段", QT_TRANSLATE_NOOP("XCast", "The capture timestamp is outside the current segment.")},
        {"采集时钟不可用", QT_TRANSLATE_NOOP("XCast", "The capture clock is unavailable.")},
        {"采集时间戳异常", QT_TRANSLATE_NOOP("XCast", "Invalid capture timestamp.")},
        {"媒体样本大小无效", QT_TRANSLATE_NOOP("XCast", "Invalid media sample size.")},
        {"无法读取媒体样本", QT_TRANSLATE_NOOP("XCast", "Cannot read the media sample.")},
        {"无法连接系统声音服务", QT_TRANSLATE_NOOP("XCast", "Cannot connect to the system audio service.")},
        {"系统声音服务不可用", QT_TRANSLATE_NOOP("XCast", "The system audio service is unavailable.")},
        {"无法读取播放设备", QT_TRANSLATE_NOOP("XCast", "Cannot read playback devices.")},
        {"未找到系统播放设备", QT_TRANSLATE_NOOP("XCast", "No system playback device found.")},
        {"无法读取系统声音监听源", QT_TRANSLATE_NOOP("XCast", "Cannot read the system audio monitor source.")},
        {"系统播放设备没有可用的监听源", QT_TRANSLATE_NOOP("XCast", "The system playback device has no monitor source.")},
        {"屏幕坐标无效", QT_TRANSLATE_NOOP("XCast", "Invalid screen coordinates.")},
        {"编码器选项仅支持 auto、x264enc、vah264enc 或 nvh264enc", QT_TRANSLATE_NOOP("XCast", "Supported encoders: auto, x264enc, vah264enc or nvh264enc.")},
        {"请安装 gstreamer1.0-pipewire", QT_TRANSLATE_NOOP("XCast", "Install gstreamer1.0-pipewire.")},
        {"屏幕共享已被系统结束", QT_TRANSLATE_NOOP("XCast", "The system ended screen sharing.")},
        {"无法取得共享屏幕尺寸", QT_TRANSLATE_NOOP("XCast", "Cannot get the shared screen dimensions.")},
        {"共享屏幕没有输出画面", QT_TRANSLATE_NOOP("XCast", "The shared screen is not producing video.")},
        {"不支持的屏幕尺寸", QT_TRANSLATE_NOOP("XCast", "Unsupported screen dimensions.")},
        {"请安装 gstreamer1.0-plugins-bad", QT_TRANSLATE_NOOP("XCast", "Install gstreamer1.0-plugins-bad.")},
        {"未安装或驱动未注册此编码器插件", QT_TRANSLATE_NOOP("XCast", "This encoder plugin is not installed or registered by the driver.")},
        {"共享屏幕尺寸已改变，请重新开始投屏。", QT_TRANSLATE_NOOP("XCast", "The shared screen dimensions changed. Start casting again.")},
        {"无法向视频编码器提交屏幕画面", QT_TRANSLATE_NOOP("XCast", "Cannot submit the screen frame to the video encoder.")},
        {"视频编码长时间没有输出", QT_TRANSLATE_NOOP("XCast", "The video encoder stopped producing output.")},
        {"编码器未输出有效 H.264 关键帧，或连接已取消", QT_TRANSLATE_NOOP("XCast", "The encoder did not produce a valid H.264 keyframe, or the connection was cancelled.")},
        {"Opus 初始化失败", QT_TRANSLATE_NOOP("XCast", "Opus initialization failed.")},
        {"系统声音采集无响应", QT_TRANSLATE_NOOP("XCast", "System audio capture is not responding.")},
        {"AAC 样本超过协议上限", QT_TRANSLATE_NOOP("XCast", "The AAC sample exceeds the protocol limit.")},
        {"系统声音 PCM 格式无效", QT_TRANSLATE_NOOP("XCast", "Invalid system audio PCM format.")},
        {"Opus 编码失败", QT_TRANSLATE_NOOP("XCast", "Opus encoding failed.")},
        {"屏幕共享已被系统结束，请重新开始。", QT_TRANSLATE_NOOP("XCast", "The system ended screen sharing. Start again.")},
        {"GStreamer 初始化失败", QT_TRANSLATE_NOOP("XCast", "GStreamer initialization failed.")},
        {"由系统选择共享屏幕", QT_TRANSLATE_NOOP("XCast", "Choose a screen in the system dialog")},
        {"无法连接桌面；请在 Ubuntu 图形会话中运行。", QT_TRANSLATE_NOOP("XCast", "Cannot connect to the desktop. Run the app in an Ubuntu graphical session.")},
        {"默认屏幕", QT_TRANSLATE_NOOP("XCast", "Default screen")},
        {"编码器与所选屏幕没有可用的 720p/1080p 档位", QT_TRANSLATE_NOOP("XCast", "The encoder and selected screen have no compatible 720p or 1080p format.")},
        {"编码器仅支持 auto、x264enc、vah264enc 或 nvh264enc", QT_TRANSLATE_NOOP("XCast", "Supported encoders: auto, x264enc, vah264enc or nvh264enc.")},
        {"像素格式需要具体编码器", QT_TRANSLATE_NOOP("XCast", "A specific encoder is required for the pixel format.")},
        {"编码器准备已取消", QT_TRANSLATE_NOOP("XCast", "Encoder preparation was cancelled.")},
        {"没有可用的视频编码器。", QT_TRANSLATE_NOOP("XCast", "No video encoder is available.")},
        {"自动选择，实际关键帧验证通过", QT_TRANSLATE_NOOP("XCast", "Automatically selected; keyframe verified")},
        {"指定编码器，实际关键帧验证通过", QT_TRANSLATE_NOOP("XCast", "Requested encoder; keyframe verified")},
        {"编码器缺少可读写属性：", QT_TRANSLATE_NOOP("XCast", "The encoder lacks a required read/write property.")},
        {"编码器不支持参数：", QT_TRANSLATE_NOOP("XCast", "The encoder does not support a required parameter.")},
        {"编码器未接受参数：", QT_TRANSLATE_NOOP("XCast", "The encoder rejected a parameter.")},
        {"XCAST_X264_THREADS 必须为 0..64 的整数，0 表示自动", QT_TRANSLATE_NOOP("XCast", "XCAST_X264_THREADS must be an integer from 0 to 64; 0 means automatic.")},
        {"编码帧率或码率无效", QT_TRANSLATE_NOOP("XCast", "Invalid encoding frame rate or bitrate.")},
        {"x264 线程数超出 0..64 范围", QT_TRANSLATE_NOOP("XCast", "The x264 thread count must be between 0 and 64.")},
        {"所选屏幕已不存在，请重新选择。", QT_TRANSLATE_NOOP("XCast", "The selected screen is no longer available. Choose another screen.")},
        {"正在投屏", QT_TRANSLATE_NOOP("XCast", "Casting")},
        {"自动选择软件编码", QT_TRANSLATE_NOOP("XCast", "Software encoder selected automatically")},
        {"屏幕共享未获授权，请重试并在系统窗口中允许。", QT_TRANSLATE_NOOP("XCast", "Screen sharing was not allowed. Try again and allow it in the system dialog.")},
    };
    for (const auto &message : messages) {
        if (raw == message.raw) return QCoreApplication::translate("XCast", message.source);
    }
    // Preserve the original reason in diagnostics, including any system-provided suffix.
    static std::deque<std::string> recent;
    if (std::find(recent.begin(), recent.end(), raw) == recent.end()) {
        log(raw);
        recent.push_back(raw);
        if (recent.size() > 64) recent.pop_front();
    }
    for (const auto &message : messages) {
        if (raw.starts_with(message.raw)) return QCoreApplication::translate("XCast", message.source);
    }
    return QCoreApplication::translate("XCast", "The action failed. Check the receiver, network and sharing permissions, then try again.");
}
} // namespace xcast::linux_sender
