#include "airplay.hpp"
#include <stdexcept>
using namespace castora::airplay;
namespace {
void check(bool result, const char *message) {
    if (!result)
        throw std::runtime_error(message);
}
const std::string root = "mlhls://localhost/item/master.m3u8";
const std::string master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100,CODECS=\"avc1.42E01E\"\nmedia.m3u8\n";
const std::string advert = "#EXTM3U\n#EXTINF:2,\nad.ts\n#EXT-X-ENDLIST\n";
const std::string content = "#EXTM3U\n#YT-EXT-CONDENSED-URL:BASE-URI=\"https://example.test/v\",PREFIX=\"p/"
                            "\",PARAMS=\"sq\"\n#EXTINF:2,\np/1\n";
struct Fixture {
    AdSkip skip;
    std::optional<ResourceRead> pending = ResourceRead{7, root, {}};
    std::string delivered;
    int deliveries = 0;
    Time::time_point now = Time::time_point{} + std::chrono::seconds(1);
    ResourceBackend backend{
        [&] {
            auto read = pending;
            pending.reset();
            return read;
        },
        [&](uint64_t id, const std::string &url, int code, const std::string &range, const std::string &bytes) {
            check(id == 7 && url == root && code == 0 && range.empty(), "preserve original resource identity");
            delivered = bytes;
            ++deliveries;
            return 200;
        },
        {}};
    void begin() {
        skip.reset(true, root);
        check(skip.take(backend, now)->id == 7, "original master requested once");
        check(skip.deliver(7, root, 0, "", master, backend, now) == 200, "hold root for bounded preflight");
    }
    ResourceRead answer(const std::string &bytes) {
        const auto request = skip.take(backend, now);
        check(request.has_value(), "next preflight resource");
        check(skip.deliver(request->id, request->uri, 0, "", bytes, backend, now) == 200, "preflight result");
        return *request;
    }
};
} // namespace
void check_ads() {
    Fixture normal;
    normal.skip.reset(false, root);
    check(normal.skip.take(normal.backend, normal.now)->id == 7, "disabled option forwards original request");
    check(!normal.skip.deliver(7, root, 0, "", advert, normal.backend, normal.now),
          "disabled heuristic leaves normal HLS alone");
    Fixture success;
    success.begin();
    const auto ad = success.answer(advert);
    check(ad.uri == "mlhls://localhost/item/media.m3u8" && success.deliveries == 0,
          "resolve relative variant before playback");
    check(success.skip.position(success.now) == 0, "bounded wire progress after candidate");
    const auto refresh = success.skip.take(success.backend, success.now);
    check(refresh->uri == root && refresh->id != ad.id, "requery root with fresh correlation id");
    check(success.skip.deliver(ad.id, ad.uri, 0, "", advert, success.backend, success.now) == 200,
          "duplicate reply is idempotent");
    check(success.skip.deliver(refresh->id, "mlhls://wrong", 0, "", master, success.backend, success.now) ==
              409,
          "reject mismatched URL");
    const auto changed = master + "# refreshed\n";
    success.skip.deliver(refresh->id, root, 0, "", changed, success.backend, success.now);
    success.answer(content);
    check(success.deliveries == 1 && success.delivered == changed && success.skip.position(success.now) == -1,
          "deliver refreshed content master once");
    Fixture timeout;
    timeout.begin();
    timeout.answer(advert);
    const auto stale = timeout.skip.take(timeout.backend, timeout.now);
    timeout.now += std::chrono::milliseconds(3001);
    timeout.skip.poll(timeout.backend, timeout.now);
    check(timeout.delivered == master && timeout.skip.position(timeout.now) == -1,
          "deadline restores original valid manifest");
    check(timeout.skip.deliver(stale->id, root, 0, "", changed, timeout.backend, timeout.now) == 410,
          "expired refresh cannot replace fallback");
    Fixture cancelled;
    cancelled.begin();
    const auto old = cancelled.skip.take(cancelled.backend, cancelled.now);
    cancelled.skip.reset(true, root);
    check(cancelled.skip.deliver(old->id, old->uri, 0, "", content, cancelled.backend, cancelled.now) == 410 &&
              cancelled.deliveries == 0,
          "new playback generation ignores old results");
    Fixture failed;
    failed.begin();
    const auto request = failed.skip.take(failed.backend, failed.now);
    failed.skip.deliver(request->id, request->uri, 404, "", "", failed.backend, failed.now);
    check(failed.delivered == master, "sender error restores original playlist");
    Fixture bounded;
    bounded.begin();
    for (int i = 0; i < 20 && !bounded.deliveries; ++i)
        bounded.answer(i % 2 ? master : advert);
    check(bounded.deliveries == 1 && bounded.delivered == master,
          "bound refresh count even when clock does not advance");
}
