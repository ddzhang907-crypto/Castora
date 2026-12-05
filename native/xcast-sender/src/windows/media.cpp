#include "platform.h"
#include "video_input.h"
#include "compat.h"
#include "encoder_diagnostics.h"
#include <algorithm>
#include <audioclient.h>
#include <avrt.h>
#include <mmdeviceapi.h>
#include <opus.h>
#include <wmcodecdsp.h>

namespace xcast::windows {
namespace {
struct Foundation {
    Foundation() {
        check(MFStartup(MF_VERSION, MFSTARTUP_LITE), "Media Foundation startup");
    }
    ~Foundation() {
        MFShutdown();
    }
};
struct MfThread {
    DWORD task{};
    HANDLE handle{AvSetMmThreadCharacteristicsW(L"Games", &task)};
    ~MfThread() {
        if (handle)
            AvRevertMmThreadCharacteristics(handle);
    }
};
ComPtr<IMFMediaType> videoType(const Selection &s, bool output) {
    ComPtr<IMFMediaType> type;
    check(MFCreateMediaType(&type), "Create video type");
    check(type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video), "Video major type");
    check(type->SetGUID(MF_MT_SUBTYPE, output ? (s.mode.mime=="video/hevc" ? MFVideoFormat_HEVC : MFVideoFormat_H264) : MFVideoFormat_NV12), "Video subtype");
    check(MFSetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, s.mode.width, s.mode.height), "Video dimensions");
    check(MFSetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, s.mode.fps, 1), "Video frame rate");
    MFSetAttributeRatio(type.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (output) {
        check(type->SetUINT32(MF_MT_AVG_BITRATE, s.bitrate), "Video bitrate");
        check(type->SetUINT32(MF_MT_MPEG2_PROFILE, s.mode.profile), "AVC profile");
        check(type->SetUINT32(MF_MT_MPEG2_LEVEL, s.mode.level), "AVC level");
    }
    return type;
}
HRESULT codecSet(IMFTransform *transform, const GUID &key, ULONG value) {
    ComPtr<ICodecAPI> codec;
    if (SUCCEEDED(transform->QueryInterface(IID_PPV_ARGS(&codec)))) {
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_UI4;
        v.ulVal = value;
        return codec->SetValue(&key, &v);
    }
    return E_NOINTERFACE;
}
bool videoRate(IMFTransform *transform, int bitrate, uint32_t generation) {
    auto mean = codecSet(transform, CODECAPI_AVEncCommonMeanBitRate, bitrate);
    // H.264 HRD is bytes. Bound bursts to 100ms on both WGC and GDI, including
    // later bitrate reductions. Unsupported controls do not break Win7 drivers.
    auto buffer = codecSet(transform, CODECAPI_AVEncCommonBufferSize, bitrate / 80);
    log("video rate target=" + std::to_string(bitrate) + " hrdBytes=" + std::to_string(bitrate / 80) +
        " meanResult=" + std::to_string(mean) + " hrdResult=" + std::to_string(buffer) +
        " generation=" + std::to_string(generation));
    logEncoderConfiguration(transform, "after_rate_set", generation, bitrate);
    return mean == S_OK; // S_FALSE means read-only, not an applied rate change.
}
HRESULT codecBool(IMFTransform *transform, const GUID &key, bool value) {
    ComPtr<ICodecAPI> codec;
    if (SUCCEEDED(transform->QueryInterface(IID_PPV_ARGS(&codec)))) {
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_BOOL;
        v.boolVal = value ? VARIANT_TRUE : VARIANT_FALSE;
        return codec->SetValue(&key, &v);
    }
    return E_NOINTERFACE;
}
std::vector<ComPtr<IMFActivate>> hardwareEncoders(bool hevc = false) {
    MFT_REGISTER_TYPE_INFO input{MFMediaType_Video, MFVideoFormat_NV12},
        output{MFMediaType_Video, hevc ? MFVideoFormat_HEVC : MFVideoFormat_H264};
    IMFActivate **list = nullptr;
    UINT32 count = 0;
    check(MFTEnumEx(MFT_CATEGORY_VIDEO_ENCODER, MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER, &input,
                    &output, &list, &count),
          "Enumerate H.264 hardware encoders");
    std::vector<ComPtr<IMFActivate>> result;
    for (UINT32 i = 0; i < count; ++i) {
        ComPtr<IMFActivate> a;
        a.Attach(list[i]);
        result.push_back(a);
    }
    CoTaskMemFree(list);
    return result;
}
std::string encoderName(IMFActivate *activation) {
    wchar_t *value = nullptr;
    UINT32 size = 0;
    if (SUCCEEDED(activation->GetAllocatedString(MFT_FRIENDLY_NAME_Attribute, &value, &size))) {
        std::string s = utf8(std::wstring(value, size));
        CoTaskMemFree(value);
        return s;
    }
    return "MF hardware AVC";
}
struct HardwareEncoder {
    ComPtr<IMFActivate> activation;
    ComPtr<IMFTransform> transform;
    HardwareEncoder(ComPtr<IMFActivate> a, ComPtr<IMFTransform> t)
        : activation(std::move(a)), transform(std::move(t)) {}
    HardwareEncoder(HardwareEncoder &&) = default;
    HardwareEncoder(const HardwareEncoder &) = delete;
    ~HardwareEncoder() {
        if (activation)
            activation->ShutdownObject();
    }
    IMFTransform *Get() const {
        return transform.Get();
    }
    IMFTransform *operator->() const {
        return Get();
    }
    template <class T> HRESULT As(T value) const {
        return transform.As(value);
    }
};
HardwareEncoder encoderFor(const Selection &s, std::string *name = nullptr, uint32_t generation = 0) {
    for (auto &activation : hardwareEncoders(s.mode.mime=="video/hevc")) {
        ComPtr<IMFTransform> transform;
        if (FAILED(activation->ActivateObject(IID_PPV_ARGS(&transform))))
            continue;
        HardwareEncoder owned(activation, transform);
        ComPtr<IMFAttributes> attributes;
        if (SUCCEEDED(transform->GetAttributes(&attributes)))
            attributes->SetUINT32(MF_TRANSFORM_ASYNC_UNLOCK, TRUE);
        auto lowLatency = codecBool(transform.Get(), CODECAPI_AVLowLatencyMode, true);
        auto bPictures = codecSet(transform.Get(), CODECAPI_AVEncMPVDefaultBPictureCount, 0);
        auto rateControl = codecSet(transform.Get(), CODECAPI_AVEncCommonRateControlMode, eAVEncCommonRateControlMode_CBR);
        auto gop = codecSet(transform.Get(), CODECAPI_AVEncMPVGOPSize, s.mode.fps * 2);
        auto out = videoType(s, true), in = videoType(s, false);
        if (SUCCEEDED(transform->SetOutputType(0, out.Get(), 0)) &&
            SUCCEEDED(transform->SetInputType(0, in.Get(), 0))) {
            if (name) {
                *name = encoderName(activation.Get());
                log("encoder_diag event=encoder_selected generation=" + std::to_string(generation) +
                    " name=" + *name + " mime=" + s.mode.mime +
                    " lowLatencySetHr=" + std::to_string(lowLatency) + " bPicturesSetHr=" + std::to_string(bPictures) +
                    " cbrSetHr=" + std::to_string(rateControl) + " gopSetHr=" + std::to_string(gop));
                logEncoderConfiguration(transform.Get(), "after_types", generation, s.bitrate, true);
            }
            return owned;
        }
    }
    throw std::runtime_error("No hardware H.264 encoder accepts the selected Baseline mode");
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
ComPtr<IMFSample> outputSample(IMFTransform *transform, DWORD minimum = 4 * 1024 * 1024) {
    MFT_OUTPUT_STREAM_INFO info{};
    check(transform->GetOutputStreamInfo(0, &info), "Query transform output");
    if (info.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)
        return {};
    if (info.cbSize > maxAccessUnit)
        throw std::runtime_error("Encoder output allocation exceeds 4 MiB");
    ComPtr<IMFMediaBuffer> buffer;
    check(MFCreateMemoryBuffer(std::max(info.cbSize, minimum), &buffer), "Allocate transform output");
    ComPtr<IMFSample> sample;
    check(MFCreateSample(&sample), "Create transform output");
    sample->AddBuffer(buffer.Get());
    return sample;
}
Bytes sampleBytes(IMFSample *sample) {
    ComPtr<IMFMediaBuffer> buffer;
    check(sample->ConvertToContiguousBuffer(&buffer), "Read encoded sample");
    BYTE *data = nullptr;
    DWORD length = 0;
    check(buffer->Lock(&data, nullptr, &length), "Lock encoded sample");
    if (length > maxAccessUnit) {
        buffer->Unlock();
        throw std::runtime_error("Encoded access unit exceeds 4 MiB");
    }
    Bytes b(data, data + length);
    buffer->Unlock();
    return b;
}
bool output(IMFTransform *transform, ComPtr<IMFSample> &sample, DWORD minimum = 4 * 1024 * 1024) {
    sample = outputSample(transform, minimum);
    MFT_OUTPUT_DATA_BUFFER data{};
    data.pSample = sample.Get();
    DWORD status = 0;
    HRESULT hr = transform->ProcessOutput(0, 1, &data, &status);
    if (data.pEvents)
        data.pEvents->Release();
    if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT)
        return false;
    if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
        log("transform output format changed");
        ComPtr<IMFMediaType> type;
        check(transform->GetOutputAvailableType(0, 0, &type), "Output format change");
        check(transform->SetOutputType(0, type.Get(), 0), "Apply output format");
        return false;
    }
    check(hr, "Drain transform");
    if (data.dwStatus == MFT_OUTPUT_DATA_BUFFER_NO_SAMPLE)
        return false;
    if (!sample && data.pSample)
        sample.Attach(data.pSample);
    return sample != nullptr;
}
AvcFormat sequenceHeader(IMFTransform *transform, bool hevc) {
    ComPtr<IMFMediaType> type;
    if (FAILED(transform->GetOutputCurrentType(0, &type)))
        return {};
    UINT32 size = 0;
    if (FAILED(type->GetBlobSize(MF_MT_MPEG_SEQUENCE_HEADER, &size)) || !size || size > 8192)
        return {};
    Bytes b(size);
    if (FAILED(type->GetBlob(MF_MT_MPEG_SEQUENCE_HEADER, b.data(), size, nullptr)))
        return {};
    try {
        if (hevc && b[0]==1) {
            if (b.size()<23) return {};
            size_t p=23; unsigned arrays=b[22]; AvcFormat f;
            for (unsigned a=0;a<arrays;++a) {
                if (p+3>b.size()) return {};
                unsigned nalType=b[p++]&63, count=read16(b,p); p+=2;
                for (unsigned i=0;i<count;++i) {
                    auto nalSize=read16(b,p); p+=2;
                    if (nalSize<2 || p+nalSize>b.size()) return {};
                    Bytes nal(b.begin()+p,b.begin()+p+nalSize); p+=nalSize;
                    if (nalType==32) f.vps=nal;
                    if (nalType==33) f.sps=nal;
                    if (nalType==34) f.pps=nal;
                }
            }
            return f;
        }
        if (b[0] == 1 && b.size() >= 7) {
            AvcFormat f;
            size_t p = 6;
            unsigned count = b[5] & 31;
            for (unsigned i = 0; i < count; ++i) {
                auto n = read16(b, p);
                p += 2;
                if (p + n > b.size())
                    return {};
                f.sps.assign(b.begin() + p, b.begin() + p + n);
                p += n;
            }
            if (p >= b.size())
                return {};
            count = b[p++];
            for (unsigned i = 0; i < count; ++i) {
                auto n = read16(b, p);
                p += 2;
                if (p + n > b.size())
                    return {};
                f.pps.assign(b.begin() + p, b.begin() + p + n);
                p += n;
            }
            return f;
        }
        return avcFormat(b,hevc);
    } catch (...) {
        return {};
    }
}
ComPtr<IMFMediaType> pcmType() {
    ComPtr<IMFMediaType> type;
    check(MFCreateMediaType(&type), "Create PCM type");
    type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
    type->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_PCM);
    type->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, 2);
    type->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, 48000);
    type->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
    type->SetUINT32(MF_MT_AUDIO_BLOCK_ALIGNMENT, 4);
    type->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, 192000);
    type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
    return type;
}
ComPtr<IMFTransform> aacEncoder() {
    ComPtr<IMFTransform> transform;
    check(CoCreateInstance(CLSID_AACMFTEncoder, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&transform)),
          "Create AAC encoder");
    ComPtr<IMFMediaType> out;
    MFCreateMediaType(&out);
    out->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
    out->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC);
    out->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, 2);
    out->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, 48000);
    out->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
    out->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, 16000);
    out->SetUINT32(MF_MT_AAC_PAYLOAD_TYPE, 0);
    out->SetUINT32(MF_MT_AAC_AUDIO_PROFILE_LEVEL_INDICATION, 0x29);
    check(transform->SetOutputType(0, out.Get(), 0), "Configure AAC output");
    auto in = pcmType();
    check(transform->SetInputType(0, in.Get(), 0), "Configure AAC PCM input");
    return transform;
}
class WindowsMedia final : public MediaPipeline {
    Display display_;
    CaptureChoice capture_;
    std::jthread video_, audio_;
    std::atomic<int> target_{};
    std::atomic<int> rateRestart_{};
    std::atomic_bool idr_{}, sending_{}, refreshRate_{};
    mutable std::mutex formatMutex_;
    std::condition_variable formatChanged_;
    AvcFormat format_;
    std::string videoError_;
    bool encodedKey_{};
    std::atomic_bool audioReady_{}, audioFailed_{};

