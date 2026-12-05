#pragma once
#include "xcast/protocol.h"
#include "xcast/latency.h"
#include <deque>
#include <functional>
#include <memory>
#include <mutex>

namespace xcast {
enum class Track { Video, Audio };
struct EncodedSample {
    Track track{Track::Video};
    uint32_t generation{};
    Micros pts{}, captured{};
    bool keyFrame{};
    Bytes bytes;
    VideoTiming timing; // Local diagnostics only; never serialized or used by queue policy.
    Micros enqueued{}; // Set by SampleQueue::offer; independent of capture/encoder timing.
};
class Clock {
  public:
    virtual ~Clock() = default;
    virtual Micros now() const = 0;
};
class DatagramTransport {
  public:
    virtual ~DatagramTransport() = default;
    virtual bool send(std::span<const uint8_t>) = 0;
};
struct EncodingDiagnostics {
    std::string encoder, reason;
    bool hardware{};
};
class MediaPipeline {
  public:
    using Output = std::function<void(EncodedSample)>;
    virtual ~MediaPipeline() = default;
    virtual Capabilities capabilities() = 0;
    virtual AvcFormat prepareVideo(const Selection&, uint32_t generation, Output) = 0;
    virtual void startVideo() = 0;
    virtual void stopVideo() = 0;
    virtual void bitrate(int value) = 0;
    // A platform unable to change rate live requests the existing video-track restart.
    virtual std::optional<int> takeVideoRateRestart() { return {}; }
    virtual void requestIdr() = 0;
    virtual bool startAudio(bool opus, uint32_t generation, Output) = 0;
    virtual void stopAudio() = 0;
    virtual std::string videoFailure() const = 0;
    virtual bool audioHealthy() const = 0;
    // Portal-selected sources may have dimensions only after capture permission is granted.
    virtual std::optional<std::pair<int, int>> sourceSize() const { return {}; }
    // Optional actual backend information after preparation (auto may have fallen back).
    virtual std::optional<EncodingDiagnostics> encodingDiagnostics() const { return {}; }
};
enum class SessionState { Idle, Connecting, Preparing, Streaming, Stopping, Failed };
struct SessionSnapshot {
    SessionState state{SessionState::Idle};
    std::string status, receiver, error;
    int width{}, height{}, fps{}, bitrate{}, networkBudget{};
    bool audio{}, muted{}, firstOutput{};
    uint64_t sentBytes{}, videoFrames{}, audioFrames{}, droppedFrames{}, retransmissions{};
    Micros queueAge{};
};
// The queue owns samples after offer. Only complete raw encoder access units enter it.
class SampleQueue {
  public:
    bool offer(EncodedSample sample, Micros now);
    std::optional<EncodedSample> take(Micros now);
    std::optional<EncodedSample> takeAudio(Micros now);
    void finishVideo();
    size_t videoCount() const;
    // Pending video only: the caller accounts for its current AU and audio separately.
    size_t videoWireSize(const VideoPacketizer&, const AvcFormat&) const;
    std::pair<int, int64_t> production(Micros now) const;
    void reset(uint32_t videoGeneration, uint32_t audioGeneration, bool adaptive = false);
    void resetAudio(uint32_t generation);
    void clearVideo();
    size_t bytes() const;
    Micros age(Micros now) const;
    bool needsIdr() const;
    uint64_t dropped() const;

  private:
    mutable std::mutex mutex_;
    std::deque<EncodedSample> video_, audio_;
    size_t bytes_{}, inflightBytes_{};
    uint32_t videoGeneration_{}, audioGeneration_{};
    bool waitingIdr_{true}, adaptive_{};
    Micros recoveryDeadline_{};
    uint64_t dropped_{};
    struct Production {
        Micros at;
        size_t bytes;
    };
    std::deque<Production> production_;
    void clearVideoLocked();
};
class MediaPacer {
  public:
    void setRate(int64_t bitsPerSecond);
    Micros due(size_t datagramBytes, Micros now);
    void reset(Micros now);
    Micros completion(size_t wireBytes, Micros now, int audioBitrate = 0) const;

  private:
    int64_t rate_{10000000};
    Micros next_{};
};
struct CachedPacket {
    RtpPacket packet;
    Micros sent{}, expires{};
    bool resent{};
};
class RetransmissionCache {
  public:
    void put(RtpPacket packet, Micros now, Micros expires);
    std::optional<RtpPacket> take(uint32_t ssrc, uint16_t sequence, Micros now, Micros deliveryBudget = 0);
    void expire(Micros now);
    void clear();

  private:
    std::deque<CachedPacket> packets_;
    size_t bytes_{};
};
struct RateDecision {
    int encoder{}, transport{};
    bool requestIdr{}, downTier{};
    std::string reason;
};
// Baseline controller is used only with adaptiveBitrate. Advanced extensions have separate gates.
class RateController {
  public:
    void reset(const Selection& selection, uint32_t generation, Micros now);
    void generation(uint32_t generation) {
        generation_ = generation;
        seen_ = false;
    }
    std::optional<RateDecision> feedback(const Feedback&, Micros now, Micros queueAge);
    std::optional<RateDecision> tick(Micros now, Micros queueAge, bool producing);
    int bitrate() const {
        return bitrate_;
    }
    int budget() const {
        return budget_;
    }

  private:
    int minimum_{500000}, maximum_{8000000}, bitrate_{8000000}, budget_{10000000};
    uint32_t generation_{}, sequence_{};
    bool seen_{};
    Micros began_{}, lastFeedback_{}, lastChange_{}, badSince_{}, healthySince_{}, lastDecoded_{},
        queueSince_{};
    RateDecision change(int target, const char* reason, bool down = false);
};
} // namespace xcast
