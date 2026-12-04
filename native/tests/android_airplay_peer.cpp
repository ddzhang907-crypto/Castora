// Test-only access from a desktop control point to an emulator's LAN-bound application behind NAT.
#include <arpa/inet.h>
#include <cstdlib>
#include <iostream>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <string>
#include <sys/socket.h>
#include <unistd.h>
#include <vector>

static sockaddr_in endpoint(const char *ip, int port) {
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_port = htons(port);
    if (inet_pton(AF_INET, ip, &a.sin_addr) != 1)
        std::exit(2);
    return a;
}
static int discover(sockaddr_in local) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0 || bind(fd, reinterpret_cast<sockaddr *>(&local), sizeof(local)) ||
        setsockopt(fd, IPPROTO_IP, IP_MULTICAST_IF, &local.sin_addr, sizeof(local.sin_addr)))
        return 2;
    timeval timeout{5, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    std::vector<unsigned char> msg{0x43, 0x72, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0};
    for (std::string label : {"_airplay", "_tcp", "local"}) {
        msg.push_back(label.size());
        msg.insert(msg.end(), label.begin(), label.end());
    }
    msg.insert(msg.end(), {0, 0, 12, 0, 1});
    auto group = endpoint("224.0.0.251", 5353);
    sendto(fd, msg.data(), msg.size(), 0, reinterpret_cast<sockaddr *>(&group), sizeof(group));
    char buf[9000];
    sockaddr_in src{};
    socklen_t len = sizeof(src);
    for (int i = 0; i < 20; i++) {
        int n = recvfrom(fd, buf, sizeof(buf), 0, reinterpret_cast<sockaddr *>(&src), &len);
        if (n <= 0)
            break;
        if (src.sin_addr.s_addr == local.sin_addr.s_addr && n >= 12 && buf[0] == 0x43 && buf[1] == 0x72) {
            std::cout.write(buf, n);
            close(fd);
            return 0;
        }
    }
    close(fd);
    return 3;
}
static void stream(int local, int app) {
    pollfd waits[2]{{local, POLLIN, 0}, {app, POLLIN, 0}};
    char buf[8192];
    for (;;) {
        if (poll(waits, 2, 30000) <= 0)
            return;
        for (int i = 0; i < 2; i++)
            if (waits[i].revents) {
                auto n = recv(waits[i].fd, buf, sizeof(buf), 0);
                if (n <= 0)
                    return;
                size_t sent = 0;
                while (sent < static_cast<size_t>(n)) {
                    auto r = send(waits[1 - i].fd, buf + sent, n - sent, MSG_NOSIGNAL);
                    if (r <= 0)
                        return;
                    sent += r;
                }
            }
    }
}
int main(int argc, char **argv) {
    if (argc < 3)
        return 2;
    auto local = endpoint(argv[2], 0);
    if (std::string(argv[1]) == "discover")
        return discover(local);
    if (argc != 4 || std::string(argv[1]) != "bridge")
        return 2;
    const int port = std::atoi(argv[3]);
    if (port < 1024 || port > 65535)
        return 2;
    // Verify the destination address belongs to this guest. Listen only on its loopback address.
    int check = socket(AF_INET, SOCK_DGRAM, 0);
    if (check < 0 || bind(check, reinterpret_cast<sockaddr *>(&local), sizeof(local)))
        return 3;
    close(check);
    int listener = socket(AF_INET, SOCK_STREAM, 0);
    auto loop = endpoint("127.0.0.1", 0);
    socklen_t len = sizeof(loop);
    if (listener < 0 || bind(listener, reinterpret_cast<sockaddr *>(&loop), len) || listen(listener, 5) ||
        getsockname(listener, reinterpret_cast<sockaddr *>(&loop), &len))
        return 3;
    local.sin_port = htons(port);
    std::cout << ntohs(loop.sin_port) << std::endl;
    signal(SIGCHLD, SIG_IGN);
    for (int i = 0; i < 100; i++) {
        int client = accept(listener, nullptr, nullptr);
        if (client < 0)
            break;
        auto child = fork();
        if (child == 0) {
            close(listener);
            int app = socket(AF_INET, SOCK_STREAM, 0);
            if (app >= 0 && connect(app, reinterpret_cast<sockaddr *>(&local), sizeof(local)) == 0)
                stream(client, app);
            close(client);
            if (app >= 0)
                close(app);
            _exit(0);
        }
        close(client);
    }
    close(listener);
}
