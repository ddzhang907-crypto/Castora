#pragma once
#include "platform.h"
#include <algorithm>
#include <array>
#include <strmif.h>

namespace xcast::windows {
// Passive observations on the encoder thread. Unsupported driver queries never fail casting.
inline Json codecDiagnosticValue(const VARIANT &value) {
    switch (value.vt) {
    case VT_UI4: return value.ulVal;
    case VT_I4: return value.lVal;
    case VT_UI8: return value.ullVal;
    case VT_I8: return value.llVal;
    case VT_BOOL: return value.boolVal != VARIANT_FALSE;
    default: return nullptr;
    }
}
inline Json codecDiagnosticProperty(ICodecAPI *codec, const GUID &key, bool range) {
    VARIANT value;
    VariantInit(&value);
    auto hr = codec->GetValue(&key, &value);
    Json result{{"hr", int32_t(hr)}};
    if (SUCCEEDED(hr)) {
        result["vt"] = value.vt;
        result["value"] = codecDiagnosticValue(value);
    }
    VariantClear(&value);
    if (range) {
        result["supportedHr"] = int32_t(codec->IsSupported(&key));
        result["modifiableHr"] = int32_t(codec->IsModifiable(&key));
        VARIANT low, high, step;
        VariantInit(&low); VariantInit(&high); VariantInit(&step);
        hr = codec->GetParameterRange(&key, &low, &high, &step);
        result["rangeHr"] = int32_t(hr);
        if (SUCCEEDED(hr)) result["range"] = {codecDiagnosticValue(low), codecDiagnosticValue(high), codecDiagnosticValue(step)};
        VariantClear(&low); VariantClear(&high); VariantClear(&step);
    }
    return result;
}
inline Json encoderDiagnosticType(IMFTransform *transform, bool output) {
    ComPtr<IMFMediaType> type;
    auto hr = output ? transform->GetOutputCurrentType(0, &type) : transform->GetInputCurrentType(0, &type);
    Json result{{"hr", int32_t(hr)}};
    if (FAILED(hr)) return result;
    UINT32 width{}, height{}, numerator{}, denominator{}, value{};
    if (SUCCEEDED(MFGetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, &width, &height)))
        result["size"] = {width, height};
    if (SUCCEEDED(MFGetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, &numerator, &denominator)))
        result["fps"] = {numerator, denominator};
    if (SUCCEEDED(type->GetUINT32(MF_MT_AVG_BITRATE, &value))) result["averageBitrate"] = value;
    if (SUCCEEDED(type->GetUINT32(MF_MT_MPEG2_PROFILE, &value))) result["profile"] = value;
    if (SUCCEEDED(type->GetUINT32(MF_MT_MPEG2_LEVEL, &value))) result["level"] = value;
    return result;
}
inline void logEncoderConfiguration(IMFTransform *transform, const char *phase, uint32_t generation,
                                    int requestedBitrate, bool ranges = false) noexcept {
    try {
        Json result{{"event", "encoder_config"}, {"phase", phase}, {"generation", generation},
                    {"requestedBps", requestedBitrate}, {"input", encoderDiagnosticType(transform, false)},
                    {"output", encoderDiagnosticType(transform, true)}};
        ComPtr<ICodecAPI> codec;
        auto hr = transform->QueryInterface(IID_PPV_ARGS(&codec));
        result["codecApiHr"] = int32_t(hr);
        if (SUCCEEDED(hr)) {
            result["rateControl"] = codecDiagnosticProperty(codec.Get(), CODECAPI_AVEncCommonRateControlMode, ranges);
            result["meanBitrate"] = codecDiagnosticProperty(codec.Get(), CODECAPI_AVEncCommonMeanBitRate, ranges);
            result["maxBitrate"] = codecDiagnosticProperty(codec.Get(), CODECAPI_AVEncCommonMaxBitRate, false);
            result["bufferSize"] = codecDiagnosticProperty(codec.Get(), CODECAPI_AVEncCommonBufferSize, ranges);
            result["lowLatency"] = codecDiagnosticProperty(codec.Get(), CODECAPI_AVLowLatencyMode, false);
            result["bPictures"] = codecDiagnosticProperty(codec.Get(), CODECAPI_AVEncMPVDefaultBPictureCount, false);
            result["gop"] = codecDiagnosticProperty(codec.Get(), CODECAPI_AVEncMPVGOPSize, false);
        }
        log("encoder_diag " + result.dump());
    } catch (...) {}
}