  public:
    explicit WindowsMedia(Display display, const std::string &backend)
        : display_(std::move(display)), capture_(chooseCapture(backend)) {}
    ~WindowsMedia() {
        stopAudio();
        stopVideo();
    }
    Capabilities capabilities() override {
        ComScope com;
        Capabilities c;
        c.opus = true;
        try {
            auto encoder = aacEncoder();
            c.aac = true;
        } catch (...) {
        }
        auto candidates=videoCandidates(display_.width,display_.height);
        auto hevcCandidates=candidates;
        for (auto& m:hevcCandidates) { m.mime="video/hevc";m.profile=1;m.level=hevcLevel(m.width,m.height,m.fps);m.maximum=40000000; }
        candidates.insert(candidates.end(),hevcCandidates.begin(),hevcCandidates.end());
        for (auto &mode : candidates) {
            if (capture_.backend == "gdi" && mode.fps > 30)
                continue;
            try {
                std::string name;
                auto encoder = encoderFor({mode, std::min(mode.maximum, 8000000), 0}, &name);
                auto actual = mode;
                actual.codec = name;
                ComPtr<ICodecAPI> codec;
                VARIANT low{}, high{}, step{};
                if (SUCCEEDED(encoder.As(&codec)) &&
                    SUCCEEDED(
                        codec->GetParameterRange(&CODECAPI_AVEncCommonMeanBitRate, &low, &high, &step)) &&
                    low.vt == VT_UI4 && high.vt == VT_UI4 && low.ulVal <= high.ulVal &&
                    high.ulVal <= INT_MAX) {
                    actual.minimum = std::max(actual.minimum, int(low.ulVal));
                    actual.maximum = std::min(actual.maximum, int(high.ulVal));
                } else {
                    // When a driver cannot expose a range, validate both advertised endpoints.
                    for (int endpoint : {actual.minimum, actual.maximum}) {
                        auto type = videoType({actual, endpoint, 0}, true);
                        check(encoder->SetOutputType(0, type.Get(), 0), "Validate hardware bitrate endpoint");
                    }
                }
                VariantClear(&low);
                VariantClear(&high);
                VariantClear(&step);
                if (actual.minimum > actual.maximum)
                    continue;
                c.video.push_back(actual);
            } catch (...) {
            }
        }
        return c;
    }
    AvcFormat prepareVideo(const Selection &selection, uint32_t generation, Output output) override {
        stopVideo();
        target_ = selection.bitrate;
        rateRestart_ = 0;
        refreshRate_ = false;
        sending_ = false;
        idr_ = true;
        {
            std::lock_guard lock(formatMutex_);
            format_ = {};
            videoError_.clear();
            encodedKey_ = false;
        }
        video_ = std::jthread([this, selection, generation, output](auto token) {
            videoRun(token, selection, generation, output);
        });
        std::unique_lock lock(formatMutex_);
        if (!formatChanged_.wait_for(lock, std::chrono::seconds(8), [&] {
                return !videoError_.empty() || (encodedKey_ && !format_.sps.empty() && !format_.pps.empty());
            }))
            throw std::runtime_error("Hardware encoder produced no valid keyframe/SPS/PPS within 8 seconds");
        if (!videoError_.empty())
            throw std::runtime_error(videoError_);
        validateVideo(format_, selection.mode);
        return format_;
    }
    void startVideo() override {
        idr_ = true;
        sending_ = true;
    }
    void stopVideo() override {
        sending_ = false;
        video_.request_stop();
        if (video_.joinable())
            video_.join();
    }
    void bitrate(int value) override {
        target_ = value;
        refreshRate_ = true;
    }
    std::optional<int> takeVideoRateRestart() override {
        if (rateRestart_.exchange(0))
            return target_.load();
        return {};
    }
    void requestIdr() override {
        idr_ = true;
    }
    void stopAudio() override {
        audio_.request_stop();
        if (audio_.joinable())
            audio_.join();
    }
    std::string videoFailure() const override {
        std::lock_guard lock(formatMutex_);
        return videoError_;
    }
    bool audioHealthy() const override {
        return audioReady_ && !audioFailed_;
    }
    bool startAudio(bool opus, uint32_t generation, Output output) override {
        stopAudio();
        audioReady_ = audioFailed_ = false;
        audio_ = std::jthread(
            [this, opus, generation, output](auto token) { audioRun(token, opus, generation, output); });
        for (int i = 0; i < 200 && !audioReady_ && !audioFailed_; ++i)
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        if (!audioReady_ || audioFailed_) {
            stopAudio();
            return false;
        }
        return true;
    }

