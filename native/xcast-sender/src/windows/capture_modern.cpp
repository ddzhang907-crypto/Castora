#include "video_input_abi.h"
#include <algorithm>
#include <atomic>
#include <memory>
#include <mutex>
#include <span>
#include <string>
#include <vector>
#include <stdexcept>
#include <d3d10_1.h>
#include <d3d11.h>
#include <dxgi1_2.h>
#include <mfapi.h>
#include <wrl/client.h>
#include <windows.graphics.capture.interop.h>
#include <windows.graphics.directx.direct3d11.interop.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Graphics.Capture.h>
#include <winrt/Windows.Graphics.DirectX.Direct3D11.h>
#include <winrt/Windows.Graphics.DirectX.h>

namespace xcast::windows {
using Microsoft::WRL::ComPtr;
using namespace winrt;
using namespace winrt::Windows::Graphics::Capture;
using namespace winrt::Windows::Graphics::DirectX;
using namespace winrt::Windows::Graphics::DirectX::Direct3D11;
namespace {
using Bytes = std::vector<uint8_t>;
void check(HRESULT hr, const char *) {
    winrt::check_hresult(hr);
}
ComPtr<IMFSample> memorySample(std::span<const uint8_t> bytes, LONGLONG time, LONGLONG duration) {
    ComPtr<IMFMediaBuffer> buffer;
    check(MFCreateMemoryBuffer(DWORD(bytes.size()), &buffer), "Allocate media sample");
    BYTE *data = nullptr;
    check(buffer->Lock(&data, nullptr, nullptr), "Lock media sample");
    std::copy(bytes.begin(), bytes.end(), data);
    buffer->Unlock();
    buffer->SetCurrentLength(DWORD(bytes.size()));
    ComPtr<IMFSample> sample;
    check(MFCreateSample(&sample), "Create media sample");
    sample->AddBuffer(buffer.Get());
    sample->SetSampleTime(time);
    sample->SetSampleDuration(duration);
    return sample;
}
struct CaptureData {
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> context;
    ComPtr<ID3D11Texture2D> latest;
    std::mutex mutex;
    int width{}, height{};
    std::atomic_bool closed{};
    bool ready{};
};
struct Capture {
    // A callback already dispatched by WGC may outlive event revocation.
    std::shared_ptr<CaptureData> data{std::make_shared<CaptureData>()};
    ComPtr<ID3D11Device> &device{data->device};
    ComPtr<ID3D11DeviceContext> &context{data->context};
    ComPtr<ID3D11Texture2D> &latest{data->latest};
    std::mutex &mutex{data->mutex};
    int &width{data->width}, &height{data->height};
    std::atomic_bool &closed{data->closed};
    bool &ready{data->ready};
    GraphicsCaptureItem item{nullptr};
    Direct3D11CaptureFramePool pool{nullptr};
    GraphicsCaptureSession session{nullptr};
    winrt::event_token token{};
    Capture(const VideoInputConfig &display) {
        if (display.hdr)
            throw std::runtime_error("HDR display: turn HDR off before casting");
        if (!GraphicsCaptureSession::IsSupported())
            throw std::runtime_error("Windows Graphics Capture is unavailable");
        ComPtr<IDXGIFactory1> factory;
        check(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "Create DXGI factory");
        ComPtr<IDXGIAdapter1> adapter;
        for (UINT i = 0;; ++i) {
            ComPtr<IDXGIAdapter1> candidate;
            if (factory->EnumAdapters1(i, &candidate) == DXGI_ERROR_NOT_FOUND)
                break;
            bool found = false;
            for (UINT j = 0;; ++j) {
                ComPtr<IDXGIOutput> output;
                if (candidate->EnumOutputs(j, &output) == DXGI_ERROR_NOT_FOUND)
                    break;
                DXGI_OUTPUT_DESC desc{};
                output->GetDesc(&desc);
                if (desc.Monitor == display.monitor) {
                    found = true;
                    break;
                }
            }
            if (found) {
                adapter = candidate;
                break;
            }
        }
        D3D_FEATURE_LEVEL level;
        check(D3D11CreateDevice(adapter.Get(), adapter ? D3D_DRIVER_TYPE_UNKNOWN : D3D_DRIVER_TYPE_HARDWARE,
                                nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
                                nullptr, 0, D3D11_SDK_VERSION, &device, &level, &context),
              "Create capture D3D11 device");
        ComPtr<ID3D10Multithread> multi;
        check(context.As(&multi), "Capture context multithread protection");
        multi->SetMultithreadProtected(TRUE);
        ComPtr<IDXGIDevice> dxgi;
        check(device.As(&dxgi), "Capture DXGI device");
        com_ptr<IInspectable> inspectable;
        check(CreateDirect3D11DeviceFromDXGIDevice(dxgi.Get(), inspectable.put()), "Create WinRT D3D device");
        auto runtimeDevice = inspectable.as<IDirect3DDevice>();
        auto interop = get_activation_factory<GraphicsCaptureItem, IGraphicsCaptureItemInterop>();
        check(interop->CreateForMonitor(display.monitor, guid_of<GraphicsCaptureItem>(), put_abi(item)),
              "Select capture monitor");
        auto size = item.Size();
        width = size.Width;
        height = size.Height;
        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = width;
        desc.Height = height;
        desc.MipLevels = 1;
        desc.ArraySize = 1;
        desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        desc.SampleDesc.Count = 1;
        desc.Usage = D3D11_USAGE_DEFAULT;
        desc.BindFlags = D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;
        check(device->CreateTexture2D(&desc, nullptr, &latest), "Allocate capture texture");
        pool = Direct3D11CaptureFramePool::CreateFreeThreaded(
            runtimeDevice, DirectXPixelFormat::B8G8R8A8UIntNormalized, 2, size);
        token = pool.FrameArrived([shared = data](auto const &sender, auto const &) {
            try {
                if (shared->closed)
                    return;
                auto frame = sender.TryGetNextFrame();
                if (!frame)
                    return;
                if (frame.ContentSize().Width != shared->width ||
                    frame.ContentSize().Height != shared->height) {
                    shared->closed = true;
                    return;
                }
                auto access =
                    frame.Surface()
                        .as<::Windows::Graphics::DirectX::Direct3D11::IDirect3DDxgiInterfaceAccess>();
                ComPtr<ID3D11Texture2D> texture;
                check(access->GetInterface(IID_PPV_ARGS(&texture)), "Read captured texture");
                if (!shared->closed) {
                    // D3D's multithread protection serializes context calls. Never
                    // hold our state mutex across GPU work or a frame-pool callback.
                    shared->context->CopyResource(shared->latest.Get(), texture.Get());
                    std::lock_guard lock(shared->mutex);
                    shared->ready = true;
                }
            } catch (...) {
                shared->closed = true;
            }
        });
        session = pool.CreateCaptureSession(item);
        if (auto optional = session.try_as<IGraphicsCaptureSession2>())
            optional.IsCursorCaptureEnabled(true);
        session.StartCapture();
    }
    ~Capture() {
        closed = true;
        try {
            if (pool)
                pool.FrameArrived(token);
        } catch (...) {
        }
        try {
            if (session)
                session.Close();
        } catch (...) {
        }
        try {
            if (pool)
                pool.Close();
        } catch (...) {
        }
    }
};

class ModernInput final : public VideoInput {
    VideoInputConfig config_;
    Capture capture;
    ComPtr<IMFDXGIDeviceManager> manager;
    ComPtr<ID3D11VideoDevice> videoDevice;
    ComPtr<ID3D11VideoContext> videoContext;
    ComPtr<ID3D11VideoProcessorEnumerator> enumerator;
    ComPtr<ID3D11VideoProcessor> processor;
    ComPtr<ID3D11VideoProcessorInputView> inputView;
    bool gpu{};
    wchar_t error_[512]{};
    HRESULT remember() noexcept {
        auto result = winrt::to_hresult();
        try {
            wcsncpy_s(error_, winrt::to_message().c_str(), _TRUNCATE);
        } catch (...) {
        }
        return result;
    }

