#pragma once
#include "xcast/core.h"
#include <gst/gst.h>
#include <atomic>

namespace xcast::linux_sender {
// The callback must return only after an actual SPS/PPS and IDR have been validated.
// Once selected, the backend is pinned for all subsequent track/rate restarts.
class EncoderSelector {
  public:
    explicit EncoderSelector(std::string requested);
    void prepare(std::atomic_bool &cancelled, const std::function<void(const std::string &)> &attempt);
    EncodingDiagnostics diagnostics() const;
  private:
    std::string requested_, selected_;
    std::vector<std::string> failures_;
};
std::vector<std::string> encoderCandidates(const std::string &requested);
std::string encoderPixelFormat(const std::string &encoder);
// Validates property type, range and write/readback; optional absent properties are skipped.
bool setEncoderProperty(GstElement *, const char *name, const std::string &value, bool required = true);
// Null means x264's automatic thread count; explicit overrides are bounded to 0..64.
unsigned x264ThreadCount(const char *value);
void configureEncoder(GstElement *, const std::string &encoder, int fps, int bitrate,
                      unsigned softwareThreads = 0);
bool updateEncoderBitrate(GstElement *, int bitrate);
}
