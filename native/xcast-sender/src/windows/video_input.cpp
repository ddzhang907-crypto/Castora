#include "video_input.h"
#include "compat.h"
#include "pixels.h"
#include <cstring>

namespace xcast::windows {
namespace {
HMODULE modernModule() {
    if (!windowsAtLeast(10, 0, 18362))
        return nullptr;
    std::wstring path(32768, L'\0');
    auto size = GetModuleFileNameW(nullptr, path.data(), DWORD(path.size()));
    if (!size || size >= path.size())
        return nullptr;
    path.resize(size);
    path.resize(path.find_last_of(L"\\/") + 1);
    path += L"xcast_capture_modern.dll";
    // Absolute executable-local path; module dependencies are OS DLLs only.
    return LoadLibraryExW(path.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
}
struct DesktopDC {
    HDC value{GetDC(nullptr)};
    ~DesktopDC() {
        if (value)
            ReleaseDC(nullptr, value);
    }
};
struct Dib {
    HDC dc{};
    HBITMAP bitmap{};
    HGDIOBJ previous{};
    uint8_t *pixels{};
    void init(HDC screen, int width, int height) {
        dc = CreateCompatibleDC(screen);
        BITMAPINFO info{};
        info.bmiHeader = {sizeof(BITMAPINFOHEADER), width, -height, 1, 32, BI_RGB};
        bitmap =
            CreateDIBSection(screen, &info, DIB_RGB_COLORS, reinterpret_cast<void **>(&pixels), nullptr, 0);
        if (!dc || !bitmap)
            throw std::runtime_error("Cannot allocate screen capture bitmap");
        previous = SelectObject(dc, bitmap);
    }
    ~Dib() {
        if (previous)
            SelectObject(dc, previous);
        if (bitmap)
            DeleteObject(bitmap);
        if (dc)
            DeleteDC(dc);
    }
};
class GdiInput final : public VideoInput {
    VideoInputConfig config_;
    MONITORINFO monitor_{sizeof(MONITORINFO)};
    DesktopDC desktop_;
    Dib source_;
    Bytes scaled_;
    std::unique_ptr<BgraScaler> scaler_;
    Bytes nv12_;
    std::wstring error_;

  public:
    explicit GdiInput(const VideoInputConfig &config) : config_(config) {
        if (config.hdr)
            throw std::runtime_error("HDR display: turn HDR off before casting");
        if (!desktop_.value || !GetMonitorInfoW(config.monitor, &monitor_))
            throw std::runtime_error("Interactive display unavailable");
        auto r = monitor_.rcMonitor;
        source_.init(desktop_.value, r.right - r.left, r.bottom - r.top);
        if (r.right - r.left != config.width || r.bottom - r.top != config.height) {
            scaler_ =
                std::make_unique<BgraScaler>(r.right - r.left, r.bottom - r.top, config.width, config.height);
            scaled_.resize(size_t(config.width) * config.height * 4);
        }
        nv12_.resize(size_t(config.width) * config.height * 3 / 2);
    }
    HRESULT bind(IMFTransform *) noexcept override {
        return S_OK;
    }
    HRESULT read(LONGLONG time, LONGLONG duration, IMFSample **result) noexcept override {
        *result = nullptr;
        try {
            MONITORINFO current{sizeof(current)};
            if (!GetMonitorInfoW(config_.monitor, &current) ||
                !EqualRect(&current.rcMonitor, &monitor_.rcMonitor))
                throw std::runtime_error("Display changed; start casting again");
            auto r = monitor_.rcMonitor;
            int width = r.right - r.left, height = r.bottom - r.top;
            if (!BitBlt(source_.dc, 0, 0, width, height, desktop_.value, r.left, r.top, SRCCOPY | CAPTUREBLT))
                throw std::runtime_error("Screen capture access was lost");
            CURSORINFO cursor{sizeof(cursor)};
            if (GetCursorInfo(&cursor) && (cursor.flags & CURSOR_SHOWING)) {
                ICONINFO icon{};
                if (GetIconInfo(cursor.hCursor, &icon)) {
                    DrawIconEx(source_.dc, cursor.ptScreenPos.x - r.left - int(icon.xHotspot),
                               cursor.ptScreenPos.y - r.top - int(icon.yHotspot), cursor.hCursor, 0, 0, 0,
                               nullptr, DI_NORMAL);
                    if (icon.hbmMask)
                        DeleteObject(icon.hbmMask);
                    if (icon.hbmColor)
                        DeleteObject(icon.hbmColor);
                }
            }
            GdiFlush();
            std::span<const uint8_t> bgra(source_.pixels, size_t(width) * height * 4);
            if (scaler_) {
                scaler_->scale(bgra, scaled_);
                bgra = scaled_;
            }
            bgraToNv12(bgra, config_.width, config_.height, config_.width * 4, nv12_);
            ComPtr<IMFMediaBuffer> buffer;
            check(MFCreateMemoryBuffer(DWORD(nv12_.size()), &buffer), "Allocate NV12 sample");
            BYTE *bytes = nullptr;
            check(buffer->Lock(&bytes, nullptr, nullptr), "Lock NV12 sample");
            memcpy(bytes, nv12_.data(), nv12_.size());
            buffer->Unlock();
            buffer->SetCurrentLength(DWORD(nv12_.size()));
            ComPtr<IMFSample> sample;
            check(MFCreateSample(&sample), "Create NV12 sample");
            check(sample->AddBuffer(buffer.Get()), "Attach NV12 sample");
            sample->SetSampleTime(time);
            sample->SetSampleDuration(duration);
            *result = sample.Detach();
            return S_OK;
        } catch (const std::exception &e) {
            try {
                error_ = wide(e.what());
            } catch (...) {
            }
            return E_FAIL;
        } catch (...) {
            return E_FAIL;
        }
    }
    void error(wchar_t *text, UINT capacity) noexcept override {
        if (capacity)
            wcsncpy_s(text, capacity, error_.c_str(), _TRUNCATE);
    }
    void release() noexcept override {
        delete this;
    }
};
} // namespace

CaptureChoice chooseCapture(const std::string &requested) {
    if (requested != "auto" && requested != "wgc" && requested != "gdi")
        throw std::invalid_argument("Capture backend must be auto, wgc or gdi");
    if (requested == "gdi")
        return {"gdi", "GDI selected explicitly"};
    auto module = modernModule();
    auto probe =
        module ? reinterpret_cast<ProbeVideoInput>(GetProcAddress(module, "XCastCaptureSupported")) : nullptr;
    bool supported = probe && SUCCEEDED(probe());
    if (module)
        FreeLibrary(module);
    if (supported)
        return {"wgc", "Windows Graphics Capture available"};
    if (requested == "wgc")
        throw std::runtime_error("Windows Graphics Capture unavailable or modern capture DLL missing");
    return {"gdi", "Modern capture unavailable; using Windows 7 compatible GDI"};
}
VideoSource::VideoSource(const Display &display, const VideoMode &mode, const std::string &backend) {
    VideoInputConfig config{reinterpret_cast<HMONITOR>(display.handle), mode.width, mode.height, mode.fps,
                            display.hdr};
    if (backend == "gdi") {
        input_ = new GdiInput(config);
        return;
    }
    module_ = modernModule();
    auto create = module_
                      ? reinterpret_cast<CreateVideoInput>(GetProcAddress(module_, "XCastCreateVideoInput"))
                      : nullptr;
    auto result = create ? create(videoInputAbi, &config, &input_) : E_NOINTERFACE;
    if (FAILED(result)) {
        if (module_)
            FreeLibrary(module_);
        module_ = nullptr;
        check(result, "Create Windows Graphics Capture input");
    }
}
VideoSource::~VideoSource() {
    if (input_)
        input_->release();
    if (module_)
        FreeLibrary(module_);
}
void VideoSource::checked(HRESULT result) {
    if (FAILED(result)) {
        wchar_t message[512]{};
        input_->error(message, 512);
        throw std::runtime_error(*message ? utf8(message)
                                          : "Screen capture input failed: " + errorText(result));
    }
}
void VideoSource::bind(IMFTransform *encoder) {
    checked(input_->bind(encoder));
}
ComPtr<IMFSample> VideoSource::read(Micros timestamp, int fps) {
    ComPtr<IMFSample> sample;
    checked(input_->read(timestamp * 10, 10000000 / fps, &sample));
    return sample;
}
} // namespace xcast::windows
