#pragma once
#include <windows.h>
#include <mfidl.h>
#include <mftransform.h>

// Private, versioned module interface. Only POD/COM references cross the /MT boundary.
namespace xcast::windows {
constexpr UINT videoInputAbi = 1;
struct VideoInputConfig {
    HMONITOR monitor;
    int width, height, fps;
    BOOL hdr;
};
struct VideoInput {
    virtual HRESULT bind(IMFTransform *encoder) noexcept = 0;
    // S_FALSE means no frame yet. On success the caller owns one COM reference.
    virtual HRESULT read(LONGLONG time, LONGLONG duration, IMFSample **sample) noexcept = 0;
    virtual void error(wchar_t *text, UINT capacity) noexcept = 0;
    virtual void release() noexcept = 0;

  protected:
    ~VideoInput() = default;
};
using ProbeVideoInput = HRESULT(WINAPI *)();
using CreateVideoInput = HRESULT(WINAPI *)(UINT abi, const VideoInputConfig *, VideoInput **);
} // namespace xcast::windows
