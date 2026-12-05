#pragma once
#include "airplay.hpp"
namespace castora::airplay {
struct RecordKeys {
    std::string read, write;
    bool active() const { return read.size() == 32 && write.size() == 32; }
};
// The control/event sockets use independent key pairs and independent nonce counters.
class RecordCipher {
  public:
    RecordKeys keys;
    bool receive(const char *p, size_t n, std::string &plain, const Crypto &);
    bool protect(std::string &message, const Crypto &);

  private:
    std::string partial_;
    uint64_t reads_ = 0, writes_ = 0;
};
class TransientPair {
  public:
    Reply setup(const Request &, const Crypto &, RecordCipher &control);
    bool pending() const { return !salt_.empty(); }
    RecordKeys events;

  private:
    std::string salt_, private_, verifier_, public_;
    void clear();
};
} // namespace castora::airplay
