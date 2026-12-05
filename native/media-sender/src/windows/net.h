#pragma once
#include <winsock2.h>
#include <ws2tcpip.h>
#include "media_sender/session.h"
#include <functional>
#include <map>
#include <string_view>

namespace media_sender::net {
class Socket {
    SOCKET value_{INVALID_SOCKET};
  public:
    explicit Socket(SOCKET value = INVALID_SOCKET) : value_(value) {}
    ~Socket() { if (value_ != INVALID_SOCKET) closesocket(value_); }
    Socket(const Socket &) = delete;
    Socket &operator=(const Socket &) = delete;
    Socket(Socket &&other) noexcept : value_(other.value_) { other.value_ = INVALID_SOCKET; }
    Socket &operator=(Socket &&other) noexcept {
        if (this != &other) { if (value_ != INVALID_SOCKET) closesocket(value_); value_ = other.value_; other.value_ = INVALID_SOCKET; }
        return *this;
    }
    SOCKET get() const { return value_; }
};
using Deadline = std::chrono::steady_clock::time_point;
void initialize();
sockaddr_in address(const std::string &ip, uint16_t port);
std::vector<std::string> interfaces();
Socket socket(int type);
void nonblocking(SOCKET);
void wait(SOCKET, bool write, Deadline, Cancellation);
void send(SOCKET, std::string_view, Deadline, Cancellation);
int receive(SOCKET, char *, int count, Deadline, Cancellation);
struct Url { std::string host, path; uint16_t port{80}; };
Url parseUrl(const std::string &);
std::string resolveUrl(const std::string &base, const std::string &relative);
std::string lower(std::string);
std::string trim(std::string);
struct Message {
    std::string first, body;
    std::map<std::string, std::string> headers;
};
Message parseHeaders(const std::string &);
Message readHeaders(SOCKET, Deadline, Cancellation, size_t limit = 16384);
Message request(const std::string &url, const std::string &localAddress, const std::string &method,
                const std::map<std::string, std::string> &headers, const std::string &body, Cancellation);
std::string utf8(const std::wstring &);
std::wstring wide(const std::string &);
} // namespace media_sender::net
