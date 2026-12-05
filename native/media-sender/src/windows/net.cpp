#include "net.h"
#include <iphlpapi.h>
#include <algorithm>
#include <array>
#include <charconv>
#include <mutex>
#include <sstream>

namespace media_sender::net {
void initialize() {
    struct Lifetime {
        Lifetime() { WSADATA data{}; if (WSAStartup(MAKEWORD(2, 2), &data)) throw Error(ErrorCode::Network, "Winsock initialization failed"); }
        ~Lifetime() { WSACleanup(); }
    };
    static Lifetime lifetime;
}
sockaddr_in address(const std::string &ip, uint16_t port) {
    sockaddr_in out{}; out.sin_family = AF_INET; out.sin_port = htons(port);
    if (inet_pton(AF_INET, ip.c_str(), &out.sin_addr) != 1) throw Error(ErrorCode::Network, "Invalid IPv4 address");
    return out;
}
std::vector<std::string> interfaces() {
    initialize();
    ULONG bytes = 16384;
    std::vector<uint8_t> buffer(bytes);
    auto result = GetAdaptersAddresses(AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
                                      nullptr, reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data()), &bytes);
    if (result == ERROR_BUFFER_OVERFLOW) {
        buffer.resize(bytes);
        result = GetAdaptersAddresses(AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER,
                                      nullptr, reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data()), &bytes);
    }
    std::vector<std::string> out;
    if (result != NO_ERROR) return out;
    for (auto a = reinterpret_cast<IP_ADAPTER_ADDRESSES *>(buffer.data()); a; a = a->Next) {
        if (a->OperStatus != IfOperStatusUp || (a->IfType != IF_TYPE_ETHERNET_CSMACD && a->IfType != IF_TYPE_IEEE80211)) continue;
        for (auto u = a->FirstUnicastAddress; u; u = u->Next) {
            if (u->Address.lpSockaddr->sa_family != AF_INET) continue;
            char text[INET_ADDRSTRLEN]{};
            inet_ntop(AF_INET, &reinterpret_cast<sockaddr_in *>(u->Address.lpSockaddr)->sin_addr, text, sizeof(text));
            if (std::string(text) != "0.0.0.0") out.emplace_back(text);
        }
    }
    return out;
}
void nonblocking(SOCKET s) { u_long value = 1; if (ioctlsocket(s, FIONBIO, &value)) throw Error(ErrorCode::Network, "Cannot configure socket"); }
Socket socket(int type) {
    initialize();
    Socket s(::socket(AF_INET, type, type == SOCK_STREAM ? IPPROTO_TCP : IPPROTO_UDP));
    if (s.get() == INVALID_SOCKET) throw Error(ErrorCode::Network, "Cannot create socket");
    nonblocking(s.get()); return s;
}
void wait(SOCKET s, bool write, Deadline deadline, Cancellation cancel) {
    for (;;) {
        cancel.check();
        if (std::chrono::steady_clock::now() >= deadline) throw Error(ErrorCode::Network, "Network request timed out");
        fd_set ready, errors; FD_ZERO(&ready); FD_ZERO(&errors); FD_SET(s, &ready); FD_SET(s, &errors);
        timeval timeout{0, 100000};
        int result = select(0, write ? nullptr : &ready, write ? &ready : nullptr, &errors, &timeout);
        if (result == SOCKET_ERROR || FD_ISSET(s, &errors)) throw Error(ErrorCode::Network, "Socket disconnected");
        if (result > 0) return;
    }
}
void send(SOCKET s, std::string_view bytes, Deadline deadline, Cancellation cancel) {
    while (!bytes.empty()) {
        wait(s, true, deadline, cancel);
        int n = ::send(s, bytes.data(), int(std::min<size_t>(bytes.size(), 65536)), 0);
        if (n == SOCKET_ERROR && WSAGetLastError() == WSAEWOULDBLOCK) continue;
        if (n <= 0) throw Error(ErrorCode::Network, "Socket send failed");
        bytes.remove_prefix(size_t(n));
    }
}
int receive(SOCKET s, char *buffer, int count, Deadline deadline, Cancellation cancel) {
    for (;;) {
        wait(s, false, deadline, cancel);
        int n = recv(s, buffer, count, 0);
        if (n == SOCKET_ERROR && WSAGetLastError() == WSAEWOULDBLOCK) continue;
        if (n == SOCKET_ERROR) throw Error(ErrorCode::Network, "Socket receive failed");
        return n;
    }
}
Url parseUrl(const std::string &value) {
    if (value.rfind("http://", 0) != 0 || value.find_first_of("\r\n\t #") != std::string::npos)
        throw Error(ErrorCode::Unsupported, "Only LAN HTTP IPv4 URLs are supported");
    auto slash = value.find('/', 7);
    auto authority = value.substr(7, slash == std::string::npos ? std::string::npos : slash - 7);
    Url url{authority, slash == std::string::npos ? "/" : value.substr(slash), 80};
    auto colon = authority.find(':');
    if (colon != std::string::npos) {
        url.host = authority.substr(0, colon);
        unsigned int port{};
        auto part = authority.substr(colon + 1);
        auto parsed = std::from_chars(part.data(), part.data() + part.size(), port);
        if (parsed.ec != std::errc{} || parsed.ptr != part.data() + part.size() || !port || port > 65535)
            throw Error(ErrorCode::Network, "Invalid HTTP port");
        url.port = uint16_t(port);
    }
    address(url.host, url.port);
    return url;
}
std::string resolveUrl(const std::string &base, const std::string &relative) {
    if (relative.rfind("http://", 0) == 0) { parseUrl(relative); return relative; }
    auto u = parseUrl(base);
    if (relative.rfind("//", 0) == 0 || relative.find(':') != std::string::npos)
        throw Error(ErrorCode::Unsupported, "Unsupported service URL");
    auto path = relative.empty() ? u.path : relative[0] == '/' ? relative : u.path.substr(0, u.path.rfind('/') + 1) + relative;
    std::vector<std::string> segments;
    std::istringstream in(path); std::string segment;
    while (std::getline(in, segment, '/')) {
        if (segment == "..") { if (!segments.empty()) segments.pop_back(); }
        else if (!segment.empty() && segment != ".") segments.push_back(segment);
    }
    path.clear(); for (auto &s : segments) path += "/" + s;
    return "http://" + u.host + ":" + std::to_string(u.port) + (path.empty() ? "/" : path);
}
std::string lower(std::string value) { for (auto &c : value) if (c >= 'A' && c <= 'Z') c = char(c + 'a' - 'A'); return value; }
std::string trim(std::string value) {
    auto a = value.find_first_not_of(" \t\r\n"), b = value.find_last_not_of(" \t\r\n");
    return a == std::string::npos ? "" : value.substr(a, b - a + 1);
}
Message parseHeaders(const std::string &text) {
    if (text.find('\0') != std::string::npos) throw Error(ErrorCode::Network, "Invalid HTTP headers");
    auto end = text.find("\r\n\r\n");
    if (end == std::string::npos) throw Error(ErrorCode::Network, "Incomplete HTTP headers");
    Message out; std::istringstream in(text.substr(0, end));
    std::getline(in, out.first); out.first = trim(out.first);
    std::string line;
    while (std::getline(in, line)) {
        auto colon = line.find(':');
        if (colon == std::string::npos) throw Error(ErrorCode::Network, "Invalid HTTP field");
        auto key = lower(trim(line.substr(0, colon)));
        if (!out.headers.emplace(key, trim(line.substr(colon + 1))).second)
            throw Error(ErrorCode::Network, "Duplicate HTTP field");
    }
    out.body = text.substr(end + 4); return out;
}
Message readHeaders(SOCKET s, Deadline deadline, Cancellation c, size_t limit) {
    std::string data; char block[4096];
    while (data.find("\r\n\r\n") == std::string::npos) {
        int n = receive(s, block, sizeof(block), deadline, c);
        if (!n) throw Error(ErrorCode::Network, "Truncated HTTP headers");
        data.append(block, size_t(n));
        if (data.size() > limit) throw Error(ErrorCode::Network, "HTTP headers exceed limit");
    }
    return parseHeaders(data);
}
Message request(const std::string &url, const std::string &local, const std::string &method,
                const std::map<std::string, std::string> &headers, const std::string &body, Cancellation c) {
    c.check(); auto u = parseUrl(url); auto bound = address(local, 0), peer = address(u.host, u.port);
    auto s = socket(SOCK_STREAM);
    if (bind(s.get(), reinterpret_cast<sockaddr *>(&bound), sizeof(bound))) throw Error(ErrorCode::Network, "Selected network address is unavailable");
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(4);
    if (connect(s.get(), reinterpret_cast<sockaddr *>(&peer), sizeof(peer)) && WSAGetLastError() != WSAEWOULDBLOCK)
        throw Error(ErrorCode::Network, "Cannot connect to receiver");
    wait(s.get(), true, deadline, c);
    int error{}, length = sizeof(error); getsockopt(s.get(), SOL_SOCKET, SO_ERROR, reinterpret_cast<char *>(&error), &length);
    if (error) throw Error(ErrorCode::Network, "Receiver connection failed");
    std::string wire = method + " " + u.path + " HTTP/1.1\r\nHost: " + u.host + ":" + std::to_string(u.port) +
        "\r\nConnection: close\r\nContent-Length: " + std::to_string(body.size()) + "\r\n";
    for (auto &[key, value] : headers) wire += key + ": " + value + "\r\n";
    send(s.get(), wire + "\r\n" + body, deadline, c);
    auto out = readHeaders(s.get(), deadline, c);
    constexpr size_t maxBody = 1024 * 1024;
    size_t expected = maxBody + 1;
    if (auto it = out.headers.find("content-length"); it != out.headers.end()) {
        auto parsed = std::from_chars(it->second.data(), it->second.data() + it->second.size(), expected);
        if (parsed.ec != std::errc{} || parsed.ptr != it->second.data() + it->second.size() || expected > maxBody)
            throw Error(ErrorCode::Network, "Invalid HTTP body length");
    }
    char block[8192];
    while (out.body.size() < expected) {
        auto n = receive(s.get(), block, sizeof(block), deadline, c);
        if (!n) break;
        out.body.append(block, size_t(n));
        if (out.body.size() > maxBody) throw Error(ErrorCode::Network, "HTTP body exceeds limit");
    }
    if (out.headers.contains("transfer-encoding")) {
        if (lower(out.headers.at("transfer-encoding")) != "chunked" || out.headers.contains("content-length"))
            throw Error(ErrorCode::Network, "Unsupported HTTP framing");
        std::string decoded; size_t pos = 0;
        for (;;) {
            auto end = out.body.find("\r\n", pos);
            if (end == std::string::npos) throw Error(ErrorCode::Network, "Invalid chunk framing");
            auto extension = out.body.find(';', pos); size_t size{};
            auto parsed = std::from_chars(out.body.data() + pos, out.body.data() + std::min(end, extension), size, 16);
            if (parsed.ec != std::errc{} || parsed.ptr != out.body.data() + std::min(end, extension) || size > maxBody)
                throw Error(ErrorCode::Network, "Invalid chunk length");
            pos = end + 2; if (!size) break;
            if (size > out.body.size() - pos || out.body.substr(pos + size, 2) != "\r\n") throw Error(ErrorCode::Network, "Truncated chunk");
            decoded.append(out.body, pos, size); pos += size + 2;
        }
        out.body = std::move(decoded);
    } else if (expected <= maxBody && out.body.size() != expected) throw Error(ErrorCode::Network, "Truncated HTTP body");
    return out;
}
std::string utf8(const std::wstring &text) {
    int n = WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, text.data(), int(text.size()), nullptr, 0, nullptr, nullptr);
    if (!n && !text.empty()) throw Error(ErrorCode::File, "Invalid Unicode text");
    std::string out(size_t(n), '\0'); WideCharToMultiByte(CP_UTF8, 0, text.data(), int(text.size()), out.data(), n, nullptr, nullptr); return out;
}
std::wstring wide(const std::string &text) {
    int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.data(), int(text.size()), nullptr, 0);
    if (!n && !text.empty()) throw Error(ErrorCode::Receiver, "Invalid UTF-8 text");
    std::wstring out(size_t(n), L'\0'); MultiByteToWideChar(CP_UTF8, 0, text.data(), int(text.size()), out.data(), n); return out;
}
} // namespace media_sender::net
