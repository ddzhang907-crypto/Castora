#include "fairplay.hpp"
#include "../third_party/playfair/responses.h"
#include <algorithm>
#include <cstring>
#include <limits>
extern "C" {
#include "../third_party/playfair/playfair.h"
}
namespace castora::airplay {
FairPlay::~FairPlay() {
    volatile unsigned char *bytes = message_.data();
    for (size_t i = 0; i < message_.size(); ++i)
        bytes[i] = 0;
}
Reply FairPlay::handle(const Request &request) {
    if (request.method != "POST")
        return {405};
    const auto &body = request.body;
    if (body.size() != 16 && body.size() != 164)
        return {400};
    if (body.compare(0, 4, "FPLY") != 0 || body[4] != 3 || body[5] != 1 || body[7] || body[8] || body[9] ||
        body[10] || static_cast<unsigned char>(body[11]) != body.size() - 12)
        return {400};
    if (body.size() == 16) {
        const auto mode = static_cast<unsigned char>(body[14]);
        if (body[6] != 1 || mode > 3)
            return {400};
        if (challenge_ != body) {
            complete_ = false;
            message_.fill(0);
            challenge_ = body;
        }
        return {200, std::string(reinterpret_cast<const char *>(fairplay_responses[mode]), 142),
                "application/octet-stream"};
    }
    if (challenge_.empty())
        return {455};
    if (body[6] != 3 || static_cast<unsigned char>(body[12]) > 3)
        return {400};
    if (complete_ && std::memcmp(message_.data(), body.data(), message_.size()))
        return {455};
    std::copy(body.begin(), body.end(), message_.begin());
    complete_ = true;
    return {200, std::string("FPLY\3\1\4\0\0\0\0\24", 12) + body.substr(144), "application/octet-stream"};
}
std::string FairPlay::unwrap(const std::string &encrypted) const {
    if (!complete_ || encrypted.size() != 72)
        return {};
    // The upstream transform uses word loads. Give it aligned private copies.
    alignas(16) std::array<unsigned char, 164> message = message_;
    alignas(16) std::array<unsigned char, 72> wrapped{};
    alignas(16) std::array<unsigned char, 16> key{};
    std::copy(encrypted.begin(), encrypted.end(), wrapped.begin());
    playfair_decrypt(message.data(), wrapped.data(), key.data());
    return std::string(reinterpret_cast<char *>(key.data()), key.size());
}
bool mirror_decrypt(const Crypto &crypto, const std::string &keyIv, uint64_t &offset, std::string &bytes) {
    if (!crypto || keyIv.size() != 32 || bytes.size() > std::numeric_limits<uint64_t>::max() - offset)
        return false;
    auto counter = keyIv;
    uint64_t blocks = offset / 16;
    for (size_t i = 32; i-- > 16;) {
        blocks += static_cast<unsigned char>(counter[i]);
        counter[i] = static_cast<char>(blocks);
        blocks >>= 8;
    }
    const size_t tail = offset % 16;
    auto plain = crypto(Primitive::AesCtr, counter, std::string(tail, '\0') + bytes);
    if (plain.size() != tail + bytes.size())
        return false;
    offset += bytes.size();
    bytes.assign(plain, tail, bytes.size());
    return true;
}
} // namespace castora::airplay
