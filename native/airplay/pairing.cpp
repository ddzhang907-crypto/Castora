#include "airplay.hpp"
#include <algorithm>

namespace castora::airplay {
namespace {
std::string public_bytes(const Identity &id) {
    std::string result;
    for (size_t i = 0; i < id.public_key.size(); i += 2)
        result.push_back(static_cast<char>(std::stoi(id.public_key.substr(i, 2), nullptr, 16)));
    return result;
}
} // namespace

Reply Pairing::handle(const Request &r, const Identity &id, const Crypto &crypto) {
    const auto &body = r.body;
    if (!id.profile.has_raop() || !crypto || !r.header("x-apple-hkp").empty()) return {501};
    if (r.method != "POST") return {405};
    if (r.path == "/pair-setup") {
        if (body.size() != 32) return {400};
        if (pending()) {
            if (keyFetched_ || !r.header("cseq").empty()) return {403};
            // A video sender without a cached key may fetch the identity between two challenges.
            // Keep media gated and require the new transcript to be signed in full.
            std::fill(cipher_.begin(), cipher_.end(), '\0');
            cipher_.clear();
            peer_.clear();
            transcript_.clear();
            shared_.clear();
            awaitingFreshChallenge_ = true;
        }
        keyFetched_ = true;
        return {200, public_bytes(id), "application/octet-stream"};
    }
    if (body.empty() && !pending() && !verified_) return {};
    if (body.size() != 68 || body[1] || body[2] || body[3]) return {400};
    if (body[0] == 1 && cipher_.empty() && !verified_) {
        auto client = body.substr(4, 32);
        auto exchange = crypto(Primitive::Agree, client, {});
        if (exchange.size() != 64) return {403};
        auto pub = exchange.substr(0, 32), shared = exchange.substr(32);
        auto key = crypto(Primitive::Sha512, "Pair-Verify-AES-Key" + shared, {});
        auto iv = crypto(Primitive::Sha512, "Pair-Verify-AES-IV" + shared, {});
        auto signature = crypto(Primitive::Sign, pub + client, {});
        if (key.size() != 64 || iv.size() != 64 || signature.size() != 64) return {503};
        auto cipher = key.substr(0, 16) + iv.substr(0, 16);
        auto encrypted = crypto(Primitive::AesCtr, cipher, signature);
        if (encrypted.size() != 64) return {503};
        peer_ = body.substr(36);
        transcript_ = client + pub;
        cipher_ = std::move(cipher);
        shared_ = std::move(shared);
        awaitingFreshChallenge_ = false;
        return {200, pub + encrypted, "application/octet-stream"};
    }
    if (body[0] != 0 || cipher_.empty()) return {403};
    // Both signatures use one continuous CTR stream, in opposite transcript order.
    auto plain = crypto(Primitive::AesCtr, cipher_, std::string(64, '\0') + body.substr(4));
    std::fill(cipher_.begin(), cipher_.end(), '\0');
    cipher_.clear();
    verified_ = plain.size() == 128 &&
                crypto(Primitive::Verify, peer_, transcript_ + plain.substr(64)) == std::string(1, '\1');
    if (!verified_) { std::fill(shared_.begin(), shared_.end(), 0); shared_.clear(); }
    return verified_ ? Reply{} : Reply{403};
}
} // namespace castora::airplay
