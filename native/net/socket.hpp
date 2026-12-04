#pragma once
#include <cstdint>
#include <stdexcept>
#include <string>
#include <utility>
#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
namespace castora::net {
using Socket = SOCKET;
using Length = int;
static constexpr Socket invalid = INVALID_SOCKET;
static void close_fd(Socket s) { closesocket(s); }
static bool again() {
    auto e = WSAGetLastError();
    return e == WSAEWOULDBLOCK || e == WSAEINPROGRESS;
}
static bool nonblock(Socket s) {
    u_long v = 1;
    return ioctlsocket(s, FIONBIO, &v) == 0;
}
} // namespace castora::net
#else
#include <arpa/inet.h>
#include <cerrno>
#include <fcntl.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>
namespace castora::net {
using Socket = int;
using Length = socklen_t;
static constexpr Socket invalid = -1;
static void close_fd(Socket s) { close(s); }
static bool again() {
    return errno == EAGAIN || errno == EWOULDBLOCK || errno == EINPROGRESS || errno == EINTR;
}
static bool nonblock(Socket s) { return fcntl(s, F_SETFL, O_NONBLOCK) == 0; }
} // namespace castora::net
#endif
namespace castora::net {
constexpr int send_flags =
#ifdef MSG_NOSIGNAL
    MSG_NOSIGNAL;
#else
    0;
#endif
struct NetworkRuntime {
    NetworkRuntime() {
#ifdef _WIN32
        WSADATA w{};
        if (WSAStartup(MAKEWORD(2, 2), &w))
            throw std::runtime_error("Winsock unavailable");
#endif
    }
    ~NetworkRuntime() {
#ifdef _WIN32
        WSACleanup();
#endif
    }
};
struct Fd {
    Socket s = invalid;
    explicit Fd(Socket value = invalid) : s(value) {}
    ~Fd() {
        if (s != invalid)
            close_fd(s);
    }
    Fd(Fd &&other) noexcept : s(other.s) { other.s = invalid; }
    Fd &operator=(Fd &&other) noexcept {
        std::swap(s, other.s);
        return *this;
    }
    Fd(const Fd &) = delete;
};
inline sockaddr_in address(const std::string &ip, int port) {
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_port = htons(static_cast<uint16_t>(port));
    if (inet_pton(AF_INET, ip.c_str(), &a.sin_addr) != 1)
        throw std::invalid_argument("IPv4 address required");
    return a;
}
inline std::string ipof(const sockaddr_in &a) {
    char buf[INET_ADDRSTRLEN]{};
    return inet_ntop(AF_INET, &a.sin_addr, buf, sizeof(buf)) ? buf : "";
}
inline void require(bool ok, const char *msg) {
    if (!ok)
        throw std::runtime_error(msg);
}
inline bool selectable(Socket s) {
#ifdef _WIN32
    return s != invalid;
#else
    return s >= 0 && s < FD_SETSIZE;
#endif
}
template <class T> int option(Socket s, int level, int key, const T &val) {
    return setsockopt(s, level, key, reinterpret_cast<const char *>(&val), sizeof(val));
}
} // namespace castora::net
