#include "fairplay.hpp"
#include <cstring>
#include <stdexcept>
using namespace castora::airplay;
namespace {
void check(bool result, const char *message) {
    if (!result)
        throw std::runtime_error(message);
}
std::string hex(const std::string &bytes) {
    std::string result;
    for (unsigned char c : bytes) {
        result.push_back("0123456789abcdef"[c >> 4]);
        result.push_back("0123456789abcdef"[c & 15]);
    }
    return result;
}
} // namespace
void check_fairplay() {
    // Synthetic vectors evaluated against pinned upstream before local arithmetic fixes.
    const char *expected[] = {"6da44859ac2624c9af70a164eddb88b1", "78ba49690ec8fc3ef5f928d4fda880e0",
                              "9c2ff164a645d1c2c897bf0b15b96741", "deacd1a01512f80324735a4a986301ec"};
    for (int mode = 0; mode != 4; ++mode) {
        FairPlay fp;
        Request req{"POST", "/fp-setup", "RTSP/1.0", std::string(164, 0)};
        for (size_t i = 0; i < req.body.size(); ++i)
            req.body[i] = static_cast<char>(i * 23 + 11);
        req.body.replace(0, 12, "FPLY\3\1\3\0\0\0\0\230", 12);
        req.body[12] = static_cast<char>(mode);
        const auto message = req.body;
        check(fp.handle(req).code == 455, "second phase needs a challenge on this connection");
        req.body = std::string("FPLY\3\1\1\0\0\0\0\4\2\0\0\0", 16);
        req.body[14] = static_cast<char>(mode);
        const auto first = fp.handle(req);
        check(first.code == 200 && first.body.size() == 142 && first.body[13] == mode, "all four setup modes");
        req.body = message;
        const auto reply = fp.handle(req);
        check(reply.code == 200 && reply.body.substr(12) == message.substr(144),
              "handshake returns exact tail");
        check(fp.handle(req).body == reply.body, "duplicate handshake is idempotent");
        std::string wrapped(72, 0);
        for (size_t i = 0; i < wrapped.size(); ++i)
            wrapped[i] = static_cast<char>(i * 17 + 29);
        check(hex(fp.unwrap(wrapped)) == expected[mode], "unwrap matches independent upstream vector");
        check(fp.unwrap(wrapped.substr(1)).empty(), "wrong wrapped-key length rejected");
        FairPlay other;
        check(other.unwrap(wrapped).empty(), "media context is connection-local");
        req.body[12] = 4;
        check(fp.handle(req).code == 400, "mode cannot index outside public transform tables");
        req.body = message;
        req.body[90] ^= 1;
        check(fp.handle(req).code == 455, "completed transcript cannot be silently replaced");
        req.body = std::string(16, 0);
        check(fp.handle(req).code == 400, "validate packet magic");
    }
    // Deterministic untrusted bodies exercise all transform tables under ASan/UBSan.
    uint32_t seed = 0x4306abcd;
    for (unsigned sample = 0; sample < 256; ++sample) {
        auto random = [&] {
            seed ^= seed << 13;
            seed ^= seed >> 17;
            seed ^= seed << 5;
            return static_cast<char>(seed);
        };
        FairPlay fp;
        Request req{"POST", "/fp-setup", "RTSP/1.0", std::string("FPLY\3\1\1\0\0\0\0\4\2\0\0\0", 16)};
        req.body[14] = static_cast<char>(sample % 4);
        check(fp.handle(req).code == 200, "accept bounded first-stage input");
        req.body.assign(164, 0);
        for (char &c : req.body)
            c = random();
        req.body.replace(0, 12, "FPLY\3\1\3\0\0\0\0\230", 12);
        req.body[12] = static_cast<char>(sample % 4);
        check(fp.handle(req).code == 200, "bounded untrusted transcript");
        std::string wrapped(72, 0);
        for (char &c : wrapped)
            c = random();
        check(fp.unwrap(wrapped).size() == 16, "bounded untrusted media-key transform");
    }
    uint64_t offset = 15;
    std::string data = "abcdef", context;
    Crypto cipher = [&](Primitive op, const std::string &key, const std::string &input) {
        check(op == Primitive::AesCtr && input.size() == 21, "partial CTR block retained between frames");
        context = key;
        return input;
    };
    check(mirror_decrypt(cipher, std::string(32, 0), offset, data) && offset == 21 && data == "abcdef",
          "short frame across CTR block boundary");
    offset = 256 * 16;
    cipher = [&](Primitive, const std::string &key, const std::string &input) {
        context = key;
        return input;
    };
    check(mirror_decrypt(cipher, std::string(32, 0), offset, data) && context[30] == 1 && context[31] == 0,
          "CTR block carry is big endian");
}
