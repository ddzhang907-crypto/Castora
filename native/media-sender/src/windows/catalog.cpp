#include "net.h"
#include "media_sender/windows.h"
#include <shobjidl.h>
#include <propkey.h>
#include <wincodec.h>
#include <wrl/client.h>
#include <algorithm>
#include <fstream>

namespace media_sender {
namespace {
using Microsoft::WRL::ComPtr;
struct ComScope {
    HRESULT result{CoInitializeEx(nullptr, COINIT_MULTITHREADED)};
    ~ComScope() { if (SUCCEEDED(result)) CoUninitialize(); }
};
void checked(HRESULT result) { if (FAILED(result)) throw Error(ErrorCode::File, "Cannot decode image"); }
std::shared_ptr<Thumbnail> imageThumbnail(const std::filesystem::path &path, const std::string &mime) {
    ComPtr<IWICImagingFactory> factory;
    checked(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&factory)));
    ComPtr<IWICBitmapDecoder> decoder;
    checked(factory->CreateDecoderFromFilename(path.c_str(), nullptr, GENERIC_READ, WICDecodeMetadataCacheOnDemand, &decoder));
    GUID container{}; checked(decoder->GetContainerFormat(&container));
    if ((mime == "image/jpeg" && container != GUID_ContainerFormatJpeg) || (mime == "image/png" && container != GUID_ContainerFormatPng))
        throw Error(ErrorCode::Unsupported, "Image contents do not match JPEG/PNG extension");
    ComPtr<IWICBitmapFrameDecode> frame; checked(decoder->GetFrame(0, &frame));
    UINT width{}, height{}; checked(frame->GetSize(&width, &height));
    if (!width || !height || uint64_t(width) * height > 100000000) throw Error(ErrorCode::Unsupported, "Image exceeds 100 megapixels");
    unsigned orientation = 1;
    ComPtr<IWICMetadataQueryReader> metadata;
    if (SUCCEEDED(frame->GetMetadataQueryReader(&metadata))) {
        PROPVARIANT value{};
        if (SUCCEEDED(metadata->GetMetadataByName(L"/app1/ifd/{ushort=274}", &value)) && value.vt == VT_UI2) orientation = value.uiVal;
        PropVariantClear(&value);
    }
    double factor = std::min({1.0, 480.0 / width, 320.0 / height});
    ComPtr<IWICBitmapScaler> scaler; checked(factory->CreateBitmapScaler(&scaler));
    checked(scaler->Initialize(frame.Get(), std::max(1u, UINT(width * factor)), std::max(1u, UINT(height * factor)), WICBitmapInterpolationModeFant));
    ComPtr<IWICBitmapSource> source; checked(scaler.As(&source));
    static const WICBitmapTransformOptions orientations[] = {WICBitmapTransformRotate0, WICBitmapTransformRotate0,
        WICBitmapTransformFlipHorizontal, WICBitmapTransformRotate180, WICBitmapTransformFlipVertical,
        WICBitmapTransformOptions(WICBitmapTransformRotate90 | WICBitmapTransformFlipHorizontal), WICBitmapTransformRotate90,
        WICBitmapTransformOptions(WICBitmapTransformRotate270 | WICBitmapTransformFlipHorizontal), WICBitmapTransformRotate270};
    ComPtr<IWICBitmapFlipRotator> rotated;
    if (orientation > 1 && orientation <= 8) {
        checked(factory->CreateBitmapFlipRotator(&rotated)); checked(rotated->Initialize(source.Get(), orientations[orientation]));
        checked(rotated.As(&source));
    }
    ComPtr<IWICFormatConverter> converter; checked(factory->CreateFormatConverter(&converter));
    checked(converter->Initialize(source.Get(), GUID_WICPixelFormat32bppBGRA, WICBitmapDitherTypeNone, nullptr, 0, WICBitmapPaletteTypeCustom));
    checked(converter->GetSize(&width, &height));
    auto out = std::make_shared<Thumbnail>(); out->width = int(width); out->height = int(height); out->bgra.resize(size_t(width) * height * 4);
    checked(converter->CopyPixels(nullptr, width * 4, UINT(out->bgra.size()), out->bgra.data()));
    return out;
}
std::shared_ptr<Thumbnail> videoThumbnail(const std::filesystem::path &path, int64_t &duration) {
    ComPtr<IShellItem2> item;
    if (FAILED(SHCreateItemFromParsingName(path.c_str(), nullptr, IID_PPV_ARGS(&item)))) return {};
    ULONGLONG ticks{}; if (SUCCEEDED(item->GetUInt64(PKEY_Media_Duration, &ticks))) duration = int64_t(ticks / 10000);
    ComPtr<IShellItemImageFactory> factory;
    if (FAILED(item.As(&factory))) return {};
    HBITMAP bitmap{};
    if (FAILED(factory->GetImage({320, 180}, SIIGBF_THUMBNAILONLY | SIIGBF_BIGGERSIZEOK, &bitmap))) return {};
    struct Owner { HBITMAP value; ~Owner() { DeleteObject(value); } } owner{bitmap};
    BITMAP info{}; GetObjectW(bitmap, sizeof(info), &info);
    if (info.bmWidth < 1 || info.bmHeight < 1 || info.bmWidth > 2048 || info.bmHeight > 2048) return {};
    auto out = std::make_shared<Thumbnail>(); out->width = info.bmWidth; out->height = info.bmHeight;
    out->bgra.resize(size_t(out->width) * out->height * 4);
    BITMAPINFO format{}; format.bmiHeader = {sizeof(BITMAPINFOHEADER), out->width, -out->height, 1, 32, BI_RGB};
    auto dc = GetDC(nullptr);
    auto read = GetDIBits(dc, bitmap, 0, UINT(out->height), out->bgra.data(), &format, DIB_RGB_COLORS);
    ReleaseDC(nullptr, dc); return read ? out : nullptr;
}
class Catalog : public IMediaCatalog {
  public:
    MediaItem inspect(const std::filesystem::path &input, Kind kind, Cancellation c) override {
        c.check(); ComScope com;
        std::error_code error; auto path = std::filesystem::canonical(input, error);
        if (error || !std::filesystem::is_regular_file(path) || path.native().starts_with(L"\\\\"))
            throw Error(ErrorCode::File, "Select a readable local file");
        auto ext = net::lower(net::utf8(path.extension().wstring()));
        MediaItem item; item.path = path; item.title = net::utf8(path.filename().wstring()); item.kind = kind;
        item.bytes = std::filesystem::file_size(path);
        if (!item.bytes) throw Error(ErrorCode::File, "Empty file: " + item.title);
        if (kind == Kind::Video) {
            if (ext != ".mp4") throw Error(ErrorCode::Unsupported, "Video must be MP4: " + item.title);
            std::ifstream file(path, std::ios::binary); char header[12]{}; file.read(header, sizeof(header));
            if (file.gcount() != sizeof(header) || std::string_view(header + 4, 4) != "ftyp")
                throw Error(ErrorCode::Unsupported, "File is not an MP4 container: " + item.title);
            item.mime = "video/mp4"; item.thumbnail = videoThumbnail(path, item.durationMs);
        } else {
            if (ext != ".jpg" && ext != ".jpeg" && ext != ".png") throw Error(ErrorCode::Unsupported, "Image must be JPEG or PNG: " + item.title);
            item.mime = ext == ".png" ? "image/png" : "image/jpeg"; item.thumbnail = imageThumbnail(path, item.mime);
        }
        c.check(); return item;
    }
};
}
std::shared_ptr<IMediaCatalog> makeWindowsCatalog() { return std::make_shared<Catalog>(); }
} // namespace media_sender