class EncoderOutputDiagnostics {
    Micros began_{now()};
    uint64_t frames_{}, bytes_{}, keys_{}, maxBytes_{}, ptsErrors_{}, durationErrors_{}, nonIncreasingPts_{};
    uint64_t inputs_{}, inputRejected_{}, forcedKeys_{}, parseErrors_{};
    LONGLONG firstPts_{}, lastPts_{}, lastDuration_{};
    bool havePts_{};
    std::array<uint64_t, 64> nalBytes_{};
  public:
    void nal(unsigned type, size_t bytes) { if (type < nalBytes_.size()) nalBytes_[type] += bytes; }
    void input(HRESULT result) { if (result == S_OK) ++inputs_; else ++inputRejected_; }
    void forcedKey() { ++forcedKeys_; }
    void parseError() { ++parseErrors_; }
    void output(IMFSample *sample, size_t bytes, bool key) {
        ++frames_; bytes_ += bytes; keys_ += key; maxBytes_ = std::max(maxBytes_, uint64_t(bytes));
        LONGLONG pts{}, duration{};
        if (SUCCEEDED(sample->GetSampleTime(&pts))) {
            if (havePts_ && pts <= lastPts_) ++nonIncreasingPts_;
            if (!havePts_) firstPts_ = pts;
            lastPts_ = pts; havePts_ = true;
        } else ++ptsErrors_;
        if (SUCCEEDED(sample->GetSampleDuration(&duration))) lastDuration_ = duration;
        else ++durationErrors_;
    }
    void report(uint32_t generation, int requestedBitrate, int requestedFps, bool hevc) noexcept {
        auto at = now();
        try {
            const auto elapsed = std::max<Micros>(1, at - began_);
            Json nals = Json::object();
            uint64_t vcl{}, filler{};
            for (unsigned type = 0; type < nalBytes_.size(); ++type) {
                if (nalBytes_[type]) nals[std::to_string(type)] = nalBytes_[type];
                if (hevc ? type <= 31 : type >= 1 && type <= 5) vcl += nalBytes_[type];
                if (type == (hevc ? 38u : 12u)) filler += nalBytes_[type];
            }
            Json result{{"event", "encoder_output"}, {"generation", generation}, {"windowUs", elapsed},
                        {"requestedBps", requestedBitrate}, {"requestedFps", requestedFps},
                        {"outputFrames", frames_}, {"outputBytes", bytes_}, {"actualBps", bytes_ * 8000000 / elapsed},
                        {"vclBytes", vcl}, {"fillerBytes", filler}, {"nalBytes", nals},
                        {"maxFrameBytes", maxBytes_}, {"keyFrames", keys_}, {"forcedKeys", forcedKeys_},
                        {"acceptedInputs", inputs_}, {"rejectedInputs", inputRejected_}, {"parseErrors", parseErrors_},
                        {"ptsSpan100ns", havePts_ ? lastPts_ - firstPts_ : 0}, {"lastDuration100ns", lastDuration_},
                        {"ptsErrors", ptsErrors_}, {"durationErrors", durationErrors_}, {"nonIncreasingPts", nonIncreasingPts_}};
            log("encoder_diag " + result.dump());
        } catch (...) {}
        *this = EncoderOutputDiagnostics();
    }
};
} // namespace xcast::windows
