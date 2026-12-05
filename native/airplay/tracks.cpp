#include "tracks.hpp"
#include "alac.hpp"
#include "fairplay.hpp"
#include <algorithm>
#include <array>

namespace castora::airplay {
using namespace net;
namespace {
using V = plist::Value;
constexpr size_t maxFrame = 4 * 1024 * 1024;
uint64_t le(const char *p, size_t w) {
    uint64_t n = 0;
    while (w)
        n = (n << 8) | static_cast<uint8_t>(p[--w]);
    return n;
}
uint32_t be(const char *p, size_t w) {
    uint32_t n = 0;
    while (w--)
        n = (n << 8) | static_cast<uint8_t>(*p++);
    return n;
}
uint64_t number(const V &v, const char *k, uint64_t fallback = 0) {
    auto p = v.get(k);
    return p && p->kind == V::Integer ? p->integer : fallback;
}
const std::string startCode("\0\0\0\1", 4);
bool configuration(const std::string &data, int &nalWidth, std::string &annex) {
    if (data.size() < 7 || data[0] != 1)
        return false;
    nalWidth = (static_cast<unsigned char>(data[4]) & 3) + 1;
    size_t pos = 6;
    unsigned count = static_cast<unsigned char>(data[5]) & 31;
    for (int pass = 0; pass < 2; pass++) {
        if (pass) {
            if (pos >= data.size())
                return false;
            count = static_cast<unsigned char>(data[pos++]);
        }
        if (!count)
            return false;
        for (unsigned i = 0; i < count; i++) {
            if (pos + 2 > data.size())
                return false;
            size_t n = be(data.data() + pos, 2);
            pos += 2;
            if (!n || n > data.size() - pos)
                return false;
            if ((static_cast<unsigned char>(data[pos]) & 31) != (pass ? 8 : 7))
                return false;
            annex += startCode;
            annex.append(data, pos, n);
            pos += n;
        }
    }
    return true;
}
} // namespace
bool Tracks::setMediaKey(const std::string &keyIv) {
    if (keyIv.size() != 32 || (any() && keyIv != mediaKeyIv_)) return false;
    mediaKeyIv_ = keyIv;
    return true;
}
Reply Tracks::configure(const V &streams, const std::string &ip, const LiveBackend &live, bool secure,
                        const Crypto &crypto) {
    if (!live.sample || !live.open)
        return {501};
    if (streams.kind != V::Array || streams.array.empty() || streams.array.size() > 2)
        return {400};
    bool wantVideo = false, wantAudio = false;
    std::string networkKey = audioKey_;
    uint64_t id = mirrorId_;
    int ct = ct_, rate = rate_, channels = channels_;
    int frames = samplesPerFrame_;
    uint16_t resend = resendPort_;
    int pt = payloadType_;
    for (const auto &s : streams.array) {
        if (s.kind != V::Dict || s.get("ekey") || s.get("eiv") || number(s, "et") != 0)
            return {461};
        const auto type = number(s, "type");
        if (auto key = s.get("shk")) {
            if (!secure || !mediaKeyIv_.empty() || type != 96 || key->kind != V::Data || key->bytes.size() != 32)
                return {461};
            if (audio() && key->bytes != audioKey_)
                return {455};
            networkKey = key->bytes;
        } else if (type == 96 && audio() && !audioKey_.empty())
            return {455};
        if (type == 110) {
            const auto connectionId = s.get("streamConnectionID");
            if (wantVideo || !connectionId || connectionId->kind != V::Integer)
                return {400};
            id = connectionId->integer;
            if (mirror() && id != mirrorId_)
                return {455};
            wantVideo = true;
        } else if (type == 96) {
            if (wantAudio)
                return {400};
            wantAudio = true;
            auto compression = number(s, "ct", 2);
            if (compression != 1 && compression != 2 && compression != 4 && compression != 8)
                return {415};
            const auto hz = number(s, "sampleRate", number(s, "sr", 44100)), ch = number(s, "channels", 2);
            if ((hz != 44100 && hz != 48000) || (ch != 1 && ch != 2))
                return {415};
            ct = static_cast<int>(compression);
            rate = static_cast<int>(hz);
            channels = static_cast<int>(ch);
            auto frameSize = number(s, "spf", ct == 4 ? 1024 : ct == 8 ? 480 : 352);
            if (frameSize == 0 || frameSize > 4096)
                return {415};
            frames = static_cast<int>(frameSize);
            auto remoteControl = number(s, "controlPort"), payload = number(s, "payloadType", 96);
            if ((remoteControl && remoteControl < 1024) || remoteControl > 65535 || payload < 96 ||
                payload > 127)
                return {400};
            resend = static_cast<uint16_t>(remoteControl);
            pt = static_cast<int>(payload);
            if (audio() && (ct != ct_ || rate != rate_ || channels != channels_ || frames != samplesPerFrame_))
                return {455};
        } else
            return {461};
    }
    Fd videoFd, audioFd, controlFd;
    uint16_t vp = 0, ap = 0, cp = 0;
    if (wantVideo && !mirror()) {
        std::string cipher;
        if (!mediaKeyIv_.empty()) {
            if (!crypto) return {503};
            auto key = crypto(Primitive::Sha512, "AirPlayStreamKey" + std::to_string(id) + mediaKeyIv_.substr(0, 16), {});
            auto iv = crypto(Primitive::Sha512, "AirPlayStreamIV" + std::to_string(id) + mediaKeyIv_.substr(0, 16), {});
            if (key.size() != 64 || iv.size() != 64) return {503};
            cipher = key.substr(0, 16) + iv.substr(0, 16);
        }
        videoFd = endpoint(ip, SOCK_STREAM, vp);
        if (videoFd.s == invalid)
            return {503};
        mirrorKeyIv_ = std::move(cipher);
        videoOffset_ = 0;
    }
    if (wantAudio && !audio()) {
        audioFd = endpoint(ip, SOCK_DGRAM, ap);
        controlFd = endpoint(ip, SOCK_DGRAM, cp);
        if (audioFd.s == invalid || controlFd.s == invalid)
            return {503};
    }
    if (videoFd.s != invalid) {
        if (recording)
            stop(live);
        mirrorListen_ = std::move(videoFd);
        mirrorPort_ = vp;
        mirrorId_ = id;
    }
    if (audioFd.s != invalid) {
        audio_ = std::move(audioFd);
        audioControl_ = std::move(controlFd);
        audioPort_ = ap;
        audioControlPort_ = cp;
        ct_ = ct;
        rate_ = rate;
        channels_ = channels;
        samplesPerFrame_ = frames;
        audioKey_ = std::move(networkKey);
        resendPort_ = resend;
        payloadType_ = pt;
    }
    std::vector<V> result;
    for (const auto &s : streams.array) {
        if (number(s, "type") == 110)
            result.push_back(V::dict({{"type", V::num(110)}, {"dataPort", V::num(mirrorPort_)}}));
        else
            result.push_back(V::dict({{"type", V::num(96)},
                                      {"dataPort", V::num(audioPort_)},
                                      {"controlPort", V::num(audioControlPort_)}}));
    }
    return {200, plist::encode(V::dict({{"streams", V::list(std::move(result))}})),
            "application/x-apple-binary-plist"};
}
int Tracks::start(const LiveBackend &live) {
    if (!any() || !live.open)
        return 455;
    if (recording || (audioYielded_ && !mirror()))
        return 200;
    int status = live.open(mirror());
    recording = status == 200;
    return status;
}
void Tracks::yieldAudio() {
    // The URL renderer now owns playback. Keep this track's control socket usable until teardown.
    recording = false;
    audioYielded_ = true;
    reorder_.clear();
    reorderBytes_ = 0;
    gapSince_ = {};
}
void Tracks::stop(const LiveBackend &live) {
    if (recording && live.stop)
        live.stop();
    recording = false;
}
void Tracks::remove(uint64_t type, const LiveBackend &live) {
    if (type == 110 && mirror()) {
        stop(live);
        mirror_ = Fd{};
        mirrorListen_ = Fd{};
        records_.clear();
        config_.clear();
        std::fill(mirrorKeyIv_.begin(), mirrorKeyIv_.end(), 0);
        mirrorKeyIv_.clear();
        videoOffset_ = 0;
    }
    if (type == 96 && audio()) {
        audioYielded_ = false;
        std::fill(audioKey_.begin(), audioKey_.end(), 0);
        audioKey_.clear();
        audio_ = Fd{};
        audioControl_ = Fd{};
        haveRtp_ = false;
        reorder_.clear();
        reorderBytes_ = 0;
        gapSince_ = {};
    }
    if (!any())
        stop(live);
}
void Tracks::flush(const LiveBackend &live) {
    if (recording && live.flush)
        live.flush();
    haveRtp_ = false;
    reorder_.clear();
    reorderBytes_ = 0;
    gapSince_ = {};
}
void Tracks::watch(fd_set &r, Socket &top) const {
    for (auto fd : {mirrorListen_.s, mirror_.s, audio_.s, audioControl_.s})
        if (fd != invalid) {
            FD_SET(fd, &r);
            top = std::max(top, fd);
        }
}
bool Tracks::videoIn(const char *bytes, size_t n, const LiveBackend &live, const Crypto &crypto) {
    records_.append(bytes, n);
    size_t p = 0;
    while (records_.size() - p >= 128) {
        const char *h = records_.data() + p;
        size_t len = static_cast<size_t>(le(h, 4));
        if (len > maxFrame)
            return false;
        if (records_.size() - p - 128 < len)
            break;
        const auto type = static_cast<uint8_t>(h[4]);
        const char *payload = h + 128;
        uint64_t stamp = le(h + 8, 8);
        int64_t pts = static_cast<int64_t>((stamp >> 32) * 1000000 + ((stamp & 0xffffffff) * 1000000 >> 32));
        if (type == 1) {
            std::string annex;
            if (len > 65536 || !configuration(std::string(payload, len), nalWidth_, annex))
                return false;
            config_ = std::move(annex);
            if (start(live) != 200 ||
                !live.sample(SampleFormat::AvcConfig, config_.data(), config_.size(), pts, 0, 0))
                return false;
        } else if (type == 0) {
            std::string plain;
            if (!mirrorKeyIv_.empty()) {
                plain.assign(payload, len);
                if (!mirror_decrypt(crypto, mirrorKeyIv_, videoOffset_, plain)) return false;
                payload = plain.data();
            }
            if (config_.empty() || start(live) != 200)
                return false;
            std::string frame;
            size_t at = 0;
            while (at < len) {
                if (len - at < static_cast<size_t>(nalWidth_))
                    return false;
                auto size = be(payload + at, nalWidth_);
                at += nalWidth_;
                if (!size || size > len - at || frame.size() + 4 + size > maxFrame)
                    return false;
                frame += startCode;
                frame.append(payload + at, size);
                at += size;
            }
            if (!frame.empty() && !live.sample(SampleFormat::Avc, frame.data(), frame.size(), pts, 0, 0))
                return false;
        }
        p += 128 + len;
    }
    if (p)
        records_.erase(0, p);
    return records_.size() <= maxFrame + 128;
}
bool Tracks::audioIn(char *bytes, size_t len, const LiveBackend &live) {
    if (len < 12 || (static_cast<uint8_t>(bytes[0]) >> 6) != 2)
        return true;
    size_t header = 12 + 4 * (static_cast<uint8_t>(bytes[0]) & 15);
    if (header > len)
        return true;
    if (bytes[0] & 0x10) {
        if (len - header < 4)
            return true;
        header += 4 + 4 * be(bytes + header + 2, 2);
    }
    if (bytes[0] & 0x20) {
        size_t pad = static_cast<uint8_t>(bytes[len - 1]);
        if (!pad || pad > len)
            return true;
        len -= pad;
    }
    if (header >= len)
        return true;
    auto seq = static_cast<uint16_t>(be(bytes + 2, 2));
    auto timestamp = be(bytes + 4, 4);
    if (haveRtp_ && static_cast<int16_t>(seq - expectedSeq_) < 0)
        return true;
    if (!haveRtp_)
        extendedRtp_ = 0;
    else
        extendedRtp_ += static_cast<uint32_t>(timestamp - lastRtp_);
    lastRtp_ = timestamp;
    haveRtp_ = true;
    expectedSeq_ = static_cast<uint16_t>(seq + 1);
    if (start(live) != 200)
        return false;
    char *data = bytes + header;
    size_t size = len - header;
    if (ct_ == 2) {
        std::string decoded;
        if (!alac_pcm16(data, size, samplesPerFrame_, channels_, decoded))
            return true;
        return live.sample(SampleFormat::Pcm16, decoded.data(), decoded.size(),
                           static_cast<int64_t>(extendedRtp_ * 1000000 / rate_), rate_, channels_);
    }
    SampleFormat format = ct_ == 1   ? SampleFormat::Pcm16
                          : ct_ == 4 ? SampleFormat::AacLc
                                     : SampleFormat::AacEld;
    if (format == SampleFormat::Pcm16) {
        if (size % (2 * channels_))
            return true;
        for (size_t i = 0; i < size; i += 2)
            std::swap(data[i], data[i + 1]);
    }
    return live.sample(format, data, size, static_cast<int64_t>(extendedRtp_ * 1000000 / rate_), rate_,
                       channels_);
}
bool Tracks::enqueue(const sockaddr_in &peer, char *data, size_t size, const LiveBackend &live,
                     const Crypto &crypto) {
    if (size <= 12 || (static_cast<uint8_t>(data[0]) >> 6) != 2 ||
        (static_cast<uint8_t>(data[1]) & 127) != payloadType_)
        return true;
    std::string authenticated;
    if (!audioKey_.empty()) {
        if (!crypto || size <= 36 || (data[0] & 63) != 0)
            return true;
        std::string context =
            audioKey_ + std::string(4, '\0') + std::string(data + size - 8, 8) + std::string(data + 4, 8);
        auto plain = crypto(Primitive::Open, context, std::string(data + 12, size - 20));
        if (plain.empty() || plain.size() != size - 36)
            return true;
        authenticated.assign(data, 12);
        authenticated += plain;
        data = authenticated.data();
        size = authenticated.size();
    } else if (!mediaKeyIv_.empty()) {
        if (!crypto || (data[0] & 63) != 0) return true;
        const size_t encrypted = (size - 12) & ~size_t(15);
        auto plain = crypto(Primitive::AesCbc, mediaKeyIv_, std::string(data + 12, encrypted));
        if (plain.size() != encrypted) return false;
        std::copy(plain.begin(), plain.end(), data + 12);
    }
    const auto seq = static_cast<uint16_t>(be(data + 2, 2));
    const int gap = haveRtp_ ? static_cast<int16_t>(seq - expectedSeq_) : 0;
    if (gap < 0)
        return true;
    lastMedia_ = Time::now();
    if (!gap || gap > 32 || reorderBytes_ + size > 256 * 1024) {
        if (gap > 32 || reorderBytes_ + size > 256 * 1024) {
            reorder_.clear();
            reorderBytes_ = 0;
            gapSince_ = {};
        }
        return audioIn(data, size, live) && drainAudio(live);
    }
    if (!reorder_.emplace(seq, std::string(data, size)).second)
        return true;
    reorderBytes_ += size;
    if (gapSince_ == Time::time_point{}) {
        gapSince_ = Time::now();
        if (resendPort_) {
            auto dst = peer;
            dst.sin_port = htons(resendPort_);
            ++requestSeq_;
            std::array<unsigned char, 8> query{0x80,
                                               0xD5,
                                               static_cast<uint8_t>(requestSeq_ >> 8),
                                               static_cast<uint8_t>(requestSeq_),
                                               static_cast<uint8_t>(expectedSeq_ >> 8),
                                               static_cast<uint8_t>(expectedSeq_),
                                               0,
                                               static_cast<uint8_t>(gap)};
            sendto(audioControl_.s, reinterpret_cast<const char *>(query.data()), 8, send_flags,
                   reinterpret_cast<const sockaddr *>(&dst), sizeof(dst));
        }
    }
    return drainAudio(live);
}
bool Tracks::drainAudio(const LiveBackend &live) {
    while (!reorder_.empty()) {
        auto p = reorder_.find(expectedSeq_);
        if (p == reorder_.end()) {
            if (Time::now() - gapSince_ < std::chrono::milliseconds(45))
                break;
            p = std::min_element(reorder_.begin(), reorder_.end(), [&](const auto &a, const auto &b) {
                return static_cast<uint16_t>(a.first - expectedSeq_) <
                       static_cast<uint16_t>(b.first - expectedSeq_);
            });
        }
        auto packet = std::move(p->second);
        reorder_.erase(p);
        reorderBytes_ -= packet.size();
        if (!audioIn(packet.data(), packet.size(), live))
            return false;
    }
    if (reorder_.empty())
        gapSince_ = {};
    return true;
}
bool Tracks::poll(const sockaddr_in &peer, const LiveBackend &live, const Crypto &crypto) {
    if (recording && live.active && !live.active())
        return false;
    if (mirror()) {
        sockaddr_in src{};
        Length len = sizeof(src);
        Fd incoming(accept(mirrorListen_.s, reinterpret_cast<sockaddr *>(&src), &len));
        if (selectable(incoming.s) && src.sin_addr.s_addr == peer.sin_addr.s_addr && mirror_.s == invalid &&
            nonblock(incoming.s))
            mirror_ = std::move(incoming);
        if (mirror_.s != invalid) {
            char buf[32768];
            for (int i = 0; i < 16; i++) {
                int n = recv(mirror_.s, buf, sizeof(buf), 0);
                if (!n || (n < 0 && !again()))
                    return false;
                if (n < 0)
                    break;
                if (!videoIn(buf, n, live, crypto))
                    return false;
                lastMedia_ = Time::now();
            }
        }
    }
    for (auto fd : {audio_.s, audioControl_.s})
        if (fd != invalid) {
            std::array<char, 32768> buf{};
            for (int i = 0; i < 32; i++) {
                sockaddr_in src{};
                Length len = sizeof(src);
                auto n = recvfrom(fd, buf.data(), static_cast<int>(buf.size()), 0,
                                  reinterpret_cast<sockaddr *>(&src), &len);
                if (n < 0)
                    break;
                if (src.sin_addr.s_addr != peer.sin_addr.s_addr || n < 4 ||
                    static_cast<size_t>(n) == buf.size())
                    continue;
                if (audioYielded_ && !mirror()) continue;
                if (fd == audioControl_.s) {
                    if ((static_cast<uint8_t>(buf[1]) & 127) == 86 &&
                        !enqueue(peer, buf.data() + 4, n - 4, live, crypto))
                        return false;
                } else if (!enqueue(peer, buf.data(), n, live, crypto))
                    return false;
            }
        }
    return drainAudio(live);
}
} // namespace castora::airplay
