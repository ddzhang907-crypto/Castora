#pragma once
#include "airplay.hpp"
#include <array>

namespace castora::airplay {
// A media-key exchange belongs to its control connection.
class FairPlay {
  public:
    ~FairPlay();
    Reply handle(const Request &);
    std::string unwrap(const std::string &encrypted) const;

  private:
    std::string challenge_;
    std::array<unsigned char, 164> message_{};
    bool complete_ = false;
};
// AES CTR spans media packets, including packets that end partway through a block.
bool mirror_decrypt(const Crypto &, const std::string &keyIv, uint64_t &offset, std::string &bytes);
} // namespace castora::airplay
