#pragma once
#include "platform.h"
#include "video_input_abi.h"

namespace xcast::windows {
struct CaptureChoice {
    std::string backend;
    std::string reason;
};
CaptureChoice chooseCapture(const std::string &requested);
class VideoSource {
  public:
    VideoSource(const Display &, const VideoMode &, const std::string &backend);
    ~VideoSource();
    VideoSource(const VideoSource &) = delete;
    void bind(IMFTransform *encoder);
    ComPtr<IMFSample> read(Micros timestamp, int fps);

  private:
    HMODULE module_{};
    VideoInput *input_{};
    void checked(HRESULT result);
};
} // namespace xcast::windows