  private:
    void updateFormat(const AvcFormat &next) {
        std::lock_guard lock(formatMutex_);
        if (!next.vps.empty()) format_.vps=next.vps;
        if (!next.sps.empty())
            format_.sps = next.sps;
        if (!next.pps.empty())
            format_.pps = next.pps;
        if (!format_.sps.empty() && !format_.pps.empty())
            formatChanged_.notify_all();
    }
    void videoRun(std::stop_token token, Selection selection, uint32_t generation, const Output &consume) {
        try {
            ComScope com;
            MfThread priority;
            VideoSource capture(display_, selection.mode, capture_.backend);
            std::string name;
            auto transform = encoderFor(selection, &name, generation);
            log("video encoder=" + name + " mode=" + std::to_string(selection.mode.width) + "x" +
                std::to_string(selection.mode.height) + "@" + std::to_string(selection.mode.fps));
            capture.bind(transform.Get());
            logEncoderConfiguration(transform.Get(), "after_capture_bind", generation, selection.bitrate);
            log("capture backend=" + capture_.backend);
            codecBool(transform.Get(), CODECAPI_AVLowLatencyMode, true);
            videoRate(transform.Get(), selection.bitrate, generation);
            ComPtr<IMFAttributes> attributes;
            UINT32 asynchronous = 0;
            if (SUCCEEDED(transform->GetAttributes(&attributes)))
                attributes->GetUINT32(MF_TRANSFORM_ASYNC, &asynchronous);
            ComPtr<IMFMediaEventGenerator> events;
            if (asynchronous)
                check(transform.As(&events), "Async encoder events");
            log("video asynchronous=" + std::to_string(asynchronous));
            check(transform->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0), "Begin video encoding");
            check(transform->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0), "Start video encoding");
            logEncoderConfiguration(transform.Get(), "after_start", generation, selection.bitrate);
            int needsInput = asynchronous ? 0 : 1, haveOutput = 0, inflight = 0, applied = selection.bitrate;
            Micros next = now();
            bool waitingKey = true;
            uint64_t frames = 0;
            VideoEncodeLatency latency;
            EncoderOutputDiagnostics encoderDiagnostics;
            bool firstEncoderOutput = true, firstEncoderInput = true;
            Micros latencyAt = now() + 2000000;
            while (!token.stop_requested()) {
                if (events) {
                    for (int n = 0; n < 32; ++n) {
                        ComPtr<IMFMediaEvent> event;
                        auto hr = events->GetEvent(MF_EVENT_FLAG_NO_WAIT, &event);
                        if (hr == MF_E_NO_EVENTS_AVAILABLE)
                            break;
                        check(hr, "Encoder event");
                        MediaEventType type;
                        event->GetType(&type);
                        HRESULT status;
                        event->GetStatus(&status);
                        check(status, "Encoder asynchronous status");
                        if (type == METransformNeedInput)
                            ++needsInput;
                        if (type == METransformHaveOutput)
                            ++haveOutput;
                    }
                }
                for (int n = 0; n < 16 && (!asynchronous || haveOutput > 0); ++n) {
                    ComPtr<IMFSample> encoded;
                    // Each HaveOutput event permits exactly one ProcessOutput call,
                    // including a format change or an output without a sample.
                    if (asynchronous)
                        --haveOutput;
                    if (!output(transform.Get(), encoded))
                        break;
                    auto encodedAt = now();
                    inflight = std::max(0, inflight - 1);
                    auto bytes = sampleBytes(encoded.Get());
                    updateFormat(sequenceHeader(transform.Get(),selection.mode.mime=="video/hevc"));
                    bool key = false;
                    try {
                        auto nals = avcNals(bytes);
                        bool hevc=selection.mode.mime=="video/hevc";
                        for (auto &nal : nals) {
                            int type=videoNalType(nal,hevc);
                            encoderDiagnostics.nal(unsigned(type), nal.size());
                            if (hevc && type==32) updateFormat({{},{},nal});
                            if (hevc ? type>=16 && type<=21 : type==5)
                                key = true;
                            if (type==(hevc ? 33 : 7))
                                updateFormat({nal, {}});
                            if (type==(hevc ? 34 : 8))
                                updateFormat({{}, nal});
                        }
                    } catch (...) {
                        encoderDiagnostics.parseError();
                        continue;
                    }
                    encoderDiagnostics.output(encoded.Get(), bytes.size(), key);
                    if (firstEncoderOutput) {
                        firstEncoderOutput = false;
                        logEncoderConfiguration(transform.Get(), "first_output", generation, applied);
                    }
                    LONGLONG pts = 0;
                    if (key) {
                        std::lock_guard lock(formatMutex_);
                        encodedKey_ = true;
                        formatChanged_.notify_all();
                    }
                    encoded->GetSampleTime(&pts);
                    auto timing = latency.output(pts / 10, encodedAt);
                    if (!sending_) {
                        waitingKey = true;
                        continue;
                    }
                    if (waitingKey && !key)
                        continue;
                    waitingKey = false;
                    timing.queued = now();
                    consume({Track::Video, generation, pts / 10, pts / 10, key, std::move(bytes), timing});
                    ++frames;
                }
                if (!token.stop_requested() && needsInput > 0 && inflight < 4 && now() >= next) {
                    Micros timestamp = now();
                    next = std::max(next + 1000000 / selection.mode.fps, timestamp + 1);
                    auto refreshRate = refreshRate_.exchange(false);
                    if (target_ != applied || refreshRate) {
                        applied = target_;
                        if (!videoRate(transform.Get(), applied, generation) && applied != selection.bitrate) {
                            rateRestart_ = applied;
                            log("video rate requires track restart target=" + std::to_string(applied));
                        }
                    }
                    if (idr_.exchange(false)) {
                        encoderDiagnostics.forcedKey();
                        codecSet(transform.Get(), CODECAPI_AVEncVideoForceKeyFrame, 1);
                    }
                    auto captureBegin = now();
                    auto sample = capture.read(timestamp, selection.mode.fps);
                    auto captureReady = now();
                    if (!sample) {
                        waitFor(2000);
                        continue;
                    }
                    auto submittedAt = now();
                    auto hr = transform->ProcessInput(0, sample.Get(), 0);
                    encoderDiagnostics.input(hr);
                    if (firstEncoderInput && SUCCEEDED(hr)) {
                        firstEncoderInput = false;
                        LONGLONG pts{}, duration{};
                        auto ptsHr = sample->GetSampleTime(&pts), durationHr = sample->GetSampleDuration(&duration);
                        log("encoder_diag event=first_input generation=" + std::to_string(generation) +
                            " requestedFps=" + std::to_string(selection.mode.fps) + " pts100ns=" + std::to_string(pts) +
                            " duration100ns=" + std::to_string(duration) + " ptsHr=" + std::to_string(ptsHr) +
                            " durationHr=" + std::to_string(durationHr));
                    }
                    if (hr != MF_E_NOTACCEPTING) {
                        check(hr, "Submit video input");
                        latency.input(timestamp, captureBegin, captureReady, submittedAt);
                        ++inflight;
                        if (asynchronous)
                            --needsInput;
                    }
                }
                if (now() >= latencyAt) {
                    latencyAt = now() + 2000000;
                    log("latency stage=encode generation=" + std::to_string(generation) +
                        " backend=" + capture_.backend + " window=rolling512 " + latency.summary());
                    encoderDiagnostics.report(generation, applied, selection.mode.fps, selection.mode.mime == "video/hevc");
                }
                waitFor(1000);
            }
            log("video flushing");
            transform->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
            transform->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
            log("video stopped frames=" + std::to_string(frames));
        } catch (const std::exception &e) {
            std::lock_guard lock(formatMutex_);
            videoError_ = e.what();
            formatChanged_.notify_all();
            log(videoError_);
        }
    }
    void audioRun(std::stop_token token, bool useOpus, uint32_t generation, const Output &consume) {
        try {
            ComScope com;
            MfThread priority;
            ComPtr<IMMDeviceEnumerator> enumerator;
            check(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                   IID_PPV_ARGS(&enumerator)),
                  "Audio devices");
            std::unique_ptr<OpusEncoder, decltype(&opus_encoder_destroy)> opus(nullptr, opus_encoder_destroy);
            ComPtr<IMFTransform> aac;
            if (useOpus) {
                int error;
                opus.reset(opus_encoder_create(48000, 2, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &error));
                if (!opus || error != OPUS_OK)
                    throw std::runtime_error("Cannot create Opus encoder");
                opus_encoder_ctl(opus.get(), OPUS_SET_BITRATE(128000));
                opus_encoder_ctl(opus.get(), OPUS_SET_VBR(1));
                opus_encoder_ctl(opus.get(), OPUS_SET_VBR_CONSTRAINT(1));
                opus_encoder_ctl(opus.get(), OPUS_SET_COMPLEXITY(5));
            } else {
                aac = aacEncoder();
                aac->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
                aac->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
            }
            Micros lastPts = 0;
            int64_t timestampRemainder = 0;
            uint64_t count = 0;
            while (!token.stop_requested()) {
                ComPtr<IMMDevice> device;
                check(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device),
                      "Default system playback device");
                LPWSTR rawId = nullptr;
                check(device->GetId(&rawId), "Playback device identity");
                std::wstring deviceId(rawId);
                CoTaskMemFree(rawId);
                ComPtr<IAudioClient> client;
                check(device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, &client),
                      "Activate loopback");
                WAVEFORMATEX *rawFormat = nullptr;
                check(client->GetMixFormat(&rawFormat), "Playback mix format");
                std::unique_ptr<WAVEFORMATEX, decltype(&CoTaskMemFree)> format(rawFormat, CoTaskMemFree);
                bool eventDriven = windowsAtLeast(10, 0, 15063);
                REFERENCE_TIME period = 100000;
                client->GetDevicePeriod(&period, nullptr);
                check(client->Initialize(AUDCLNT_SHAREMODE_SHARED,
                                         AUDCLNT_STREAMFLAGS_LOOPBACK |
                                             (eventDriven ? AUDCLNT_STREAMFLAGS_EVENTCALLBACK : 0),
                                         0, 0, format.get(), nullptr),
                      "Initialize system audio capture");
                Handle event{CreateEventW(nullptr, FALSE, FALSE, nullptr)};
                if (eventDriven)
                    check(client->SetEventHandle(event), "Audio capture event");
                ComPtr<IAudioCaptureClient> capture;
                check(client->GetService(IID_PPV_ARGS(&capture)), "Loopback capture client");
                ComPtr<IMFTransform> resampler;
                check(CoCreateInstance(CLSID_CResamplerMediaObject, nullptr, CLSCTX_INPROC_SERVER,
                                       IID_PPV_ARGS(&resampler)),
                      "Create audio resampler");
                ComPtr<IMFMediaType> input;
                MFCreateMediaType(&input);
                check(MFInitMediaTypeFromWaveFormatEx(input.Get(), format.get(),
                                                      sizeof(WAVEFORMATEX) + format->cbSize),
                      "Loopback format");
                check(resampler->SetInputType(0, input.Get(), 0), "Resampler input");
                auto out = pcmType();
                check(resampler->SetOutputType(0, out.Get(), 0), "Resampler output");
                resampler->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
                resampler->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
                check(client->Start(), "Start system audio");
                audioReady_ = true;
                std::vector<int16_t> pcm;
                pcm.reserve(8192);
                Micros pcmPts = 0, nextDeviceCheck = now() + 1000000;
                bool changed = false;
                while (!token.stop_requested() && !changed) {
                    if (eventDriven)
                        WaitForSingleObject(event, 20);
                    else
                        waitFor(std::clamp<Micros>(period / 20, 1000, 10000));
                    UINT32 available = 0;
                    auto hr = capture->GetNextPacketSize(&available);
                    if (hr == AUDCLNT_E_DEVICE_INVALIDATED)
                        break;
                    check(hr, "Read audio packet size");
                    while (available) {
                        BYTE *data = nullptr;
                        UINT32 frames = 0;
                        DWORD flags = 0;
                        UINT64 position = 0, qpc = 0;
                        check(capture->GetBuffer(&data, &frames, &flags, &position, &qpc),
                              "Read loopback samples");
                        Bytes bytes(size_t(frames) * format->nBlockAlign);
                        if (!(flags & AUDCLNT_BUFFERFLAGS_SILENT))
                            memcpy(bytes.data(), data, bytes.size());
                        capture->ReleaseBuffer(frames);
                        Micros captured =
                            (flags & AUDCLNT_BUFFERFLAGS_TIMESTAMP_ERROR) ? now() : Micros(qpc / 10);
                        if (flags & AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY) {
                            pcm.clear();
                            resampler->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
                        }
                        auto sample = memorySample(bytes, captured * 10,
                                                   LONGLONG(frames) * 10000000 / format->nSamplesPerSec);
                        check(resampler->ProcessInput(0, sample.Get(), 0), "Resample captured audio");
                        for (int n = 0; n < 16; ++n) {
                            ComPtr<IMFSample> converted;
                            if (!output(resampler.Get(), converted, 65536))
                                break;
                            auto convertedBytes = sampleBytes(converted.Get());
                            LONGLONG time = captured * 10;
                            converted->GetSampleTime(&time);
                            if (pcm.empty())
                                pcmPts = std::max(lastPts, time / 10);
                            auto offset = pcm.size();
                            pcm.resize(offset + convertedBytes.size() / 2);
                            memcpy(pcm.data() + offset, convertedBytes.data(), convertedBytes.size());
                            size_t frameSamples = useOpus ? 960 : 2048;
                            while (pcm.size() >= frameSamples) {
                                Micros pts = std::max(pcmPts, lastPts);
                                if (useOpus) {
                                    Bytes packet(1184);
                                    int size = opus_encode(opus.get(), pcm.data(), 480, packet.data(),
                                                           int(packet.size()));
                                    if (size < 0)
                                        throw std::runtime_error(opus_strerror(size));
                                    packet.resize(size);
                                    consume({Track::Audio, generation, pts, now(), false, std::move(packet)});
                                } else {
                                    auto audioSample = memorySample(
                                        {reinterpret_cast<uint8_t *>(pcm.data()), frameSamples * 2}, pts * 10,
                                        1024LL * 10000000 / 48000);
                                    check(aac->ProcessInput(0, audioSample.Get(), 0), "Encode AAC");
                                    for (int k = 0; k < 8; ++k) {
                                        ComPtr<IMFSample> encoded;
                                        if (!output(aac.Get(), encoded, 4096))
                                            break;
                                        LONGLONG encodedTime = pts * 10;
                                        encoded->GetSampleTime(&encodedTime);
                                        auto packet = sampleBytes(encoded.Get());
                                        consume({Track::Audio, generation, encodedTime / 10, now(), false,
                                                 std::move(packet)});
                                    }
                                }
                                pcm.erase(pcm.begin(), pcm.begin() + frameSamples);
                                auto advance = (useOpus ? 480LL : 1024LL) * 1000000 + timestampRemainder;
                                pcmPts = pts + advance / 48000;
                                timestampRemainder = advance % 48000;
                                lastPts = pcmPts;
                                ++count;
                            }
                            if (pcm.size() > 16384)
                                throw std::runtime_error("Audio resampler queue overflow");
                        }
                        check(capture->GetNextPacketSize(&available), "Next loopback packet");
                    }
                    if (now() >= nextDeviceCheck) {
                        nextDeviceCheck = now() + 1000000;
                        ComPtr<IMMDevice> current;
                        if (FAILED(enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &current))) {
                            changed = true;
                        } else {
                            LPWSTR id = nullptr;
                            if (SUCCEEDED(current->GetId(&id))) {
                                changed = deviceId != id;
                                CoTaskMemFree(id);
                            }
                        }
                    }
                }
                client->Stop();
                resampler->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
                if (changed)
                    log("default playback device changed; reopening loopback");
            }
            log("audio stopped packets=" + std::to_string(count));
        } catch (const std::exception &e) {
            audioFailed_ = true;
            log(std::string("system audio unavailable: ") + e.what());
        }
    }
};
} // namespace
struct PlatformLifetime::Impl {
    ComScope com;
    Foundation foundation;
    explicit Impl(bool windowThread) : com(windowThread ? COINIT_APARTMENTTHREADED : COINIT_MULTITHREADED) {}
};
PlatformLifetime::PlatformLifetime(bool windowThread) : impl_(std::make_unique<Impl>(windowThread)) {}
PlatformLifetime::~PlatformLifetime() = default;
std::vector<Display> displays() {
    ComScope com;
    std::vector<Display> result;
    EnumDisplayMonitors(
        nullptr, nullptr,
        [](HMONITOR monitor, HDC, LPRECT, LPARAM context) -> BOOL {
            auto &out = *reinterpret_cast<std::vector<Display> *>(context);
            MONITORINFOEXW info{};
            info.cbSize = sizeof(info);
            if (GetMonitorInfoW(monitor, &info))
                out.push_back({reinterpret_cast<uintptr_t>(monitor), utf8(info.szDevice),
                               info.rcMonitor.right - info.rcMonitor.left,
                               info.rcMonitor.bottom - info.rcMonitor.top,
                               (info.dwFlags & MONITORINFOF_PRIMARY) != 0, false});
            return TRUE;
        },
        reinterpret_cast<LPARAM>(&result));
    ComPtr<IDXGIFactory1> factory;
    if (SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&factory))))
        for (UINT a = 0;; ++a) {
            ComPtr<IDXGIAdapter1> adapter;
            if (factory->EnumAdapters1(a, &adapter) == DXGI_ERROR_NOT_FOUND)
                break;
            for (UINT o = 0;; ++o) {
                ComPtr<IDXGIOutput> output;
                if (adapter->EnumOutputs(o, &output) == DXGI_ERROR_NOT_FOUND)
                    break;
                ComPtr<IDXGIOutput6> output6;
                if (SUCCEEDED(output.As(&output6))) {
                    DXGI_OUTPUT_DESC1 desc{};
                    if (SUCCEEDED(output6->GetDesc1(&desc)))
                        for (auto &d : result)
                            if (reinterpret_cast<HMONITOR>(d.handle) == desc.Monitor)
                                d.hdr = desc.ColorSpace == DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020;
                }
            }
        }
    std::stable_sort(result.begin(), result.end(), [](auto &a, auto &b) { return a.primary > b.primary; });
    return result;
}
std::unique_ptr<MediaPipeline> createMedia(const Display &display, const std::string &backend) {
    return std::make_unique<WindowsMedia>(display, backend);
}
Json probe(const Display &display, const std::string &backend) {
    auto choice = chooseCapture(backend);
    auto media = createMedia(display, choice.backend);
    auto caps = media->capabilities();
    auto result = capabilitiesJson(caps);
    result["display"] = {
        {"name", display.name}, {"width", display.width}, {"height", display.height}, {"hdr", display.hdr}};
    result["captureBackend"] = choice.backend;
    result["captureReason"] = choice.reason;
    result["captureSupported"] = false;
    result["encodingVerified"] = false;
    if (!caps.video.empty()) {
        auto mode = caps.video.front();
        result["encoder"] = mode.codec;
        try {
            // Exercise actual input and hardware output, rather than reporting only SetType success.
            media->prepareVideo({mode, std::min(mode.maximum, 8000000), 0}, 1, [](EncodedSample) {});
            result["captureSupported"] = true;
            result["encodingVerified"] = true;
        } catch (const std::exception &error) {
            result["validationError"] = error.what();
        }
        media->stopVideo();
    } else
        result["validationError"] = "No usable hardware H.264 encoder";

    return result;
}
} // namespace xcast::windows
