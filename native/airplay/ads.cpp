#include "airplay.hpp"
#include "hls.hpp"
#include <algorithm>
#include <sstream>

namespace castora::airplay {
namespace {
std::string resolve(const std::string &base, const std::string &reference) {
    if (reference.empty() || reference.size() > 4096 || reference.find_first_of(" \t\r\n\\") != reference.npos)
        return {};
    auto scheme = base.find("://");
    if (scheme == base.npos)
        return {};
    if (reference.find("://") != reference.npos) {
        for (const char *prefix : {"http://", "https://", "mlhls://", "nfhls://"})
            if (reference.rfind(prefix, 0) == 0)
                return reference;
        return {};
    }
    if (reference.rfind("//", 0) == 0)
        return base.substr(0, scheme + 1) + reference;
    auto path = base.find('/', scheme + 3);
    auto origin = base.substr(0, path);
    auto parent = path == base.npos ? "/" : base.substr(path, base.find_first_of("?#", path) - path);
    parent = parent.substr(0, parent.rfind('/') + 1);
    auto raw = reference.front() == '/' ? reference : parent + reference;
    const auto query = raw.find_first_of("?#");
    std::vector<std::string> segments;
    std::istringstream parts(raw.substr(0, query));
    std::string part, result = origin;
    while (std::getline(parts, part, '/')) {
        if (part == "..") {
            if (!segments.empty())
                segments.pop_back();
        } else if (!part.empty() && part != ".")
            segments.push_back(part);
    }
    for (const auto &segment : segments)
        result += "/" + segment;
    if (query != raw.npos)
        result += raw.substr(query);
    return result.size() <= 4096 ? result : std::string{};
}
struct Manifest {
    bool valid = false, master = false, condensed = false;
    std::vector<std::string> children;
};
Manifest inspectManifest(const std::string &url, const std::string &body) {
    Manifest result;
    if (body.size() > 1024 * 1024 || body.rfind("#EXTM3U", 0) != 0 || body.find('\0') != body.npos)
        return result;
    std::string expanded;
    if (!expand_hls_playlist(body, expanded))
        return result;
    result.condensed = !expanded.empty();
    bool segment = false, duration = false, variant = false, choose = false;
    std::istringstream lines(body);
    std::string line;
    while (std::getline(lines, line)) {
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        if (line.size() > 16384)
            return {};
        if (line.rfind("#EXTINF:", 0) == 0)
            duration = true;
        if (line.rfind("#EXT-X-STREAM-INF:", 0) == 0) {
            if (variant)
                return {};
            result.master = variant = true;
            choose =
                result.children.empty() && (line.find("CODECS=") == line.npos ||
                                            line.find("avc1") != line.npos || line.find("avc3") != line.npos);
        } else if (!line.empty() && line.front() != '#') {
            if (variant) {
                if (choose) {
                    auto child = resolve(url, line);
                    if (child.empty() || child == url)
                        return {};
                    result.children.push_back(child);
                }
                variant = false;
            } else
                segment = true;
        }
    }
    result.valid = !variant && (result.master ? !result.children.empty() : segment && duration);
    return result;
}
} // namespace
void AdSkip::reset(bool enabled, std::string root) {
    root_ = std::move(root);
    original_.clear();
    refreshed_.clear();
    completed_.clear();
    held_.reset();
    request_.reset();
    enabled_ = enabled;
    sent_ = skipping_ = false;
    attempts_ = 0;
    deadline_ = started_ = {};
}
void AdSkip::fetch(std::string url) {
    request_ = ResourceRead{next_++, std::move(url), {}};
    sent_ = false;
    ++attempts_;
}
void AdSkip::finish(const ResourceBackend &backend, bool useRefreshed) {
    if (held_ && !original_.empty() && backend.deliver)
        backend.deliver(held_->id, held_->uri, originalCode_, {}, useRefreshed ? refreshed_ : original_);
    enabled_ = skipping_ = false;
    held_.reset();
    request_.reset();
    original_.clear();
    refreshed_.clear();
}
void AdSkip::poll(const ResourceBackend &backend, Time::time_point now) {
    if (held_ && !original_.empty() && now >= deadline_)
        finish(backend, false);
}
int64_t AdSkip::position(Time::time_point now) const {
    return skipping_ && now < deadline_
               ? std::chrono::duration_cast<std::chrono::milliseconds>(now - started_).count()
               : -1;
}
std::optional<ResourceRead> AdSkip::take(const ResourceBackend &backend, Time::time_point now) {
    poll(backend, now);
    if (request_) {
        if (sent_)
            return {};
        sent_ = true;
        return request_;
    }
    if (!backend.take)
        return {};
    auto next = backend.take();
    if (next && enabled_ && !held_ && next->uri == root_ && next->range.empty())
        held_ = next;
    return next;
}
void AdSkip::inspect(const std::string &url, const std::string &data, const ResourceBackend &backend,
                     Time::time_point now) {
    const auto manifest = inspectManifest(url, data);
    if (!manifest.valid) {
        finish(backend, false);
        return;
    }
    if (manifest.master) {
        if (url != root_) {
            finish(backend, false);
            return;
        }
        refreshed_ = data;
        fetch(manifest.children.front());
    } else if (manifest.condensed) {
        if (url == root_)
            refreshed_ = data;
        finish(backend, true);
    } else if (attempts_ >= 16 || now >= deadline_) {
        finish(backend, false);
    } else {
        if (!skipping_) {
            skipping_ = true;
            started_ = now;
        }
        fetch(root_);
    }
}
std::optional<int> AdSkip::deliver(uint64_t id, const std::string &url, int code, const std::string &range,
                                   const std::string &data, const ResourceBackend &backend,
                                   Time::time_point now) {
    poll(backend, now);
    for (const auto &done : completed_)
        if (done.first == id)
            return done.second == url ? 200 : 409;
    if (held_ && held_->id == id && original_.empty()) {
        if (held_->uri != url)
            return 409;
        if (!range.empty() || (code != 0 && code != 200) || !inspectManifest(url, data).valid) {
            held_.reset();
            enabled_ = false;
            return {};
        }
        original_ = data;
        originalCode_ = code;
        deadline_ = now + std::chrono::seconds(3);
        completed_.emplace_back(id, url);
        inspect(url, data, backend, now);
        return 200;
    }
    if (!request_ || request_->id != id)
        return id >= (uint64_t(1) << 62) ? std::optional<int>(410) : std::nullopt;
    if (!sent_ || request_->uri != url)
        return 409;
    completed_.emplace_back(id, url);
    if (completed_.size() > 24)
        completed_.pop_front();
    request_.reset();
    if ((code != 0 && code != 200) || !range.empty())
        finish(backend, false);
    else
        inspect(url, data, backend, now);
    return 200;
}
} // namespace castora::airplay
