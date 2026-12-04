// Test controller transport for an emulator whose LAN is behind host NAT. Never linked into the APK.
#include <arpa/inet.h>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <iterator>
#include <string>
#include <sys/socket.h>
#include <unistd.h>

// Older guest Wi-Fi networks put the emulator host alias outside their LAN.
// This fixture serves only the three owned media files through an explicitly assigned test address.
static int fixture(sockaddr_in local, int port) {
    int listener = socket(AF_INET, SOCK_STREAM, 0);
    if (listener < 0 || port < 1024 || port > 65535)
        return 8;
    local.sin_port = htons(port);
    if (bind(listener, reinterpret_cast<sockaddr *>(&local), sizeof(local)) || listen(listener, 8))
        return 8;
    auto sendAll = [](int fd, const char *data, size_t length) {
        while (length) {
            auto n = send(fd, data, length, MSG_NOSIGNAL);
            if (n <= 0)
                return false;
            data += n;
            length -= n;
        }
        return true;
    };
    std::cout << "READY" << std::endl;
    for (int i = 0; i < 150; i++) {
        int client = accept(listener, nullptr, nullptr);
        if (client < 0)
            break;
        timeval timeout{6, 0};
        setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
        char buf[8192];
        std::string request;
        while (request.find("\r\n\r\n") == request.npos && request.size() < 8192) {
            auto n = recv(client, buf, sizeof(buf), 0);
            if (n <= 0)
                break;
            request.append(buf, n);
        }
        bool known = false;
        for (auto path : {"/clip.mp4", "/song.wav", "/photo.png", "/missing.mp4", "/clip.m3u8", "/stream"})
            for (auto verb : {"GET ", "HEAD "})
                if (request.rfind(std::string(verb) + path + " HTTP/1.", 0) == 0)
                    known = true;
        for (auto verb : {"GET /part", "HEAD /part"}) {
            const auto start = std::strlen(verb);
            if (request.rfind(verb, 0) == 0 && request.size() > start + 12 &&
                request.find_first_not_of("0123456789", start) == start + 3 &&
                request.compare(start + 3, 11, ".ts HTTP/1.") == 0)
                known = true;
        }
        if (known && request.size() <= 8192) {
            auto host = local;
            inet_pton(AF_INET, "10.0.2.2", &host.sin_addr);
            int upstream = socket(AF_INET, SOCK_STREAM, 0);
            if (upstream >= 0) {
                setsockopt(upstream, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
                if (!connect(upstream, reinterpret_cast<sockaddr *>(&host), sizeof(host)) &&
                    sendAll(upstream, request.data(), request.size())) {
                    ssize_t n;
                    while ((n = recv(upstream, buf, sizeof(buf), 0)) > 0 && sendAll(client, buf, n)) {
                    }
                }
                close(upstream);
            }
        }
        close(client);
    }
    close(listener);
    return 0;
}
int main(int argc, char **argv) {
    if (argc != 4)
        return 2;
    const bool udp = std::string(argv[1]) == "discover";
    sockaddr_in dst{};
    dst.sin_family = AF_INET;
    if (inet_pton(AF_INET, argv[2], &dst.sin_addr) != 1)
        return 2;
    if (std::string(argv[1]) == "fixture")
        return fixture(dst, std::atoi(argv[3]));
    int fd = socket(AF_INET, udp ? SOCK_DGRAM : SOCK_STREAM, 0);
    if (fd < 0)
        return 3;
    timeval timeout{5, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    if (udp) {
        if (bind(fd, reinterpret_cast<sockaddr *>(&dst), sizeof(dst)) ||
            setsockopt(fd, IPPROTO_IP, IP_MULTICAST_IF, &dst.sin_addr, sizeof(dst.sin_addr)))
            return 3;
        const std::string target = std::string("uuid:") + argv[3];
        const std::string msg =
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: " +
            target + "\r\n\r\n";
        dst.sin_port = htons(1900);
        inet_pton(AF_INET, "239.255.255.250", &dst.sin_addr);
        sendto(fd, msg.data(), msg.size(), 0, reinterpret_cast<sockaddr *>(&dst), sizeof(dst));
        char buf[4096];
        auto n = recv(fd, buf, sizeof(buf), 0);
        if (n <= 0)
            return 4;
        std::cout.write(buf, n);
    } else {
        dst.sin_port = htons(std::atoi(argv[3]));
        if (connect(fd, reinterpret_cast<sockaddr *>(&dst), sizeof(dst)))
            return 5;
        const std::string data{std::istreambuf_iterator<char>(std::cin), {}};
        size_t used = 0;
        while (used < data.size()) {
            auto n = send(fd, data.data() + used, data.size() - used, MSG_NOSIGNAL);
            if (n <= 0)
                return 6;
            used += n;
        }
        shutdown(fd, SHUT_WR);
        char buf[8192];
        ssize_t n;
        while ((n = recv(fd, buf, sizeof(buf), 0)) > 0)
            std::cout.write(buf, n);
        if (n < 0)
            return 7;
    }
    close(fd);
}
