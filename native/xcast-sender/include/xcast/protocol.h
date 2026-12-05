#pragma once

#include <array>
#include <cstdint>
#include <map>
#include <nlohmann/json.hpp>
#include <optional>
#include <span>
#include <string>
#include <vector>

namespace xcast {
using Bytes = std::vector<uint8_t>;
using Json = nlohmann::json;
using Micros = int64_t;
inline constexpr size_t maxDatagram = 1200, maxAccessUnit = 4 * 1024 * 1024;
inline constexpr uint16_t discoveryPort = 45888;
inline constexpr const char* discoveryGroup = "239.255.88.88";

uint16_t read16(std::span<const uint8_t> data, size_t offset);
uint32_t read32(std::span<const uint8_t> data, size_t offset);
void append16(Bytes& data, uint16_t value);
void append32(Bytes& data, uint32_t value);
std::string base64(std::span<const uint8_t> data);
Bytes unbase64(const std::string& text);
bool validUtf8(std::span<const uint8_t> bytes);
int64_t unwrap(uint32_t value, int64_t reference, unsigned bits);

struct Announcement {
    std::string id, name, instance;
    int64_t sequence{};
    uint16_t port{};
    bool alive{true};
};
Bytes discoveryQuery();
Bytes encodeAnnouncement(const Announcement& message);
std::optional<Announcement> decodeAnnouncement(std::span<const uint8_t> bytes);
bool sameSubnet(uint32_t local, unsigned prefix, uint32_t remote);
struct Device {
    std::string id, name, address, localAddress;
    uint16_t port{};
    bool operator==(const Device&) const = default;
};
class DeviceDirectory {
  public:
    void update(const Announcement& message, const std::string& address, const std::string& local,
                Micros now);
    void expire(Micros now);
    std::vector<Device> devices() const;

  private:
    struct Entry {
        Device device;
        std::string instance;
        int64_t sequence;
        Micros expires;
    };
    std::map<std::string, Entry> entries_;
    std::map<std::pair<std::string, std::string>, Micros> retired_;
    void retire(const std::string& id, const std::string& instance, Micros now);
};

struct Message {
    std::string type;
    int64_t id{};
    std::optional<std::string> session;
    Json body = Json::object();
    int version{1};
};
Bytes encodeControl(const Message& message);
Message decodeControl(std::span<const uint8_t> payload);
class ControlFramer {
  public:
    std::vector<Message> feed(std::span<const uint8_t> input);
    void eof() const;

  private:
    Bytes pending_;
    size_t wanted_{4};
    bool header_{true};
};
enum class ControlHealth { Healthy, Suspect, Expired };
struct ControlIdle {
    Micros lastReceived{};
    ControlHealth state(Micros now) const;
};

struct VideoMode {
    std::string codec;
    int width{}, height{}, fps{}, minimum{500000}, maximum{16000000}, profile{66}, level{31};
    std::string mime{"video/avc"};
    bool operator==(const VideoMode&) const = default;
};
struct Capabilities {
    std::vector<VideoMode> video;
    bool aac{}, opus{};
};
Json capabilitiesJson(const Capabilities& caps, bool legacy = false, bool extended = false);
Capabilities parseCapabilities(const Json& json, bool extended = false);
int hevcLevel(int width, int height, int fps);
int avcLevel(int width, int height, int fps);
std::vector<VideoMode> videoCandidates(int width, int height);
struct Selection {
    VideoMode mode;
    int bitrate{}, tier{};
};
std::vector<Selection> selectLadder(const Capabilities& local, const Capabilities& remote, int width,
                                    int height);
std::vector<Bytes> avcNals(std::span<const uint8_t> bytes);
struct AvcFormat {
    Bytes sps, pps, vps;
};
AvcFormat avcFormat(std::span<const uint8_t> bytes, bool hevc = false);
void validateVideo(const AvcFormat& format, const VideoMode& mode);
int videoNalType(std::span<const uint8_t> bytes, bool hevc);
void validateAvc(const AvcFormat& format, const VideoMode& mode);
Bytes opusHeader(int preSkip = 120);

struct RtpPacket {
    Bytes bytes;
    uint16_t sequence{};
    uint32_t ssrc{}, timestamp{};
};
class VideoPacketizer {
  public:
    VideoPacketizer(uint32_t ssrc, uint16_t sequence = 0, size_t mtu = maxDatagram, bool hevc = false)
        : ssrc_(ssrc), sequence_(sequence), mtu_(mtu), hevc_(hevc) {
        if (mtu < 64 || mtu > maxDatagram)
            throw std::invalid_argument("Invalid RTP MTU");
    }
    std::vector<RtpPacket> packetize(std::span<const uint8_t> accessUnit, uint32_t timestamp);
    // RTP/FU + IPv4/UDP cost, without generating packets or consuming sequence numbers.
    // For an IDR, replace in-band parameter sets exactly as the sender does.
    size_t wireSize(std::span<const uint8_t> accessUnit, const AvcFormat* parameters = nullptr) const;

  private:
    uint32_t ssrc_;
    uint16_t sequence_;
    size_t mtu_;
    bool hevc_;
};
RtpPacket audioPacket(std::span<const uint8_t> sample, bool opus, uint32_t ssrc, uint16_t sequence,
                      uint32_t timestamp);
Bytes senderReport(uint32_t ssrc, uint64_t ntp, uint32_t timestamp, uint32_t packets, uint32_t octets,
                   const std::string& cname);
struct Report {
    uint32_t source{}, highest{}, jitter{}, lastSr{}, delaySr{};
    uint8_t fractionLost{};
};
struct Feedback {
    uint32_t sender{}, generation{}, sequence{}, intervalMs{};
    uint32_t expected{}, received{}, videoBytes{}, audioReceived{}, audioBytes{}, expired{}, receiveQueueUs{},
        decodeQueueUs{}, decoded{}, presented{}, playbackWindowMs{};
    bool hasApp{}, hasIngress{}, pli{}, kernelTimestamps{};
    uint32_t pliSource{}, ingressQueueUs{}, ingressDrops{};
    std::vector<Report> reports;
    std::map<uint32_t, std::vector<uint16_t>> nacks;
    struct Congestion {
        uint32_t source, timestamp;
        uint16_t begin;
        std::vector<uint16_t> metrics;
    };
    std::vector<Congestion> congestion;
    std::optional<std::array<uint32_t, 11>> transport;
};
std::optional<Feedback> parseFeedback(std::span<const uint8_t> bytes);
} // namespace xcast
