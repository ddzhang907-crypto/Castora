#include "encoder.h"
#include <algorithm>
#include <charconv>
#include <stdexcept>
#include <string_view>

namespace xcast::linux_sender {
std::vector<std::string> encoderCandidates(const std::string &requested) {
    if (requested == "auto-hevc") return {"vah265enc", "nvh265enc"};
    if (requested == "vah265enc" || requested == "nvh265enc") return {requested};
    if (requested == "auto") return {"vah264enc", "nvh264enc", "x264enc"};
    if (requested == "x264enc" || requested == "vah264enc" || requested == "nvh264enc") return {requested};
    throw std::runtime_error("编码器仅支持 auto、x264enc、vah264enc 或 nvh264enc");
}
std::string encoderPixelFormat(const std::string &encoder) {
    encoderCandidates(encoder);
    if (encoder == "auto" || encoder == "auto-hevc") throw std::runtime_error("像素格式需要具体编码器");
    return encoder == "x264enc" ? "I420" : "NV12";
}
EncoderSelector::EncoderSelector(std::string requested) : requested_(std::move(requested)) {
    encoderCandidates(requested_);
}
void EncoderSelector::prepare(std::atomic_bool &cancelled,
                              const std::function<void(const std::string &)> &attempt) {
    auto candidates = selected_.empty() ? encoderCandidates(requested_) : std::vector{selected_};
    const bool pinned = !selected_.empty();
    for (const auto &candidate : candidates) {
        if (cancelled) throw std::runtime_error("编码器准备已取消");
        try {
            attempt(candidate);
            if (cancelled) throw std::runtime_error("编码器准备已取消");
            selected_ = candidate;
            return;
        } catch (const std::exception &e) {
            if (cancelled) throw std::runtime_error("编码器准备已取消");
            // Plugin messages are kept for diagnosis but cannot grow IPC without bound.
            std::string message = e.what();
            if (message.size() > 2048) {
                size_t end = 2048;
                while (end && (static_cast<unsigned char>(message[end]) & 0xc0) == 0x80) --end;
                message.resize(end);
                message += "…";
            }
            const auto failure = candidate + ": " + message;
            failures_.push_back(failure);
            if (pinned || (requested_ != "auto" && requested_ != "auto-hevc")) throw std::runtime_error(failure);
        }
    }
    throw std::runtime_error("没有可用的视频编码器。" + diagnostics().reason);
}
EncodingDiagnostics EncoderSelector::diagnostics() const {
    std::string reason;
    for (const auto &failure : failures_) {
        if (!reason.empty()) reason += "；";
        reason += failure;
    }
    if (reason.empty()) reason = requested_ == "auto" ? "自动选择，实际关键帧验证通过" : "指定编码器，实际关键帧验证通过";
    return {selected_, reason, !selected_.empty() && selected_ != "x264enc"};
}
bool setEncoderProperty(GstElement *element, const char *name, const std::string &text, bool required) {
    auto *property = g_object_class_find_property(G_OBJECT_GET_CLASS(element), name);
    if (!property && !required) return false;
    if (!property || !(property->flags & G_PARAM_WRITABLE) || !(property->flags & G_PARAM_READABLE))
        throw std::runtime_error(std::string("编码器缺少可读写属性：") + name);
    GValue value = G_VALUE_INIT;
    g_value_init(&value, G_PARAM_SPEC_VALUE_TYPE(property));
    bool valid = gst_value_deserialize(&value, text.c_str()) && !g_param_value_validate(property, &value);
    if (!valid) {
        g_value_unset(&value);
        throw std::runtime_error(std::string("编码器不支持参数：") + name + "=" + text);
    }
    g_object_set_property(G_OBJECT(element), name, &value);
    GValue actual = G_VALUE_INIT;
    g_value_init(&actual, G_PARAM_SPEC_VALUE_TYPE(property));
    g_object_get_property(G_OBJECT(element), name, &actual);
    bool applied = g_param_values_cmp(property, &value, &actual) == 0;
    g_value_unset(&actual);
    g_value_unset(&value);
    if (!applied) throw std::runtime_error(std::string("编码器未接受参数：") + name + "=" + text);
    return true;
}
unsigned x264ThreadCount(const char *value) {
    if (!value) return 0;
    std::string_view text(value);
    unsigned threads{};
    auto result = std::from_chars(text.data(), text.data() + text.size(), threads);
    if (result.ec != std::errc{} || result.ptr != text.data() + text.size() || threads > 64)
        throw std::runtime_error("XCAST_X264_THREADS 必须为 0..64 的整数，0 表示自动");
    return threads;
}
void configureEncoder(GstElement *element, const std::string &encoder, int fps, int bitrate,
                      unsigned softwareThreads) {
    encoderPixelFormat(encoder); // Reject invalid names before selecting a property family.
    auto set = [&](const char *name, const std::string &value, bool required = true) {
        return setEncoderProperty(element, name, value, required);
    };
    if (fps <= 0 || fps > 60 || bitrate < 1000) throw std::runtime_error("编码帧率或码率无效");
    const auto keyInterval = std::to_string(fps * 10);
    if (encoder == "x264enc") {
        if (softwareThreads > 64) throw std::runtime_error("x264 线程数超出 0..64 范围");
        set("tune", "zerolatency"); set("speed-preset", "ultrafast");
        set("threads", std::to_string(softwareThreads));
        set("bframes", "0"); set("cabac", "false"); set("byte-stream", "true");
        set("aud", "true"); set("vbv-buf-capacity", "100"); set("key-int-max", keyInterval);
    } else if (encoder == "vah264enc" || encoder == "vah265enc") {
        set("rate-control", "cbr"); set("b-frames", "0");
        if (encoder == "vah264enc") { set("cabac", "false"); set("dct8x8", "false"); }
        set("key-int-max", keyInterval);
        set("aud", "true", false); set("ref-frames", "1", false);
    } else {
        set("rc-mode", "cbr"); set("bframes", "0"); if (encoder=="nvh264enc") set("cabac", "false");
        set("zerolatency", "true"); set("rc-lookahead", "0"); set("gop-size", keyInterval);
        set("aud", "true", false);
        set("vbv-buffer-size", std::to_string(std::max(1, bitrate / 10000)), false);
    }
    set("bitrate", std::to_string(bitrate / 1000));
}
bool updateEncoderBitrate(GstElement *element, int bitrate) {
    auto *property = g_object_class_find_property(G_OBJECT_GET_CLASS(element), "bitrate");
    if (!property || !(property->flags & GST_PARAM_MUTABLE_PLAYING)) return false;
    setEncoderProperty(element, "bitrate", std::to_string(bitrate / 1000));
    return true;
}
}
