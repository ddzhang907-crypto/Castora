#include "wire.h"
#include "net.h"
#include <algorithm>
#include <condition_variable>
#include <mutex>
#include <thread>

namespace dlna_sender {
using namespace media_sender;
namespace {
using Clock = std::chrono::steady_clock;
class Discovery : public IRendererDiscovery {
    mutable std::mutex mutex_;
    std::condition_variable changed_;
    DiscoverySnapshot view_;
    struct Entry { Renderer renderer; Clock::time_point expires; };
    std::map<std::string, Entry> entries_;
    std::shared_ptr<std::atomic<uint64_t>> generation_ = std::make_shared<std::atomic<uint64_t>>(1);
    bool quitting_{}, requested_{true};
    std::thread worker_;
    void publish() {
        std::lock_guard lock(mutex_);
        std::vector<Renderer> devices;
        for (auto it = entries_.begin(); it != entries_.end();) {
            if (it->second.expires < Clock::now()) { it = entries_.erase(it); continue; }
            auto renderer = it++->second.renderer;
            auto existing = std::find_if(devices.begin(), devices.end(), [&](auto &d) { return d.id == renderer.id; });
            if (existing == devices.end()) {
                renderer.route = std::make_shared<Route>(routeOf(renderer)); devices.push_back(renderer);
            } else {
                auto route = std::make_shared<Route>(routeOf(*existing));
                route->alternatives.push_back(std::dynamic_pointer_cast<const Route>(renderer.route)); existing->route = route;
            }
        }
        // Stable UDN ordering avoids moving the selected row as replies arrive.
        auto rank = [&](const Renderer &r) { return std::find_if(view_.devices.begin(), view_.devices.end(), [&](auto &d) { return d.id == r.id; }) - view_.devices.begin(); };
        std::stable_sort(devices.begin(), devices.end(), [&](auto &a, auto &b) { return rank(a) < rank(b); });
        view_.devices = std::move(devices);
    }
    void scan(Cancellation c) {
        struct Probe { net::Socket socket; std::string local; };
        std::vector<Probe> probes;
        auto multicast = net::address("239.255.255.250", 1900);
        const std::string search = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n";
        for (auto &local : net::interfaces()) {
            try {
                auto socket = net::socket(SOCK_DGRAM); auto bound = net::address(local, 0);
                if (bind(socket.get(), reinterpret_cast<sockaddr *>(&bound), sizeof(bound))) continue;
                DWORD ttl = 2;
                setsockopt(socket.get(), IPPROTO_IP, IP_MULTICAST_IF, reinterpret_cast<char *>(&bound.sin_addr), sizeof(bound.sin_addr));
                setsockopt(socket.get(), IPPROTO_IP, IP_MULTICAST_TTL, reinterpret_cast<char *>(&ttl), sizeof(ttl));
                sendto(socket.get(), search.data(), int(search.size()), 0, reinterpret_cast<sockaddr *>(&multicast), sizeof(multicast));
                probes.push_back({std::move(socket), local});
            } catch (...) {}
        }
        if (probes.empty()) throw Error(ErrorCode::Network, "No usable LAN IPv4 interface");
        auto end = Clock::now() + std::chrono::seconds(4);
        std::map<std::string, std::pair<std::string, std::string>> descriptions;
        while (Clock::now() < end) {
            c.check(); fd_set ready; FD_ZERO(&ready);
            for (auto &p : probes) if (ready.fd_count < FD_SETSIZE) FD_SET(p.socket.get(), &ready);
            timeval timeout{0, 100000}; if (select(0, &ready, nullptr, nullptr, &timeout) <= 0) continue;
            for (auto &p : probes) if (FD_ISSET(p.socket.get(), &ready)) {
                char buffer[8192]; sockaddr_in peer{}; int length = sizeof(peer);
                int n = recvfrom(p.socket.get(), buffer, sizeof(buffer), 0, reinterpret_cast<sockaddr *>(&peer), &length);
                if (n <= 0) continue;
                try {
                    auto message = net::parseHeaders(std::string(buffer, size_t(n)));
                    if (message.first != "HTTP/1.1 200 OK" || !message.headers.contains("location")) continue;
                    auto url = message.headers.at("location"); auto u = net::parseUrl(url);
                    char ip[INET_ADDRSTRLEN]{}; inet_ntop(AF_INET, &peer.sin_addr, ip, sizeof(ip));
                    if (u.host != ip || descriptions.size() >= 32) continue;
                    descriptions[url + "@" + p.local] = {url, p.local};
                } catch (...) {}
            }
        }
        for (auto &[_, endpoint] : descriptions) {
            c.check();
            try {
                auto renderer = describe(endpoint.first, endpoint.second, c);
                entries_[renderer.id + "@" + endpoint.second] = {renderer, Clock::now() + std::chrono::seconds(90)};
                publish();
            } catch (...) { c.check(); }
        }
        publish();
    }
    void run() {
        for (;;) {
            uint64_t gen;
            {
                std::unique_lock lock(mutex_);
                changed_.wait_for(lock, std::chrono::seconds(30), [&] { return requested_ || quitting_; });
                if (quitting_) return;
                requested_ = false; view_.searching = true; view_.error.clear(); gen = generation_->load();
            }
            Cancellation c{generation_, gen};
            try { scan(c); } catch (const std::exception &e) { std::lock_guard lock(mutex_); if (!c.cancelled()) view_.error = e.what(); }
            std::lock_guard lock(mutex_); if (!c.cancelled()) view_.searching = false;
        }
    }
  public:
    Discovery() : worker_([this] { run(); }) {}
    ~Discovery() override {
        { std::lock_guard lock(mutex_); quitting_ = true; ++*generation_; }
        changed_.notify_all(); worker_.join();
    }
    void refresh() override { std::lock_guard lock(mutex_); requested_ = true; ++*generation_; changed_.notify_all(); }
    DiscoverySnapshot snapshot() const override { std::lock_guard lock(mutex_); return view_; }
};
}
std::shared_ptr<IRendererDiscovery> makeWindowsDiscovery() { return std::make_shared<Discovery>(); }
} // namespace dlna_sender
