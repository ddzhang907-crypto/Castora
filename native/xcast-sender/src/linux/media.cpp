#include "platform.h"
#include "portal.h"
#include "media.h"
#include "encoder.h"
#include <X11/Xlib.h>
#include <X11/extensions/Xrandr.h>
#include <gst/app/gstappsink.h>
#include <gst/app/gstappsrc.h>
#include <gst/video/video-event.h>
#include <opus.h>
#include <pulse/pulseaudio.h>
#include <algorithm>
#include <cstring>
#include <cstdlib>

namespace xcast::linux_sender {
GstCaps *encoderInputCaps(const GstCaps *captureCaps, int fps) {
    auto *caps = gst_caps_copy(captureCaps);
    gst_caps_set_simple(caps, "framerate", GST_TYPE_FRACTION, fps, 1, nullptr);
    gst_structure_remove_field(gst_caps_get_structure(caps, 0), "max-framerate");
    return caps;
}
std::string videoConversion(int width, int height, int fps, const std::string &encoder) {
    return std::string("videoconvert ! videoscale ! videorate drop-only=true") +
        " ! video/x-raw,format=" + encoderPixelFormat(encoder) + ",width=" + std::to_string(width) +
        ",height=" + std::to_string(height) + ",framerate=" + std::to_string(fps) + "/1";
}
namespace {
bool available(const char *name) {
    auto *factory = gst_element_factory_find(name);
    if (factory) gst_object_unref(factory);
    return factory != nullptr;
}
struct Pipeline {
    GstElement *pipeline{}, *source{}, *encoder{};
    GstAppSink *sink{};
    ~Pipeline() {
        if (pipeline) gst_element_set_state(pipeline, GST_STATE_NULL);
        if (sink) gst_object_unref(sink);
        if (encoder) gst_object_unref(encoder);
        if (source) gst_object_unref(source);
        if (pipeline) gst_object_unref(pipeline);
    }
    explicit Pipeline(const std::string &description) {
        GError *error = nullptr;
        pipeline = gst_parse_launch(description.c_str(), &error);
        if (error || !pipeline) {
            std::string message = error ? error->message : "无法创建媒体管线";
            if (error) g_error_free(error);
            if (pipeline) gst_object_unref(pipeline);
            pipeline = nullptr;
            throw std::runtime_error(message);
        }
        source = gst_bin_get_by_name(GST_BIN(pipeline), "source");
        encoder = gst_bin_get_by_name(GST_BIN(pipeline), "encoder");
        sink = GST_APP_SINK(gst_bin_get_by_name(GST_BIN(pipeline), "output"));
        auto *clock = gst_system_clock_obtain();
        gst_pipeline_use_clock(GST_PIPELINE(pipeline), clock);
        gst_object_unref(clock);
    }
    void start() {
        if (gst_element_set_state(pipeline, GST_STATE_PLAYING) == GST_STATE_CHANGE_FAILURE)
            throw std::runtime_error("无法启动采集管线：" + error());
    }
    std::string error() {
        auto *bus = gst_element_get_bus(pipeline);
        auto *message = gst_bus_pop_filtered(bus, GstMessageType(GST_MESSAGE_ERROR | GST_MESSAGE_EOS));
        gst_object_unref(bus);
        if (!message) return {};
        std::string result = "采集流已结束";
        if (GST_MESSAGE_TYPE(message) == GST_MESSAGE_ERROR) {
            GError *e = nullptr;
            gchar *debug = nullptr;
            gst_message_parse_error(message, &e, &debug);
            if (e) { result = e->message; g_error_free(e); }
            g_free(debug);
        }
        gst_message_unref(message);
        return result;
    }
};
struct SampleDeleter { void operator()(GstSample *s) const { if (s) gst_sample_unref(s); } };
using Sample = std::unique_ptr<GstSample, SampleDeleter>;
Micros sampleTime(Pipeline &pipeline, GstSample *sample) {
    auto *buffer = gst_sample_get_buffer(sample);
    auto *segment = gst_sample_get_segment(sample);
    auto pts = GST_BUFFER_PTS(buffer);
    if (!GST_CLOCK_TIME_IS_VALID(pts) || !segment || segment->format != GST_FORMAT_TIME)
        throw std::runtime_error("采集流缺少有效时间戳");
    auto running = gst_segment_to_running_time(segment, GST_FORMAT_TIME, pts);
    if (!GST_CLOCK_TIME_IS_VALID(running)) throw std::runtime_error("采集时间戳不在当前时间段");
    auto *clock = gst_element_get_clock(pipeline.pipeline);
    if (!clock) throw std::runtime_error("采集时钟不可用");
    auto clockNow = gst_clock_get_time(clock);
    gst_object_unref(clock);
    auto base = gst_element_get_base_time(pipeline.pipeline);
    // Segment conversion also removes x264's timestamp offset. Keep audio/video on MONOTONIC.
    auto age = (int64_t(clockNow) - int64_t(base) - int64_t(running)) / GST_USECOND;
    if (age < -100000 || age > 5000000) throw std::runtime_error("采集时间戳异常");
    return now() - age;
}
Bytes sampleBytes(GstSample *sample) {
    auto *buffer = gst_sample_get_buffer(sample);
    auto size = gst_buffer_get_size(buffer);
    if (!size || size > maxAccessUnit) throw std::runtime_error("媒体样本大小无效");
    Bytes bytes(size);
    if (gst_buffer_extract(buffer, 0, bytes.data(), size) != size)
        throw std::runtime_error("无法读取媒体样本");
    return bytes;
}
std::string monitorSource(std::atomic_bool &cancelled) {
    struct Pulse {
        pa_mainloop *loop{pa_mainloop_new()};
        pa_context *context{pa_context_new(pa_mainloop_get_api(loop), "XCast Sender")};
        std::string sink, monitor;
        bool done{};
        ~Pulse() { pa_context_disconnect(context); pa_context_unref(context); pa_mainloop_free(loop); }
    } p;
    if (pa_context_connect(p.context, nullptr, PA_CONTEXT_NOAUTOSPAWN, nullptr) < 0)
        throw std::runtime_error("无法连接系统声音服务");
    auto until = [&](auto condition) {
        auto deadline = now() + 3000000;
        while (!condition()) {
            if (cancelled || now() >= deadline || !PA_CONTEXT_IS_GOOD(pa_context_get_state(p.context)))
                throw std::runtime_error("系统声音服务不可用");
            pa_mainloop_iterate(p.loop, 0, nullptr);
            waitFor(1000);
        }
    };
    until([&] { return pa_context_get_state(p.context) == PA_CONTEXT_READY; });
    auto *operation = pa_context_get_server_info(p.context, [](pa_context *, const pa_server_info *info, void *data) {
        auto &state = *static_cast<Pulse *>(data);
        if (info && info->default_sink_name) state.sink = info->default_sink_name;
        state.done = true;
    }, &p);
    if (!operation) throw std::runtime_error("无法读取播放设备");
    pa_operation_unref(operation);
    until([&] { return p.done; });
    if (p.sink.empty()) throw std::runtime_error("未找到系统播放设备");
    p.done = false;
    operation = pa_context_get_sink_info_by_name(p.context, p.sink.c_str(),
        [](pa_context *, const pa_sink_info *info, int end, void *data) {
            auto &state = *static_cast<Pulse *>(data);
            if (info && info->monitor_source_name) state.monitor = info->monitor_source_name;
            if (end) state.done = true;
        }, &p);
    if (!operation) throw std::runtime_error("无法读取系统声音监听源");
    pa_operation_unref(operation);
    until([&] { return p.done; });
    if (p.monitor.empty()) throw std::runtime_error("系统播放设备没有可用的监听源");
    return p.monitor;
}
class LinuxMedia final : public MediaPipeline {
    Options options_;
    EncoderSelector encoderSelector_;
    EncoderSelector hevcSelector_{"auto-hevc"};
    std::optional<EncodingDiagnostics> encoding_;
    std::atomic_bool &cancelled_;
    std::unique_ptr<PortalCapture> portal_;
    mutable std::mutex mutex_;
    std::condition_variable ready_;
    std::shared_ptr<Pipeline> video_, audio_, capture_;
    Sample latest_;
    std::jthread videoThread_, audioThread_, feedThread_;
    std::atomic_bool enabled_{}, audioHealthy_{};
    std::atomic_bool waitingStartIdr_{true};
    std::atomic<Micros> videoStartedAt_{};
    std::atomic<int> restartRate_{};
    AvcFormat format_;
    std::string failure_;
    bool gotIdr_{};
    std::atomic<int> currentRate_{};
    std::pair<int, int> sourceSize_;
    std::string videoSource() const {
        if (options_.display.id == "test") return "videotestsrc name=source is-live=true do-timestamp=true pattern=ball";
        if (portal_) return "pipewiresrc name=source do-timestamp=true";
        return "ximagesrc name=source do-timestamp=true use-damage=false show-pointer=true";
    }
    void configureSource(Pipeline &p) {
        if (portal_) {
            g_object_set(p.source, "fd", portal_->fd(), nullptr);
            // Release compositor-owned buffers before encoding or repeating static frames.
            g_object_set(p.source, "always-copy", TRUE, nullptr);
            auto target = portal_->target();
            if (!target.empty() && g_object_class_find_property(G_OBJECT_GET_CLASS(p.source), "target-object"))
                g_object_set(p.source, "target-object", target.c_str(), nullptr);
            else {
                auto node = std::to_string(portal_->node());
                g_object_set(p.source, "path", node.c_str(), nullptr);
            }
        } else if (options_.display.id != "test") {
            auto &d = options_.display;
            if (d.x < 0 || d.y < 0 || d.width <= 0 || d.height <= 0)
                throw std::runtime_error("屏幕坐标无效");
            g_object_set(p.source, "startx", guint(d.x), "starty", guint(d.y),
                "endx", guint(d.x + d.width - 1), "endy", guint(d.y + d.height - 1), nullptr);
        }
    }
    void fail(const std::string &error) {
        std::lock_guard lock(mutex_);
        if (failure_.empty()) failure_ = error;
        ready_.notify_all();
    }
  public:
    LinuxMedia(Options options, std::atomic_bool &cancelled)
        : options_(std::move(options)), encoderSelector_(options_.encoder), cancelled_(cancelled),
          sourceSize_{options_.display.width, options_.display.height} {
        if (options_.encoder != "auto" && options_.encoder != "x264enc" &&
            options_.encoder != "vah264enc" && options_.encoder != "nvh264enc")
            throw std::runtime_error("编码器选项仅支持 auto、x264enc、vah264enc 或 nvh264enc");
        if (options_.display.portal) {
            if (!available("pipewiresrc")) throw std::runtime_error("请安装 gstreamer1.0-pipewire");
            portal_ = std::make_unique<PortalCapture>(cancelled_);
            sourceSize_ = portal_->size();
            // The optional portal size may be missing. Inspect one raw frame before HELLO.
            capture_ = std::make_shared<Pipeline>(videoSource() +
                " ! videoconvert ! video/x-raw,format=BGRx ! "
                "appsink name=output sync=false max-buffers=1 drop=true wait-on-eos=false");
            configureSource(*capture_);
            capture_->start();
            auto deadline = now() + 10000000;
            bool gotFrame = false;
            while (!cancelled_ && now() < deadline) {
                if (portal_->closed()) throw std::runtime_error("屏幕共享已被系统结束");
                Sample sample(gst_app_sink_try_pull_sample(capture_->sink, 50 * GST_MSECOND));
                if (sample) {
                    auto *caps = gst_sample_get_caps(sample.get());
                    if (!caps || !gst_structure_get_int(gst_caps_get_structure(caps, 0), "width", &sourceSize_.first) ||
                        !gst_structure_get_int(gst_caps_get_structure(caps, 0), "height", &sourceSize_.second))
                        throw std::runtime_error("无法取得共享屏幕尺寸");
                    gotFrame = true;
                    latest_ = std::move(sample);
                    break;
                }
                auto error = capture_->error();
                if (!error.empty()) throw std::runtime_error(error);
            }
            if (cancelled_ || !gotFrame || sourceSize_.first <= 0 || sourceSize_.second <= 0)
                throw std::runtime_error("共享屏幕没有输出画面");
        }
        if (sourceSize_.first <= 0 || sourceSize_.second <= 0 ||
            sourceSize_.first > 16384 || sourceSize_.second > 16384)
            throw std::runtime_error("不支持的屏幕尺寸");
    }
    ~LinuxMedia() override { stopAudio(); stopVideo(); }
    std::optional<std::pair<int, int>> sourceSize() const override { return sourceSize_; }
    std::optional<EncodingDiagnostics> encodingDiagnostics() const override {
        std::lock_guard lock(mutex_);
        return encoding_;
    }
    Capabilities capabilities() override {
        encoderCandidates(options_.encoder);
        if (!available("h264parse")) throw std::runtime_error("请安装 gstreamer1.0-plugins-bad");
        Capabilities caps;
        for (auto mode : videoCandidates(sourceSize_.first, sourceSize_.second)) {
            if (std::min(mode.width, mode.height) > options_.maxHeight || mode.fps > options_.maxFps) continue;
            mode.codec = options_.encoder;
            mode.maximum = 64000000;
            caps.video.push_back(std::move(mode));
        }
        if (options_.encoder=="auto" && available("h265parse") && (available("vah265enc") || available("nvh265enc"))) {
            auto hevc=caps.video;
            for (auto& m:hevc) { m.mime="video/hevc";m.codec="hardware HEVC";m.profile=1;m.level=hevcLevel(m.width,m.height,m.fps);m.maximum=40000000; }
            caps.video.insert(caps.video.end(),hevc.begin(),hevc.end());
        }
        caps.opus = available("pulsesrc");
        caps.aac = available("pulsesrc") && available("avenc_aac") && available("aacparse");
        return caps;
    }
    AvcFormat prepareVideo(const Selection &selection, uint32_t generation, Output output) override {
        AvcFormat result;
        auto& selector=selection.mode.mime=="video/hevc" ? hevcSelector_ : encoderSelector_;
        try {
            selector.prepare(cancelled_, [&](const std::string &encoder) {
                try {
                    if (!available(encoder.c_str())) throw std::runtime_error("未安装或驱动未注册此编码器插件");
                    result = prepareEncoder(encoder, selection, generation, output);
                } catch (const std::exception &e) {
                    stopVideo();
                    log("encoder attempt " + encoder + ": " + e.what());
                    throw;
                }
            });
        } catch (...) { stopVideo(); throw; }
        auto diagnostics = selector.diagnostics();
        log("encoder selected " + diagnostics.encoder + ": " + diagnostics.reason);
        { std::lock_guard lock(mutex_); encoding_ = std::move(diagnostics); }
        return result;
    }
    AvcFormat prepareEncoder(const std::string &encoder, const Selection &selection,
                             uint32_t generation, Output output) {
        stopVideo();
        {
            std::lock_guard lock(mutex_);
            format_ = {}; failure_.clear(); gotIdr_ = false;
            currentRate_ = selection.bitrate;
        }
        restartRate_ = 0;
        auto &m = selection.mode;
        auto encode = encoder + " name=encoder";
        bool hevc=m.mime=="video/hevc";
        auto level=hevc ? (m.level==120 ? "4" : m.level==123 ? "4.1" : m.level==150 ? "5" : "5.1") : std::to_string(m.level / 10) + "." + std::to_string(m.level % 10);
        auto input = portal_ ? std::string("appsrc name=source is-live=true format=time "
            "block=false max-buffers=2 leaky-type=downstream") : videoSource();
        if (!portal_) {
            // Drop stale raw frames before conversion/encoding when the GPU or CPU is slow.
            // Encoded interdependent frames must never be dropped by a GStreamer queue.
            input += " ! video/x-raw,framerate=" + std::to_string(m.fps) + "/1"
                     " ! queue max-size-buffers=2 max-size-bytes=0 max-size-time=0 leaky=downstream";
        }
        auto description = input + " ! " + videoConversion(m.width, m.height, m.fps, encoder) + " ! " + encode +
            (hevc ? " ! video/x-h265,profile=main,tier=main,level=(string)" : " ! video/x-h264,profile=constrained-baseline,level=(string)") + level +
            (hevc ? " ! h265parse config-interval=-1 ! video/x-h265,stream-format=byte-stream,alignment=au ! " : " ! h264parse config-interval=-1 ! video/x-h264,stream-format=byte-stream,alignment=au ! ") +
            "appsink name=output sync=false max-buffers=2 drop=false wait-on-eos=false";
        auto pipeline = std::make_shared<Pipeline>(description);
        const auto softwareThreads = encoder == "x264enc" ? x264ThreadCount(std::getenv("XCAST_X264_THREADS")) : 0;
        configureEncoder(pipeline->encoder, encoder, m.fps, selection.bitrate, softwareThreads);
        if (encoder == "x264enc")
            log("x264 threads=" + (softwareThreads ? std::to_string(softwareThreads) : std::string("auto")));
        if (portal_) {
            auto *caps = encoderInputCaps(gst_sample_get_caps(latest_.get()), m.fps);
            gst_app_src_set_caps(GST_APP_SRC(pipeline->source), caps);
            gst_caps_unref(caps);
        } else configureSource(*pipeline);
        auto *sourcePad = gst_element_get_static_pad(pipeline->source, "src");
        gst_pad_add_probe(sourcePad, GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM,
            [](GstPad *, GstPadProbeInfo *info, gpointer data) -> GstPadProbeReturn {
                auto *self = static_cast<LinuxMedia *>(data);
                auto *event = GST_PAD_PROBE_INFO_EVENT(info);
                if (GST_EVENT_TYPE(event) == GST_EVENT_CAPS && self->options_.display.id != "test") {
                    GstCaps *caps = nullptr;
                    gst_event_parse_caps(event, &caps);
                    int width = 0, height = 0;
                    auto *structure = gst_caps_get_structure(caps, 0);
                    if (gst_structure_get_int(structure, "width", &width) &&
                        gst_structure_get_int(structure, "height", &height) &&
                        std::pair{width, height} != self->sourceSize_)
                        self->fail("共享屏幕尺寸已改变，请重新开始投屏。");
                }
                return GST_PAD_PROBE_OK;
            }, this, nullptr);
        gst_object_unref(sourcePad);
        {
            std::lock_guard lock(mutex_);
            video_ = pipeline;
        }
        pipeline->start();
        if (portal_) {
            // Keep the one portal stream alive across encoder changes. A fixed-rate,
            // bounded appsrc owns copies, so a static compositor cannot stall startup
            // and encoder backpressure cannot hold PipeWire's buffer pool hostage.
            feedThread_ = std::jthread([this, pipeline, fps = m.fps](std::stop_token token) {
                auto next = now();
                try {
                    while (!token.stop_requested() && !cancelled_) {
                        if (now() < next) { waitFor(std::min<Micros>(5000, next - now())); continue; }
                        for (int i = 0; i < 4; ++i) {
                            Sample sample(gst_app_sink_try_pull_sample(capture_->sink, 0));
                            if (!sample) break;
                            auto *caps = gst_sample_get_caps(sample.get());
                            int w = 0, h = 0;
                            auto *structure = gst_caps_get_structure(caps, 0);
                            gst_structure_get_int(structure, "width", &w);
                            gst_structure_get_int(structure, "height", &h);
                            if (std::pair{w, h} != sourceSize_)
                                throw std::runtime_error("共享屏幕尺寸已改变，请重新开始投屏。");
                            latest_ = std::move(sample);
                        }
                        auto error = capture_->error();
                        if (!error.empty()) throw std::runtime_error(error);
                        auto *buffer = gst_buffer_copy(gst_sample_get_buffer(latest_.get()));
                        auto *clock = gst_element_get_clock(pipeline->pipeline);
                        auto timestamp = gst_clock_get_time(clock) - gst_element_get_base_time(pipeline->pipeline);
                        gst_object_unref(clock);
                        GST_BUFFER_PTS(buffer) = GST_BUFFER_DTS(buffer) = timestamp;
                        GST_BUFFER_DURATION(buffer) = GST_SECOND / fps;
                        auto result = gst_app_src_push_buffer(GST_APP_SRC(pipeline->source), buffer);
                        if (result != GST_FLOW_OK && !token.stop_requested() && !cancelled_)
                            throw std::runtime_error("无法向视频编码器提交屏幕画面");
                        next = std::max(next + 1000000 / fps, now());
                    }
                } catch (const std::exception &e) { fail(e.what()); }
            });
        }
        videoThread_ = std::jthread([this, pipeline, generation, output = std::move(output), m](std::stop_token token) {
            auto last = now();
            try {
                while (!token.stop_requested() && !cancelled_) {
                    Sample sample(gst_app_sink_try_pull_sample(pipeline->sink, 50 * GST_MSECOND));
                    if (!sample) {
                        auto error = pipeline->error();
                        if (!error.empty()) throw std::runtime_error(error);
                        if (now() - last > 10000000)
                            throw std::runtime_error("视频编码长时间没有输出");
                        continue;
                    }
                    last = now();
                    auto bytes = sampleBytes(sample.get());
                    bool key = false;
                    AvcFormat format;
                    for (auto &nal : avcNals(bytes)) {
                        bool hevc=m.mime=="video/hevc";
                        auto type=videoNalType(nal,hevc);
                        if (hevc ? type>=16 && type<=21 : type==5) key=true;
                        if (type==(hevc ? 33 : 7)) format.sps=nal;
                        if (type==(hevc ? 34 : 8)) format.pps=nal;
                        if (hevc && type==32) format.vps=nal;
                    }
                    {
                        std::lock_guard lock(mutex_);
                        if (!format.vps.empty()) format_.vps=format.vps;
                        if (!format.sps.empty()) format_.sps = format.sps;
                        if (!format.pps.empty()) format_.pps = format.pps;
                        if (key) {
                            validateVideo(format_, m);
                            gotIdr_ = true;
                            ready_.notify_all();
                        }
                    }
                    if (enabled_) {
                        auto pts = sampleTime(*pipeline, sample.get());
                        // Priming/backpressure may leave an IDR older than the session RTP origin.
                        // Do not let that frame unlock SampleQueue before the sender discards it.
                        if (pts < videoStartedAt_) continue;
                        if (waitingStartIdr_) {
                            if (!key) continue;
                            waitingStartIdr_ = false;
                        }
                        // Actual encoded output is owned by the bounded XCast queue after this call.
                        output({Track::Video, generation, pts, pts, key, std::move(bytes), {}});
                    }
                }
            } catch (const std::exception &e) { fail(e.what()); }
        });
        auto deadline = now() + 10000000;
        std::unique_lock lock(mutex_);
        while (!gotIdr_ && failure_.empty() && !cancelled_ && now() < deadline)
            ready_.wait_for(lock, std::chrono::milliseconds(50));
        if (!gotIdr_ || !failure_.empty() || cancelled_)
            throw std::runtime_error(failure_.empty() ? "编码器未输出有效 H.264 关键帧，或连接已取消" : failure_);
        return format_;
    }
    void startVideo() override {
        videoStartedAt_ = now(); waitingStartIdr_ = true; enabled_ = true;
        requestIdr();
    }
    void stopVideo() override {
        enabled_ = false;
        feedThread_.request_stop();
        if (feedThread_.joinable()) feedThread_.join();
        videoThread_.request_stop();
        if (videoThread_.joinable()) videoThread_.join();
        std::shared_ptr<Pipeline> old;
        { std::lock_guard lock(mutex_); old.swap(video_); }
    }
    void bitrate(int value) override {
        std::shared_ptr<Pipeline> p;
        { std::lock_guard lock(mutex_); p = video_; }
        if (!p) return;
        if (value == currentRate_) return;
        try {
            if (updateEncoderBitrate(p->encoder, value)) { currentRate_ = value; return; }
        } catch (const std::exception &e) { log(std::string("live bitrate update: ") + e.what()); }
        restartRate_ = value;
    }
    std::optional<int> takeVideoRateRestart() override {
        int rate = restartRate_.exchange(0);
        return rate ? std::optional<int>(rate) : std::nullopt;
    }
    void requestIdr() override {
        std::shared_ptr<Pipeline> p;
        { std::lock_guard lock(mutex_); p = video_; }
        if (!p) return;
        auto *pad = gst_element_get_static_pad(p->encoder, "src");
        if (pad) {
            auto *clock = gst_element_get_clock(p->pipeline);
            auto running = clock ? gst_clock_get_time(clock) - gst_element_get_base_time(p->pipeline) : GST_CLOCK_TIME_NONE;
            if (clock) gst_object_unref(clock);
            gst_pad_send_event(pad, gst_video_event_new_upstream_force_key_unit(running, TRUE, 0));
            gst_object_unref(pad);
        }
    }
    bool startAudio(bool opus, uint32_t generation, Output output) override {
        stopAudio();
        try {
            auto device = monitorSource(cancelled_);
            auto pipeline = std::make_shared<Pipeline>(std::string(
                "pulsesrc name=source buffer-time=20000 latency-time=10000 ! audioconvert ! audioresample ! ") +
                "audio/x-raw,rate=48000,channels=2,layout=interleaved,format=" + (opus ? "S16LE" : "F32LE") +
                (opus ? "" : " ! avenc_aac bitrate=128000 ! aacparse ! audio/mpeg,mpegversion=4,stream-format=raw") +
                " ! appsink name=output sync=false max-buffers=4 drop=false wait-on-eos=false");
            g_object_set(pipeline->source, "device", device.c_str(), nullptr);
            pipeline->start();
            audio_ = pipeline;
            audioHealthy_ = true;
            audioThread_ = std::jthread([this, pipeline, opus, generation, output = std::move(output)](std::stop_token token) {
                OpusEncoder *encoder = nullptr;
                try {
                    int error = OPUS_OK;
                    if (opus) {
                        encoder = opus_encoder_create(48000, 2, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &error);
                        if (error || !encoder) throw std::runtime_error("Opus 初始化失败");
                        opus_encoder_ctl(encoder, OPUS_SET_BITRATE(128000));
                        opus_encoder_ctl(encoder, OPUS_SET_VBR(1));
                        opus_encoder_ctl(encoder, OPUS_SET_VBR_CONSTRAINT(1));
                        opus_encoder_ctl(encoder, OPUS_SET_COMPLEXITY(5));
                    }
                    std::array<opus_int16, 960> pcm{};
                    size_t filled = 0;
                    Micros framePts{}, last = now();
                    while (!token.stop_requested() && !cancelled_) {
                        Sample sample(gst_app_sink_try_pull_sample(pipeline->sink, 50 * GST_MSECOND));
                        if (!sample) {
                            auto errorText = pipeline->error();
                            if (!errorText.empty()) throw std::runtime_error(errorText);
                            if (now() - last > 5000000) throw std::runtime_error("系统声音采集无响应");
                            continue;
                        }
                        last = now();
                        auto bytes = sampleBytes(sample.get());
                        auto pts = sampleTime(*pipeline, sample.get());
                        if (!opus) {
                            if (bytes.size() > 1184) throw std::runtime_error("AAC 样本超过协议上限");
                            output({Track::Audio, generation, pts, pts, false, std::move(bytes), {}});
                            continue;
                        }
                        if (bytes.size() % 4) throw std::runtime_error("系统声音 PCM 格式无效");
                        if (GST_BUFFER_FLAG_IS_SET(gst_sample_get_buffer(sample.get()), GST_BUFFER_FLAG_DISCONT))
                            filled = 0;
                        for (size_t at = 0; at < bytes.size();) {
                            if (!filled) framePts = pts + Micros(at / 4) * 1000000 / 48000;
                            auto amount = std::min(sizeof(pcm) - filled, bytes.size() - at);
                            std::memcpy(reinterpret_cast<uint8_t *>(pcm.data()) + filled, bytes.data() + at, amount);
                            at += amount; filled += amount;
                            if (filled == sizeof(pcm)) {
                                Bytes encoded(1184);
                                int n = opus_encode(encoder, pcm.data(), 480, encoded.data(), int(encoded.size()));
                                if (n < 0) throw std::runtime_error("Opus 编码失败");
                                encoded.resize(n);
                                output({Track::Audio, generation, framePts, framePts, false, std::move(encoded), {}});
                                filled = 0;
                            }
                        }
                    }
                } catch (const std::exception &e) { log(std::string("audio: ") + e.what()); }
                if (encoder) opus_encoder_destroy(encoder);
                audioHealthy_ = false;
            });
            return true;
        } catch (const std::exception &e) {
            log(std::string("audio unavailable: ") + e.what());
            return false;
        }
    }
    void stopAudio() override {
        audioThread_.request_stop();
        if (audioThread_.joinable()) audioThread_.join();
        audio_.reset();
        audioHealthy_ = false;
    }
    bool audioHealthy() const override { return audioHealthy_; }
    std::string videoFailure() const override {
        if (portal_ && portal_->closed()) return "屏幕共享已被系统结束，请重新开始。";
        std::lock_guard lock(mutex_);
        return failure_;
    }
};
}
void initializeMedia() {
    static std::once_flag flag;
    std::call_once(flag, [] {
        XInitThreads();
        GError *error = nullptr;
        if (!gst_init_check(nullptr, nullptr, &error)) {
            std::string text = error ? error->message : "GStreamer 初始化失败";
            if (error) g_error_free(error);
            throw std::runtime_error(text);
        }
    });
}
std::vector<Display> displays() {
    auto type = std::getenv("XDG_SESSION_TYPE");
    if ((type && std::string(type) == "wayland") || std::getenv("WAYLAND_DISPLAY"))
        return {{"portal", "由系统选择共享屏幕", 0, 0, 0, 0, true}};
    auto *connection = XOpenDisplay(nullptr);
    if (!connection) throw std::runtime_error("无法连接桌面；请在 Ubuntu 图形会话中运行。");
    std::vector<Display> result;
    int count = 0;
    auto *monitors = XRRGetMonitors(connection, DefaultRootWindow(connection), True, &count);
    for (int i = 0; monitors && i < count; ++i) {
        auto &m = monitors[i];
        char *name = XGetAtomName(connection, m.name);
        auto id = name ? std::string(name) : std::to_string(i);
        result.push_back({id, id, m.x, m.y, m.width, m.height, false});
        if (name) XFree(name);
    }
    if (monitors) XRRFreeMonitors(monitors);
    if (result.empty()) result.push_back({"default", "默认屏幕", 0, 0,
        DisplayWidth(connection, DefaultScreen(connection)), DisplayHeight(connection, DefaultScreen(connection)), false});
    XCloseDisplay(connection);
    return result;
}
std::unique_ptr<MediaPipeline> createMedia(const Options &options, std::atomic_bool &cancelled) {
    initializeMedia();
    return std::make_unique<LinuxMedia>(options, cancelled);
}
Json probe(const Options &options, std::atomic_bool &cancelled) {
    auto media = createMedia(options, cancelled);
    auto caps = media->capabilities();
    auto [w, h] = media->sourceSize().value();
    auto ladder = selectLadder(caps, caps, w, h);
    if (ladder.empty()) throw std::runtime_error("编码器与所选屏幕没有可用的 720p/1080p 档位");
    auto format = media->prepareVideo(ladder.front(), 1, [](EncodedSample) {});
    auto result = capabilitiesJson(caps);
    result["encodingVerified"] = !format.sps.empty() && !format.pps.empty();
    auto encoding = media->encodingDiagnostics().value();
    result["requestedEncoder"] = options.encoder;
    result["encoder"] = encoding.encoder;
    result["encoderReason"] = encoding.reason;
    result["hardwareEncoding"] = encoding.hardware;
    result["captureBackend"] = options.display.portal ? "portal-pipewire" :
        options.display.id == "test" ? "test-pattern" : "x11";
    result["width"] = ladder.front().mode.width;
    result["height"] = ladder.front().mode.height;
    result["fps"] = ladder.front().mode.fps;
    result["softwareEncoding"] = !encoding.hardware;
    return result;
}
} // namespace xcast::linux_sender
