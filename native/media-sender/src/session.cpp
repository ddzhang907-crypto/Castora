#include "media_sender/session.h"
#include <algorithm>
#include <condition_variable>
#include <deque>
#include <functional>
#include <mutex>
#include <thread>

namespace media_sender {
using Clock = std::chrono::steady_clock;
struct MediaCastSession::Impl {
    std::shared_ptr<IRendererControl> control;
    std::shared_ptr<IMediaPublisher> publisher;
    std::shared_ptr<IMediaCatalog> catalog;
    mutable std::mutex mutex;
    std::condition_variable changed;
    MediaCastSnapshot view;
    struct Work { uint64_t generation; std::function<void(Cancellation)> run; };
    std::deque<Work> queue;
    std::shared_ptr<std::atomic<uint64_t>> generation = std::make_shared<std::atomic<uint64_t>>(1);
    bool quitting{};
    uint64_t nextId{1};
    std::shared_ptr<MediaLease> lease;
    std::deque<std::pair<Clock::time_point, std::shared_ptr<MediaLease>>> retired;
    Clock::time_point pollAt{}, slideAt{}, preparingAt{};
    bool slideArmed{};
    Cancellation running;
    int failures{};
    std::thread worker;

    Impl(std::shared_ptr<IRendererControl> c, std::shared_ptr<IMediaPublisher> p,
         std::shared_ptr<IMediaCatalog> m) : control(std::move(c)), publisher(std::move(p)), catalog(std::move(m)) {
        worker = std::thread([this] { run(); });
    }
    ~Impl() {
        { std::lock_guard lock(mutex); quitting = true; ++*generation; queue.clear(); }
        changed.notify_all();
        worker.join();
    }
    MediaCastSnapshot snapshot() const { std::lock_guard lock(mutex); return view; }
    template<class F> void update(F f) {
        std::lock_guard lock(mutex);
        if (running.cancelled()) return;
        f(view); ++view.revision;
    }
    void submit(std::function<void(Cancellation)> fn, bool replace = false, State pending = State::Idle) {
        std::lock_guard lock(mutex);
        if (quitting) return;
        if (replace) {
            ++*generation;
            queue.clear();
            view.importing = false;
            view.state = pending;
            ++view.revision;
        } else if (queue.size() >= 64) {
            view.errorCode = ErrorCode::Busy; view.error = "Command queue is full"; ++view.revision; return;
        }
        queue.push_back({generation->load(), std::move(fn)});
        changed.notify_all();
    }
    void release() { lease.reset(); retired.clear(); slideArmed = false; }
    void fail(ErrorCode code, const std::string &text) {
        release();
        update([&](auto &s) { s.state = State::Failed; s.slideshow = false; s.errorCode = code; s.error = text; });
    }
    MediaItem item(uint64_t id) {
        auto s = snapshot();
        for (auto &list : {&s.videos, &s.images})
            for (auto &m : *list) if (m.id == id) return m;
        throw Error(ErrorCode::File, "Media item no longer exists");
    }
    void begin(Renderer renderer, uint64_t id, Cancellation cancel) {
        auto media = item(id);
        auto current = snapshot();
        if (lease && current.renderer.id != renderer.id)
            throw Error(ErrorCode::Busy, "Stop before selecting another renderer");
        update([&](auto &s) {
            s.state = State::Preparing; s.renderer = renderer; s.currentId = id; s.kind = media.kind;
            s.remote = {}; s.errorCode = ErrorCode::None; s.error.clear();
        });
        auto nextLease = publisher->publish(media, control->route(renderer), cancel);
        cancel.check();
        // Retain the previous resource while the renderer is switching requests.
        if (lease) retired.emplace_back(Clock::now() + std::chrono::seconds(10), std::move(lease));
        lease = std::move(nextLease);
        while (retired.size() > 2) retired.pop_front();
        // Own the lease before sending SetURI: cancellation may arrive after the
        // receiver accepts it, so Stop must still clean up that partial start.
        control->setMedia(renderer, media, lease->url, cancel);
        cancel.check();
        control->play(renderer, cancel);
        cancel.check();
        slideArmed = false; failures = 0;
        preparingAt = Clock::now(); pollAt = Clock::now();
    }
    void advance(int direction, Cancellation cancel) {
        auto s = snapshot();
        auto &list = s.kind == Kind::Video ? s.videos : s.images;
        auto found = std::find_if(list.begin(), list.end(), [&](const auto &m) { return m.id == s.currentId; });
        if (found == list.end() || list.empty()) return;
        auto index = int(found - list.begin()) + direction;
        if (index < 0 || index >= int(list.size())) {
            if (!s.loop || s.kind != Kind::Image) {
                update([](auto &v) { v.slideshow = false; }); slideArmed = false; return;
            }
            index = index < 0 ? int(list.size()) - 1 : 0;
        }
        begin(s.renderer, list[size_t(index)].id, cancel);
    }
    void poll(Cancellation cancel) {
        auto s = snapshot();
        if (!lease || !s.active() || s.state == State::Stopping) return;
        try {
            auto remote = control->query(s.renderer, cancel);
            cancel.check();
            if (!remote.uri.empty() && remote.uri != lease->url) {
                bool old = std::any_of(retired.begin(), retired.end(), [&](const auto &r) { return r.second->url == remote.uri; });
                if (s.state == State::Preparing && old && Clock::now() - preparingAt < std::chrono::seconds(10)) return;
                fail(ErrorCode::Replaced, "Receiver media was replaced by another controller"); return;
            }
            if (s.state == State::Preparing && remote.state == State::Stopped && Clock::now() - preparingAt < std::chrono::seconds(15)) return;
            if (s.state == State::Preparing && (remote.state == State::Preparing || remote.uri.empty()) &&
                Clock::now() - preparingAt >= std::chrono::seconds(15))
                throw Error(ErrorCode::Receiver, "Receiver did not start playback within 15 seconds");
            update([&](auto &v) { v.remote = remote; v.state = remote.state; v.error.clear(); v.errorCode = ErrorCode::None; });
            failures = 0;
            if (remote.uri == lease->url && remote.state != State::Preparing) retired.clear();
            if (s.kind == Kind::Image && s.slideshow && remote.state == State::Playing && !slideArmed) {
                slideAt = Clock::now() + std::chrono::seconds(s.intervalSeconds); slideArmed = true;
            }
            if (remote.state != State::Playing) slideArmed = false;
        } catch (const Error &e) {
            if (cancel.cancelled()) return;
            if (e.code != ErrorCode::Network || ++failures >= 3) throw;
            update([&](auto &v) { v.errorCode = e.code; v.error = e.what(); });
        }
    }
    void run() {
        for (;;) {
            Work work{};
            {
                std::unique_lock lock(mutex);
                changed.wait_for(lock, std::chrono::milliseconds(100), [&] { return quitting || !queue.empty(); });
                if (quitting) break;
                if (!queue.empty()) { work = std::move(queue.front()); queue.pop_front(); }
                else work.generation = generation->load();
            }
            Cancellation cancel{generation, work.generation};
            running = cancel;
            if (cancel.cancelled()) continue;
            try {
                if (work.run) work.run(cancel);
                cancel.check();
                auto now = Clock::now();
                while (!retired.empty() && retired.front().first <= now) retired.pop_front();
                if (now >= pollAt) {
                    pollAt = now + std::chrono::seconds(snapshot().state == State::Playing && snapshot().kind == Kind::Video ? 1 : 2);
                    poll(cancel);
                }
                if (slideArmed && snapshot().slideshow && now >= slideAt) { slideArmed = false; advance(1, cancel); }
            } catch (const Error &e) {
                if (!cancel.cancelled()) fail(e.code, e.what());
            } catch (const std::exception &e) {
                if (!cancel.cancelled()) fail(ErrorCode::Receiver, e.what());
            }
        }
        auto s = snapshot();
        if (lease) { try { control->stop(s.renderer, {}); } catch (...) {} }
        release();
    }
};
MediaCastSession::MediaCastSession(std::shared_ptr<IRendererControl> c, std::shared_ptr<IMediaPublisher> p,
                                 std::shared_ptr<IMediaCatalog> m) : impl_(std::make_unique<Impl>(std::move(c), std::move(p), std::move(m))) {}
MediaCastSession::~MediaCastSession() = default;
MediaCastSnapshot MediaCastSession::snapshot() const { return impl_->snapshot(); }
void MediaCastSession::addFiles(std::vector<std::filesystem::path> paths, Kind kind) {
    if (paths.empty()) return;
    impl_->submit([p = impl_.get(), paths = std::move(paths), kind](Cancellation c) {
        p->update([](auto &s) { s.importing = true; s.importError.clear(); });
        for (const auto &path : paths) {
            c.check();
            auto s = p->snapshot();
            const auto &list = kind == Kind::Video ? s.videos : s.images;
            if (list.size() >= 256) { p->update([](auto &v) { v.importError = "Each list supports up to 256 files"; }); break; }
            if (std::any_of(list.begin(), list.end(), [&](const auto &m) { return m.path == path; })) continue;
            try {
                auto m = p->catalog->inspect(path, kind, c); c.check(); m.id = p->nextId++;
                p->update([&](auto &v) { (kind == Kind::Video ? v.videos : v.images).push_back(std::move(m)); });
            } catch (const std::exception &e) { c.check(); p->update([&](auto &v) { v.importError = e.what(); }); }
        }
        p->update([](auto &s) { s.importing = false; });
    });
}
void MediaCastSession::remove(uint64_t id) {
    impl_->submit([p = impl_.get(), id](Cancellation) { p->update([&](auto &s) {
        if (s.active() && s.currentId == id) return;
        for (auto *list : {&s.videos, &s.images}) std::erase_if(*list, [&](auto &m) { return m.id == id; });
    }); });
}
void MediaCastSession::start(Renderer r, uint64_t id) {
    impl_->submit([p = impl_.get(), r = std::move(r), id](Cancellation c) { p->begin(r, id, c); }, true, State::Preparing);
}
void MediaCastSession::next(int direction) {
    impl_->submit([p = impl_.get(), direction](Cancellation c) { if (p->lease) p->advance(direction < 0 ? -1 : 1, c); });
}
void MediaCastSession::playPause() {
    impl_->submit([p = impl_.get()](Cancellation c) {
        auto s = p->snapshot(); if (!p->lease || s.kind != Kind::Video) return;
        if (s.state == State::Playing && s.remote.canPause) p->control->pause(s.renderer, c);
        else if (s.state == State::Paused) p->control->play(s.renderer, c);
        else if (s.state == State::Stopped) p->begin(s.renderer, s.currentId, c);
        p->pollAt = Clock::now();
    });
}
void MediaCastSession::seek(int64_t position) {
    impl_->submit([p = impl_.get(), position](Cancellation c) {
        auto s = p->snapshot();
        if (p->lease && s.remote.canSeek && position >= 0 && position <= s.remote.durationMs)
            p->control->seek(s.renderer, position, c);
        p->pollAt = Clock::now();
    });
}
void MediaCastSession::volume(int value) {
    impl_->submit([p = impl_.get(), value](Cancellation c) { auto s = p->snapshot();
        if (p->lease && s.remote.canVolume) p->control->volume(s.renderer, std::clamp(value, 0, 100), c);
        p->pollAt = Clock::now();
    });
}
void MediaCastSession::mute(bool value) {
    impl_->submit([p = impl_.get(), value](Cancellation c) { auto s = p->snapshot();
        if (p->lease && s.remote.canMute) p->control->mute(s.renderer, value, c);
        p->pollAt = Clock::now();
    });
}
void MediaCastSession::slideshow(bool enabled, int seconds, bool loop) {
    impl_->submit([p = impl_.get(), enabled, seconds, loop](Cancellation) {
        p->slideArmed = false;
        p->update([&](auto &s) { s.slideshow = enabled && s.kind == Kind::Image && s.active();
            s.intervalSeconds = seconds == 3 || seconds == 10 ? seconds : 5; s.loop = loop; });
        p->pollAt = Clock::now();
    });
}
void MediaCastSession::stop() {
    impl_->submit([p = impl_.get()](Cancellation c) {
        std::string error;
        auto s = p->snapshot();
        if (p->lease && s.renderer.route) { try { p->control->stop(s.renderer, c); } catch (const std::exception &e) { error = e.what(); } }
        p->release();
        p->update([&](auto &v) { v.state = State::Idle; v.slideshow = false; v.remote = {};
            v.error = error; v.errorCode = error.empty() ? ErrorCode::None : ErrorCode::Network; });
    }, true, State::Stopping);
}
} // namespace media_sender