  public:
    explicit ModernInput(const VideoInputConfig &config) : config_(config), capture(config) {}
    HRESULT bind(IMFTransform *encoder) noexcept override {
        try {
            UINT resetToken = 0;

            check(MFCreateDXGIDeviceManager(&resetToken, &manager), "Create encoder D3D manager");
            check(manager->ResetDevice(capture.device.Get(), resetToken), "Set encoder device");
            gpu = SUCCEEDED(encoder->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER,
                                                    reinterpret_cast<ULONG_PTR>(manager.Get())));

            check(capture.device.As(&videoDevice), "D3D video device");
            check(capture.context.As(&videoContext), "D3D video context");
            D3D11_VIDEO_PROCESSOR_CONTENT_DESC content{};
            content.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
            content.InputWidth = capture.width;
            content.InputHeight = capture.height;
            content.OutputWidth = config_.width;
            content.OutputHeight = config_.height;
            content.InputFrameRate = {UINT(config_.fps), 1};
            content.OutputFrameRate = content.InputFrameRate;
            content.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;

            check(videoDevice->CreateVideoProcessorEnumerator(&content, &enumerator),
                  "Create GPU scaler enumerator");

            check(videoDevice->CreateVideoProcessor(enumerator.Get(), 0, &processor), "Create GPU scaler");
            D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC inputDesc{};
            inputDesc.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;

            check(videoDevice->CreateVideoProcessorInputView(capture.latest.Get(), enumerator.Get(),
                                                             &inputDesc, &inputView),
                  "Create GPU capture input");
            RECT source{0, 0, capture.width, capture.height},
                destination{0, 0, config_.width, config_.height};
            videoContext->VideoProcessorSetStreamSourceRect(processor.Get(), 0, TRUE, &source);
            videoContext->VideoProcessorSetStreamDestRect(processor.Get(), 0, TRUE, &destination);
            videoContext->VideoProcessorSetOutputTargetRect(processor.Get(), TRUE, &destination);
            videoContext->VideoProcessorSetStreamFrameFormat(processor.Get(), 0,
                                                             D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
            D3D11_VIDEO_PROCESSOR_COLOR_SPACE inputColor{};
            inputColor.RGB_Range = 0;
            videoContext->VideoProcessorSetStreamColorSpace(processor.Get(), 0, &inputColor);
            D3D11_VIDEO_PROCESSOR_COLOR_SPACE outputColor{};
            outputColor.YCbCr_Matrix = 1;
            outputColor.Nominal_Range = 1;
            videoContext->VideoProcessorSetOutputColorSpace(processor.Get(), &outputColor);

            return S_OK;
        } catch (...) {
            return remember();
        }
    }
    HRESULT read(LONGLONG time, LONGLONG duration, IMFSample **result) noexcept override {
        *result = nullptr;
        try {
            if (capture.closed)
                throw std::runtime_error("Capture size changed or capture access was lost");
            {
                std::lock_guard lock(capture.mutex);
                if (!capture.ready)
                    return S_FALSE;
            }
            auto timestamp = time / 10;
            D3D11_TEXTURE2D_DESC desc{};
            desc.Width = config_.width;
            desc.Height = config_.height;
            desc.MipLevels = 1;
            desc.ArraySize = 1;
            desc.Format = DXGI_FORMAT_NV12;
            desc.SampleDesc.Count = 1;
            desc.Usage = D3D11_USAGE_DEFAULT;
            desc.BindFlags = D3D11_BIND_RENDER_TARGET;
            ComPtr<ID3D11Texture2D> texture;
            check(capture.device->CreateTexture2D(&desc, nullptr, &texture), "Allocate bounded NV12 input");
            D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC outputDesc{};
            outputDesc.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
            ComPtr<ID3D11VideoProcessorOutputView> outputView;
            check(videoDevice->CreateVideoProcessorOutputView(texture.Get(), enumerator.Get(), &outputDesc,
                                                              &outputView),
                  "NV12 scaler output");
            D3D11_VIDEO_PROCESSOR_STREAM stream{};
            stream.Enable = TRUE;
            stream.pInputSurface = inputView.Get();
            check(videoContext->VideoProcessorBlt(processor.Get(), outputView.Get(), 0, 1, &stream),
                  "Scale capture on GPU");
            ComPtr<IMFSample> sample;
            if (gpu) {
                ComPtr<IMFMediaBuffer> buffer;
                check(MFCreateDXGISurfaceBuffer(__uuidof(ID3D11Texture2D), texture.Get(), 0, FALSE, &buffer),
                      "Wrap GPU input");
                check(MFCreateSample(&sample), "Create GPU sample");
                sample->AddBuffer(buffer.Get());
                sample->SetSampleTime(timestamp * 10);
                sample->SetSampleDuration(10000000 / config_.fps);
            } else {
                desc.Usage = D3D11_USAGE_STAGING;
                desc.BindFlags = 0;
                desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
                ComPtr<ID3D11Texture2D> staging;
                check(capture.device->CreateTexture2D(&desc, nullptr, &staging), "Allocate staging input");
                capture.context->CopyResource(staging.Get(), texture.Get());
                D3D11_MAPPED_SUBRESOURCE mapped{};
                check(capture.context->Map(staging.Get(), 0, D3D11_MAP_READ, 0, &mapped),
                      "Read NV12 staging");
                Bytes pcm(size_t(config_.width) * config_.height * 3 / 2);
                for (int y = 0; y < config_.height * 3 / 2; ++y)
                    memcpy(pcm.data() + size_t(y) * config_.width,
                           static_cast<uint8_t *>(mapped.pData) + size_t(y) * mapped.RowPitch, config_.width);
                capture.context->Unmap(staging.Get(), 0);
                sample = memorySample(pcm, timestamp * 10, 10000000 / config_.fps);
            }

            sample->SetSampleDuration(duration);
            *result = sample.Detach();
            return S_OK;
        } catch (...) {
            return remember();
        }
    }
    void error(wchar_t *text, UINT capacity) noexcept override {
        if (capacity)
            wcsncpy_s(text, capacity, error_, _TRUNCATE);
    }
    void release() noexcept override {
        delete this;
    }
};
} // namespace
} // namespace xcast::windows
extern "C" __declspec(dllexport) HRESULT WINAPI XCastCaptureSupported() {
    try {
        return winrt::Windows::Graphics::Capture::GraphicsCaptureSession::IsSupported() ? S_OK
                                                                                        : E_NOINTERFACE;
    } catch (...) {
        return winrt::to_hresult();
    }
}
extern "C" __declspec(dllexport) HRESULT WINAPI XCastCreateVideoInput(
    UINT abi, const xcast::windows::VideoInputConfig *config, xcast::windows::VideoInput **result) {
    if (!result)
        return E_POINTER;
    *result = nullptr;
    if (abi != xcast::windows::videoInputAbi || !config)
        return E_INVALIDARG;
    try {
        // WGC may still dispatch revoked callbacks. Keep code mapped until this session process exits.
        HMODULE pinned{};
        if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
                                reinterpret_cast<LPCWSTR>(&XCastCreateVideoInput), &pinned))
            return HRESULT_FROM_WIN32(GetLastError());
        *result = new xcast::windows::ModernInput(*config);
        return S_OK;
    } catch (...) {
        return winrt::to_hresult();
    }
}
