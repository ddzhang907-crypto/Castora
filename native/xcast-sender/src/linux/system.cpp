#include "platform.h"
#include <algorithm>
#include <bit>
#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <fstream>
#include <ifaddrs.h>
#include <net/if.h>
#include <sys/file.h>
#include <sys/random.h>
#include <sys/stat.h>

namespace xcast::linux_sender {
Micros now() {
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return Micros(t.tv_sec) * 1000000 + t.tv_nsec / 1000;
}
uint64_t ntpNow() {
    timespec t{};
    clock_gettime(CLOCK_REALTIME, &t);
    return (uint64_t(t.tv_sec + 2208988800ULL) << 32) |
           (uint64_t(t.tv_nsec) << 32) / 1000000000;
}
void waitFor(Micros us) {
    std::this_thread::sleep_for(std::chrono::microseconds(std::clamp<Micros>(us, 1, 20000)));
}
uint32_t random32() {
    uint32_t value{};
    do {
        size_t at = 0;
        while (at < sizeof(value)) {
            auto n = getrandom(reinterpret_cast<char *>(&value) + at, sizeof(value) - at, 0);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) throw std::runtime_error("系统随机数不可用");
            at += size_t(n);
        }
    } while (!value);
    return value;
}
std::filesystem::path logPath() {
    auto state = std::getenv("XDG_STATE_HOME");
    auto home = std::getenv("HOME");
    bool validState = state && *state && std::filesystem::path(state).is_absolute();
    if (!validState && (!home || !*home))
        throw std::runtime_error("缺少用户数据目录");
    auto dir = validState
                   ? std::filesystem::path(state) : std::filesystem::path(home) / ".local/state";
    dir /= "xcast-sender";
    std::filesystem::create_directories(dir);
    return dir / "sender.log";
}
void log(const std::string &message) {
    static std::mutex mutex;
    std::lock_guard lock(mutex);
    try {
        auto path = logPath();
        if (std::filesystem::exists(path) && std::filesystem::file_size(path) > 4 * 1024 * 1024) {
            std::error_code error;
            std::filesystem::rename(path, path.string() + ".previous", error);
        }
        std::ofstream(path, std::ios::app) << now() << ' ' << message << '\n';
    } catch (...) {}
}
std::string installationId() {
    auto path = logPath().parent_path() / "installation-id";
    Socket fd(open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600));
    if (fd.get() < 0 || flock(fd.get(), LOCK_EX))
        throw std::runtime_error("无法读取安装身份");
    char buffer[64]{};
    auto size = pread(fd.get(), buffer, sizeof(buffer), 0);
    if (size == 36) return {buffer, 36};
    std::array<uint32_t, 4> random{random32(), random32(), random32(), random32()};
    auto *b = reinterpret_cast<unsigned char *>(random.data());
    b[6] = (b[6] & 15) | 0x40;
    b[8] = (b[8] & 63) | 0x80;
    std::string id;
    for (int i = 0; i < 16; ++i) {
        if (i == 4 || i == 6 || i == 8 || i == 10) id += '-';
        id += "0123456789abcdef"[b[i] >> 4];
        id += "0123456789abcdef"[b[i] & 15];
    }
    if (pwrite(fd.get(), id.data(), id.size(), 0) != ssize_t(id.size()) || ftruncate(fd.get(), 36))
        throw std::runtime_error("无法保存安装身份");
    return id;
}
sockaddr_in endpoint(const std::string &host, uint16_t port) {
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    if (inet_pton(AF_INET, host.c_str(), &address.sin_addr) != 1)
        throw std::runtime_error("无效的 IPv4 地址");
    return address;
}
void nonblocking(int fd) {
    int flags = fcntl(fd, F_GETFL);
    if (flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) || fcntl(fd, F_SETFD, FD_CLOEXEC))
        throw std::runtime_error("无法配置网络连接");
}
std::vector<Interface> interfaces() {
    ifaddrs *list = nullptr;
    if (getifaddrs(&list)) throw std::runtime_error("无法读取局域网接口");
    std::unique_ptr<ifaddrs, decltype(&freeifaddrs)> owner(list, freeifaddrs);
    std::vector<Interface> result;
    for (auto *a = list; a; a = a->ifa_next) {
        if (!a->ifa_addr || !a->ifa_netmask || a->ifa_addr->sa_family != AF_INET ||
            !(a->ifa_flags & IFF_UP) || !(a->ifa_flags & IFF_MULTICAST) || (a->ifa_flags & IFF_LOOPBACK))
            continue;
        auto ip = reinterpret_cast<sockaddr_in *>(a->ifa_addr)->sin_addr;
        auto value = ntohl(ip.s_addr);
        auto mask = ntohl(reinterpret_cast<sockaddr_in *>(a->ifa_netmask)->sin_addr.s_addr);
        unsigned prefix = std::countl_one(mask);
        if (!prefix || (prefix < 32 && (mask << prefix)) || (value >> 24) == 127 ||
            (value >> 16) == 0xa9fe || !(value >> 24) || (value >> 24) >= 224) continue;
        char text[INET_ADDRSTRLEN];
        if (inet_ntop(AF_INET, &ip, text, sizeof(text)))
            result.push_back({text, value, prefix, if_nametoindex(a->ifa_name)});
    }
    std::sort(result.begin(), result.end(), [](auto &a, auto &b) {
        return std::tie(a.index, a.address) < std::tie(b.index, b.address);
    });
    return result;
}
Device route(Device receiver) {
    if (!receiver.port) throw std::runtime_error("接收端控制端口无效");
    auto remote = endpoint(receiver.address, receiver.port);
    for (auto &adapter : interfaces())
        if ((receiver.localAddress.empty() || adapter.address == receiver.localAddress) &&
            sameSubnet(adapter.ipv4, adapter.prefix, ntohl(remote.sin_addr.s_addr))) {
            receiver.localAddress = adapter.address;
            return receiver;
        }
    throw std::runtime_error("接收端不在直连局域网内；虚拟机请使用桥接网络。");
}
Json snapshotJson(const SessionSnapshot &s, const SessionDiagnostics &d) {
    return {{"state", int(s.state)}, {"status", s.status}, {"receiver", s.receiver}, {"error", s.error},
            {"width", s.width}, {"height", s.height}, {"fps", s.fps}, {"bitrate", s.bitrate},
            {"audio", s.audio}, {"muted", s.muted}, {"firstOutput", s.firstOutput},
            {"sentBytes", s.sentBytes}, {"videoFrames", s.videoFrames}, {"audioFrames", s.audioFrames},
            {"droppedFrames", s.droppedFrames}, {"queueAgeUs", s.queueAge},
            {"captureBackend", d.captureBackend}, {"captureReason", d.captureReason},
            {"encoderReason", d.encoderReason},
            {"hardwareEncoding", d.hardwareEncoding ? Json(*d.hardwareEncoding) : Json(nullptr)},
            {"encoder", d.encoder}};
}
} // namespace xcast::linux_sender
