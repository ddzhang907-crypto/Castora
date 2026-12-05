#include "hap.hpp"
#include <algorithm>
#include <array>
namespace castora::airplay {
namespace {
// Public 3072-bit group and generator 5, RFC 5054 Appendix A.
const std::string &group() {
    static const std::string value = [] {
        std::string hex = "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA6"
                          "3B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245"
                          "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F2411"
                          "7C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
                          "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08"
                          "CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9"
                          "DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D"
                          "04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
                          "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D8760273"
                          "3EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB31"
                          "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF";
        std::string bytes;
        for (size_t i = 0; i < hex.size(); i += 2)
            bytes += static_cast<char>(std::stoi(hex.substr(i, 2), nullptr, 16));
        return bytes;
    }();
    return value;
}
std::string tlv(unsigned tag, const std::string &value) {
    std::string out;
    for (size_t p = 0; p < value.size(); p += 255) {
        auto n = std::min<size_t>(255, value.size() - p);
        out += static_cast<char>(tag);
        out += static_cast<char>(n);
        out.append(value, p, n);
    }
    return out;
}
bool parse(const std::string &body, std::map<unsigned, std::string> &fields) {
    if (body.empty() || body.size() > 1536)
        return false;
    int last = -1;
    unsigned previousLength = 0;
    for (size_t p = 0; p < body.size();) {
        if (body.size() - p < 2)
            return false;
        unsigned tag = static_cast<unsigned char>(body[p++]), len = static_cast<unsigned char>(body[p++]);
        if (!len || len > body.size() - p ||
            (fields.count(tag) && (tag != static_cast<unsigned>(last) || previousLength != 255)))
            return false;
        fields[tag].append(body, p, len);
        p += len;
        last = static_cast<int>(tag);
        previousLength = len;
    }
    return true;
}
std::string nonce(uint64_t counter) {
    std::string s(12, '\0');
    for (int i = 0; i < 8; i++) {
        s[4 + i] = static_cast<char>(counter);
        counter >>= 8;
    }
    return s;
}
std::string minimal(const std::string &bytes) {
    auto p = bytes.find_first_not_of('\0');
    return p == bytes.npos ? std::string(1, '\0') : bytes.substr(p);
}
RecordKeys derive(const Crypto &c, const std::string &K, const std::string &name, bool event) {
    auto prk = c(Primitive::Mac512, name + "-Salt", K);
    if (prk.size() != 64)
        return {};
    auto read = c(Primitive::Mac512, prk, name + (event ? "-Read" : "-Write") + "-Encryption-Key\1");
    auto write = c(Primitive::Mac512, prk, name + (event ? "-Write" : "-Read") + "-Encryption-Key\1");
    return {read.substr(0, 32), write.substr(0, 32)};
}
void wipe(std::string &s) {
    std::fill(s.begin(), s.end(), 0);
    s.clear();
}
} // namespace
void TransientPair::clear() {
    salt_.clear();
    wipe(private_);
    wipe(verifier_);
    public_.clear();
}
Reply TransientPair::setup(const Request &r, const Crypto &c, RecordCipher &control) {
    if (!c || r.header("x-apple-hkp") != "4")
        return {501};
    if (r.method != "POST" || control.keys.active())
        return {400};
    std::map<unsigned, std::string> fields;
    if (!parse(r.body, fields))
        return {400};
    const auto &N = group();
    const std::string g(1, 5);
    auto hash = [&](const std::string &s) { return c(Primitive::Sha512, s, {}); };
    auto reply = [](const std::string &body) { return Reply{200, body, "application/octet-stream"}; };
    if (fields[6] == "\1" && !pending()) {
        if (fields[0] != std::string(1, 0) || fields[19] != "\x10")
            return {501};
        auto random = c(Primitive::Random, std::string(1, 48), {});
        if (random.size() != 48)
            return {503};
        salt_ = random.substr(0, 16);
        private_ = random.substr(16);
        wipe(random);
        auto x = hash(salt_ + hash("Pair-Setup:3939")), k = hash(N + std::string(383, '\0') + g);
        auto keys = c(Primitive::SrpPublic, x + private_, N + k);
        if (keys.size() != 768) {
            clear();
            return {503};
        }
        verifier_ = keys.substr(0, 384);
        public_ = keys.substr(384);
        return reply(tlv(6, "\2") + tlv(2, salt_) + tlv(3, public_));
    }
    if (fields[6] != "\3" || !pending() || fields[3].empty() || fields[3].size() > 384 ||
        fields[4].size() != 64) {
        clear();
        return {403};
    }
    auto A = std::string(384 - fields[3].size(), '\0') + fields[3];
    auto u = hash(A + public_);
    auto shared = c(Primitive::SrpShared, private_ + verifier_, N + u + A);
    if (shared.size() != 384) {
        clear();
        return {403};
    }
    auto K = hash(minimal(shared));
    wipe(shared);
    auto mix = hash(N), hg = hash(g);
    if (mix.size() != 64 || hg.size() != 64 || K.size() != 64) {
        clear();
        return {503};
    }
    for (size_t i = 0; i < mix.size(); i++)
        mix[i] ^= hg[i];
    const auto input = mix + hash("Pair-Setup") + salt_;
    auto proof = hash(input + minimal(A) + minimal(public_) + K);
    auto check = [&](const std::string &p) {
        unsigned diff = 0;
        if (p.size() != 64)
            return false;
        for (size_t i = 0; i < 64; i++)
            diff |= static_cast<unsigned char>(p[i] ^ fields[4][i]);
        return diff == 0;
    };
    // Some senders include the leading group padding in the hashed public integers.
    bool padded = false;
    if (!check(proof)) {
        proof = hash(input + A + public_ + K);
        if (!check(proof)) {
            clear();
            wipe(K);
            return {403};
        }
        padded = true;
    }
    auto receipt = hash((padded ? A : minimal(A)) + proof + K);
    auto channel = derive(c, K, "Control", false);
    events = derive(c, K, "Events", true);
    clear();
    wipe(K);
    if (!channel.active() || !events.active() || receipt.size() != 64)
        return {503};
    control.keys = std::move(channel);
    return reply(tlv(6, "\4") + tlv(4, receipt));
}
bool RecordCipher::receive(const char *p, size_t n, std::string &plain, const Crypto &c) {
    if (!keys.active()) {
        plain.append(p, n);
        return true;
    }
    partial_.append(p, n);
    size_t offset = 0;
    while (partial_.size() - offset >= 2) {
        size_t length =
            static_cast<uint8_t>(partial_[offset]) + (static_cast<uint8_t>(partial_[offset + 1]) << 8);
        if (!length || length > 1024 || reads_ == UINT64_MAX)
            return false;
        if (partial_.size() - offset < 18 + length)
            break;
        auto opened = c(Primitive::Open, keys.read + nonce(reads_) + partial_.substr(offset, 2),
                        partial_.substr(offset + 2, length + 16));
        if (opened.size() != length)
            return false;
        plain += opened;
        ++reads_;
        offset += length + 18;
    }
    partial_.erase(0, offset);
    return true;
}
bool RecordCipher::protect(std::string &message, const Crypto &c) {
    if (!keys.active())
        return true;
    std::string wire;
    for (size_t p = 0; p < message.size(); p += 1024) {
        auto n = std::min<size_t>(1024, message.size() - p);
        if (writes_ == UINT64_MAX)
            return false;
        std::string header{static_cast<char>(n), static_cast<char>(n >> 8)};
        auto encrypted = c(Primitive::Seal, keys.write + nonce(writes_) + header, message.substr(p, n));
        if (encrypted.size() != n + 16)
            return false;
        wire += header;
        wire += encrypted;
        ++writes_;
    }
    message = std::move(wire);
    return true;
}
} // namespace castora::airplay
