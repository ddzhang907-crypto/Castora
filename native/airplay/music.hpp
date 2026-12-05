#pragma once
#include "airplay.hpp"

namespace castora::airplay {
class Music {
  public:
    Reply parameters(const Request &, int sampleRate);
    void publish(const LiveBackend &, bool seekable);
    void fallback(int64_t position, int64_t duration);
    uint64_t revision() const { return revision_; }
    int64_t duration() const { return duration_; }

  private:
    std::string track_, title_, artist_;
    std::optional<std::string> artwork_;
    uint64_t revision_ = 1;
    int64_t position_ = 0, duration_ = -1;
    double db_ = 0;
    bool metadataDirty_ = false, clockDirty_ = true, volumeDirty_ = false, seekable_ = false, senderProgress_ = false;
};
} // namespace castora::airplay
