#include "net.h"
#include "media_sender/windows.h"
#include "media_sender/http_range.h"
#include <bcrypt.h>
#include <array>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <sstream>
#include <thread>

namespace media_sender {
namespace {
using Clock = std::chrono::steady_clock;
struct File {
    HANDLE handle{INVALID_HANDLE_VALUE};
    uint64_t size{};
    std::string mime;
    std::mutex mutex;
    std::shared_ptr<std::atomic<uint64_t>> generation = std::make_shared<std::atomic<uint64_t>>(1);
    ~File() { if (handle != INVALID_HANDLE_VALUE) CloseHandle(handle); }
};
class Server {
    PublicationRoute route_;
    net::Socket listener_;
    std::shared_ptr<std::atomic<uint64_t>> generation_ = std::make_shared<std::atomic<uint64_t>>(1);
    std::mutex mutex_;
    std::condition_variable changed_;
    std::map<std::string, std::shared_ptr<File>> files_;
    std::deque<net::Socket> clients_;
    std::thread acceptor_;
    std::vector<std::thread> workers_;
    uint16_t port_{};

    void respond(SOCKET s, int code, const std::string &headers, Cancellation c) {
        std::string reason = code == 200 ? "OK" : code == 206 ? "Partial Content" : code == 416 ? "Range Not Satisfiable" :
            code == 405 ? "Method Not Allowed" : code == 403 ? "Forbidden" : "Not Found";
        net::send(s, "HTTP/1.1 " + std::to_string(code) + " " + reason + "\r\nConnection: close\r\n" + headers + "\r\n",
                  Clock::now() + std::chrono::seconds(5), c);
    }
    void serve(SOCKET s) {
        Cancellation serverCancel{generation_, 1};
        auto request = net::readHeaders(s, Clock::now() + std::chrono::seconds(5), serverCancel);
        std::istringstream line(request.first); std::string method, path, version, extra;
        line >> method >> path >> version >> extra;
        if (!extra.empty() || version != "HTTP/1.1" && version != "HTTP/1.0") return;
        if (method != "GET" && method != "HEAD") { respond(s, 405, "Allow: GET, HEAD\r\nContent-Length: 0\r\n", serverCancel); return; }
        std::shared_ptr<File> file;
        { std::lock_guard lock(mutex_); auto found = files_.find(path); if (found != files_.end()) file = found->second; }
        if (!file) { respond(s, 404, "Content-Length: 0\r\n", serverCancel); return; }
        Cancellation cancel{file->generation, 1}; cancel.check();
        auto range = byteRange(method == "GET" && request.headers.contains("range") ? request.headers.at("range") : "", file->size);
        std::string headers = "Accept-Ranges: bytes\r\nContent-Type: " + file->mime +
            "\r\nContent-Length: " + std::to_string(range.length) + "\r\nCache-Control: no-store\r\n";
        if (range.status == 416) headers += "Content-Range: bytes */" + std::to_string(file->size) + "\r\n";
        if (range.status == 206) headers += "Content-Range: bytes " + std::to_string(range.first) + "-" +
            std::to_string(range.first + range.length - 1) + "/" + std::to_string(file->size) + "\r\n";
        if (request.headers.contains("getcontentfeatures.dlna.org"))
            headers += "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0\r\n";
        headers += "transferMode.dlna.org: " + std::string(file->mime.starts_with("image/") ? "Interactive" : "Streaming") + "\r\n";
        respond(s, range.status, headers, cancel);
        if (method == "HEAD" || range.status == 416) return;
        std::array<char, 65536> block;
        uint64_t offset = range.first, remaining = range.length;
        while (remaining) {
            cancel.check(); serverCancel.check();
            DWORD count = DWORD(std::min<uint64_t>(remaining, block.size())), actual{};
            {
                std::lock_guard lock(file->mutex);
                LARGE_INTEGER position{}; position.QuadPart = LONGLONG(offset);
                if (!SetFilePointerEx(file->handle, position, nullptr, FILE_BEGIN) || !ReadFile(file->handle, block.data(), count, &actual, nullptr) || !actual)
                    throw Error(ErrorCode::File, "Media read failed");
            }
            net::send(s, std::string_view(block.data(), actual), Clock::now() + std::chrono::seconds(10), cancel);
            offset += actual; remaining -= actual;
        }
    }
    void acceptLoop() {
        Cancellation cancel{generation_, 1};
        while (!cancel.cancelled()) {
            try {
                net::wait(listener_.get(), false, Clock::now() + std::chrono::seconds(1), cancel);
                sockaddr_in peer{}; int length = sizeof(peer);
                net::Socket client(accept(listener_.get(), reinterpret_cast<sockaddr *>(&peer), &length));
                if (client.get() == INVALID_SOCKET) continue;
                char ip[INET_ADDRSTRLEN]{}; inet_ntop(AF_INET, &peer.sin_addr, ip, sizeof(ip));
                if (ip != route_.receiverAddress) continue;
                net::nonblocking(client.get());
                std::lock_guard lock(mutex_);
                if (clients_.size() < 4) { clients_.push_back(std::move(client)); changed_.notify_one(); }
            } catch (...) {}
        }
    }
    void work() {
        while (generation_->load() == 1) {
            net::Socket client;
            {
                std::unique_lock lock(mutex_);
                changed_.wait(lock, [&] { return generation_->load() != 1 || !clients_.empty(); });
                if (generation_->load() != 1) return;
                client = std::move(clients_.front()); clients_.pop_front();
            }
            try { serve(client.get()); } catch (...) { /* Closing a failed stream is the HTTP failure signal. */ }
        }
    }
  public:
    explicit Server(PublicationRoute route) : route_(std::move(route)), listener_(net::socket(SOCK_STREAM)) {
        auto bindAddress = net::address(route_.localAddress, 0);
        BOOL exclusive = TRUE;
        setsockopt(listener_.get(), SOL_SOCKET, SO_EXCLUSIVEADDRUSE, reinterpret_cast<char *>(&exclusive), sizeof(exclusive));
        if (bind(listener_.get(), reinterpret_cast<sockaddr *>(&bindAddress), sizeof(bindAddress)) || listen(listener_.get(), 8))
            throw Error(ErrorCode::Network, "Cannot publish files on the selected network");
        int length = sizeof(bindAddress); getsockname(listener_.get(), reinterpret_cast<sockaddr *>(&bindAddress), &length);
        port_ = ntohs(bindAddress.sin_port);
        try {
            for (int i = 0; i < 4; ++i) workers_.emplace_back([this] { work(); });
            acceptor_ = std::thread([this] { acceptLoop(); });
        } catch (...) { ++*generation_; changed_.notify_all(); for (auto &w : workers_) w.join(); throw; }
    }
    ~Server() {
        ++*generation_;
        { std::lock_guard lock(mutex_); for (auto &[_, file] : files_) ++*file->generation; clients_.clear(); }
        changed_.notify_all();
        if (acceptor_.joinable()) acceptor_.join();
        for (auto &w : workers_) w.join();
    }
    bool matches(const PublicationRoute &route) const { return route.localAddress == route_.localAddress && route.receiverAddress == route_.receiverAddress; }
    std::pair<std::string, std::string> add(const MediaItem &item) {
        auto file = std::make_shared<File>(); file->mime = item.mime;
        file->handle = CreateFileW(item.path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE, nullptr,
                                   OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_SEQUENTIAL_SCAN, nullptr);
        LARGE_INTEGER size{};
        if (file->handle == INVALID_HANDLE_VALUE || !GetFileSizeEx(file->handle, &size) || size.QuadPart <= 0)
            throw Error(ErrorCode::File, "Cannot read media file");
        file->size = uint64_t(size.QuadPart);
        if (file->size != item.bytes) throw Error(ErrorCode::File, "File changed; remove and add it again");
        unsigned char random[24];
        if (BCryptGenRandom(nullptr, random, sizeof(random), BCRYPT_USE_SYSTEM_PREFERRED_RNG) < 0)
            throw Error(ErrorCode::File, "Cannot create media access token");
        const char *hex = "0123456789abcdef"; std::string path = "/media/";
        for (auto b : random) { path += hex[b >> 4]; path += hex[b & 15]; }
        path += item.kind == Kind::Video ? ".mp4" : item.mime == "image/png" ? ".png" : ".jpg";
        { std::lock_guard lock(mutex_); files_.emplace(path, file); }
        return {path, "http://" + route_.localAddress + ":" + std::to_string(port_) + path};
    }
    void revoke(const std::string &path) {
        std::lock_guard lock(mutex_);
        if (auto i = files_.find(path); i != files_.end()) { ++*i->second->generation; files_.erase(i); }
    }
};
struct Lease : MediaLease {
    std::shared_ptr<Server> server;
    std::string path;
    ~Lease() override { if (server) server->revoke(path); }
};
class Publisher : public IMediaPublisher {
    std::weak_ptr<Server> server_;
  public:
    std::shared_ptr<MediaLease> publish(const MediaItem &item, const PublicationRoute &route, Cancellation c) override {
        c.check(); auto server = server_.lock();
        if (!server || !server->matches(route)) { server = std::make_shared<Server>(route); server_ = server; }
        auto lease = std::make_shared<Lease>(); lease->server = server;
        auto [path, url] = server->add(item); lease->path = std::move(path); lease->url = std::move(url);
        c.check(); return lease;
    }
};
}
std::shared_ptr<IMediaPublisher> makeWindowsPublisher() { return std::make_shared<Publisher>(); }
} // namespace media_sender
