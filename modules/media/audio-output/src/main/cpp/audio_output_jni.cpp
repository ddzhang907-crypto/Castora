#include "pcm_ring.h"
#include "pcm_concealment.h"
#include <jni.h>
#include <oboe/Oboe.h>
#include <oboe/OboeExtensions.h>
#include <array>
#include <memory>
#include <mutex>
#include <time.h>

namespace {
int64_t now_us() {
    timespec stamp{};
    clock_gettime(CLOCK_MONOTONIC, &stamp);
    return static_cast<int64_t>(stamp.tv_sec) * 1000000 + stamp.tv_nsec / 1000;
}
struct Output final : oboe::AudioStreamDataCallback, oboe::AudioStreamErrorCallback {
    const int32_t sample_rate;
    const bool retain_unwritten;
    const bool externally_clocked;
    xcast::PcmRing ring;
    xcast::PcmConcealment concealment;
    explicit Output(int32_t rate, bool catch_up, bool interactive, bool ultra, bool tolerate_bursts, bool external) : sample_rate(rate),
        retain_unwritten(catch_up || interactive || external), externally_clocked(external),
        ring(static_cast<uint32_t>(rate), !external, catch_up, interactive, ultra, tolerate_bursts, external), concealment(rate) {}
    std::shared_ptr<oboe::AudioStream> stream;
    std::atomic<uint32_t> gain{0}, callbacks{0}, consumed{0}, silence{0}, dropped{0}, error{0};
    std::atomic<uint32_t> catch_up_dropped{0}, catch_ups{0}, emergency_catch_ups{0};
    std::array<std::atomic<uint32_t>, 257> age{}, source_age{};
    float current_gain = 0; // Callback only.
    uint32_t rejected = 0, peak = 0, backpressure = 0; // JNI worker only, serialized by registry lock.
    bool open() {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::I16)->setChannelCount(2)->setSampleRate(sample_rate)
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setUsage(oboe::Usage::Media)->setContentType(oboe::ContentType::Music)
            ->setDataCallback(this)->setErrorCallback(this);
        if (builder.openStream(stream) != oboe::Result::OK) return false;
        // Oboe may select Shared, OpenSL ES, or a conversion stream. Report actual values.
        stream->setBufferSizeInFrames(stream->getFramesPerBurst() * 2);
        if (stream->requestStart() != oboe::Result::OK) { stream->close(); stream.reset(); return false; }
        return true;
    }
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream*, void* audio, int32_t frames) override {
        auto* out = static_cast<int16_t*>(audio);
        std::memset(out, 0, static_cast<size_t>(frames) * 4);
        const auto result = ring.read(out, static_cast<uint32_t>(frames), now_us());
        if (result.catch_up_dropped) {
            concealment.skip();
            catch_up_dropped.fetch_add(result.catch_up_dropped, std::memory_order_relaxed);
            catch_ups.fetch_add(1, std::memory_order_relaxed);
            if (result.emergency_catch_up) emergency_catch_ups.fetch_add(1, std::memory_order_relaxed);
        }
        if (!externally_clocked) concealment.process(out, result.frames, static_cast<uint32_t>(frames));
        const float target = gain.load(std::memory_order_relaxed) / 10000.f;
        const float step = (target - current_gain) / std::max(frames, 1);
        for (int32_t i = 0; i < frames; ++i) {
            current_gain += step;
            out[i * 2] = static_cast<int16_t>(out[i * 2] * current_gain);
            out[i * 2 + 1] = static_cast<int16_t>(out[i * 2 + 1] * current_gain);
        }
        current_gain = target;
        callbacks.fetch_add(1, std::memory_order_relaxed);
        consumed.fetch_add(result.frames, std::memory_order_relaxed);
        silence.fetch_add(static_cast<uint32_t>(frames) - result.frames, std::memory_order_relaxed);
        dropped.fetch_add(result.dropped, std::memory_order_relaxed);
        if (result.frames) {
            age[std::min<int64_t>(256, result.max_age_us / 2000)].fetch_add(1, std::memory_order_relaxed);
            source_age[std::min<int64_t>(256, result.max_source_us / 2000)].fetch_add(1, std::memory_order_relaxed);
        }
        return oboe::DataCallbackResult::Continue;
    }
    bool onError(oboe::AudioStream*, oboe::Result result) override {
        error.store(static_cast<uint32_t>(result), std::memory_order_release);
        return true; // Worker owns stop/close; never invoke JNI or destroy from a callback.
    }
    void close() {
        if (!stream) return;
        gain.store(0, std::memory_order_release);
        stream->stop(); stream->close(); stream.reset(); // Joins callbacks before Output destruction.
    }
    ~Output() override { close(); }
};
std::mutex registry_mutex;
struct Entry { int64_t handle = 0; std::unique_ptr<Output> output; };
std::array<Entry, 8> registry;
int64_t next_handle = 1;
Output* lookup(jlong handle) {
    for (auto& entry : registry) if (entry.handle == handle) return entry.output.get();
    return nullptr;
}
jlong percentile(const std::array<std::atomic<uint32_t>, 257>& buckets, uint32_t percent) {
    std::array<uint32_t, 257> snapshot{};
    uint64_t total = 0, cumulative = 0;
    for (size_t i = 0; i < snapshot.size(); ++i) { snapshot[i] = buckets[i].load(); total += snapshot[i]; }
    if (!total) return -1;
    const auto target = (total * percent + 99) / 100;
    for (size_t i = 0; i < snapshot.size(); ++i) {
        cumulative += snapshot[i];
        if (cumulative >= target) return i == 256 ? 512000 : static_cast<jlong>((i + 1) * 2000);
    }
    return -1;
}
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeOpen(JNIEnv*, jobject, jint sample_rate, jboolean catch_up, jboolean interactive, jboolean ultra, jboolean tolerate_bursts, jboolean external) {
    if (sample_rate != 44100 && sample_rate != 48000) return 0;
    std::lock_guard<std::mutex> lock(registry_mutex);
    for (auto& entry : registry) if (!entry.output) {
        auto output = std::make_unique<Output>(sample_rate, catch_up == JNI_TRUE, interactive == JNI_TRUE, ultra == JNI_TRUE, tolerate_bursts == JNI_TRUE, external == JNI_TRUE);
        if (!output->open()) return 0;
        entry.handle = next_handle++; entry.output = std::move(output);
        return entry.handle;
    }
    return 0;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeWrite(JNIEnv* env, jobject, jlong handle,
    jobject buffer, jint offset, jint bytes, jlong decoded, jlong received) {
    auto* data = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    const auto capacity = env->GetDirectBufferCapacity(buffer);
    if (!data || reinterpret_cast<uintptr_t>(data) % 4 || offset < 0 || bytes < 0 || offset % 4 || bytes % 4 ||
        static_cast<int64_t>(offset) + bytes > capacity || decoded <= 0) return -1;
    std::lock_guard<std::mutex> lock(registry_mutex);
    auto* output = lookup(handle);
    if (!output || output->error.load(std::memory_order_acquire)) return -2;
    const auto frames = output->ring.write(reinterpret_cast<int16_t*>(data + offset), bytes / 4, decoded, received);
    if (output->retain_unwritten) {
        if (frames < static_cast<uint32_t>(bytes / 4)) ++output->backpressure;
    } else output->rejected += bytes / 4 - frames;
    output->peak = std::max(output->peak, output->ring.queued());
    return static_cast<jint>(frames * 4);
}
extern "C" JNIEXPORT void JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeControl(JNIEnv*, jobject, jlong handle, jint gain, jboolean flush) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    if (auto* output = lookup(handle)) {
        output->gain.store(static_cast<uint32_t>(std::clamp(gain, 0, 10000)), std::memory_order_release);
        if (flush) output->ring.flush();
    }
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeStats(JNIEnv* env, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    auto* output = lookup(handle);
    if (!output || !output->stream) return nullptr;
    auto& stream = *output->stream;
    const auto stamp = stream.getTimestamp(CLOCK_MONOTONIC);
    const auto xruns = stream.getXRunCount();
    const auto latency = stream.calculateLatencyMillis();
    // OpenSL ES has no AAudioStream. Android 8's extension dereferences a null underlying
    // stream, so querying MMAP must be gated by the actual backend, not library availability.
    const bool mmap = stream.getAudioApi() == oboe::AudioApi::AAudio &&
        stream.getUnderlyingStream() != nullptr && oboe::OboeExtensions::isMMapUsed(&stream);
    const jlong values[] = {
        static_cast<jlong>(stream.getAudioApi()), static_cast<jlong>(stream.getPerformanceMode()),
        static_cast<jlong>(stream.getSharingMode()), mmap,
        stream.getSampleRate(), stream.getHardwareSampleRate(), stream.getFramesPerBurst(),
        stream.getBufferSizeInFrames(), stream.getBufferCapacityInFrames(), output->ring.queued(), output->peak,
        output->callbacks.load(), output->consumed.load(), output->silence.load(),
        output->dropped.load(), output->rejected, xruns ? xruns.value() : -1,
        stamp ? stamp.value().position : -1, latency ? static_cast<jlong>(latency.value() * 1000) : -1,
        static_cast<int32_t>(output->error.load()),
        percentile(output->age, 50), percentile(output->age, 95), percentile(output->age, 99),
        percentile(output->source_age, 50), percentile(output->source_age, 95), percentile(output->source_age, 99),
        output->ring.capacity, output->ring.target_frames(), output->ring.starvations(),
        output->catch_up_dropped.load(), output->catch_ups.load(),
        output->emergency_catch_ups.load(), output->backpressure
    };
    auto result = env->NewLongArray(sizeof(values) / sizeof(values[0]));
    if (result) env->SetLongArrayRegion(result, 0, sizeof(values) / sizeof(values[0]), values);
    return result;
}
// The existing worker health cadence must not depend on verbose statistics.
// No histogram snapshot, timestamp query or Java array allocation is needed here.
extern "C" JNIEXPORT jlong JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeHealth(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    auto* output = lookup(handle);
    if (!output || !output->stream) return -1;
    const auto error = static_cast<int32_t>(output->error.load());
    return error ? error : static_cast<jlong>(output->consumed.load());
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeQueuedDurationUs(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    auto* output = lookup(handle);
    if (!output || !output->stream || output->error.load(std::memory_order_acquire)) return -1;
    // A bounded estimate on OpenSL ES too. No allocation, histogram, timestamp query or callback lock.
    const int64_t frames = output->ring.queued() + std::max(0, output->stream->getBufferSizeInFrames());
    return frames * 1000000 / output->sample_rate;
}
extern "C" JNIEXPORT void JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeClose(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    for (auto& entry : registry) if (entry.handle == handle) {
        entry.output.reset(); entry.handle = 0; return;
    }
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_echo_xcast_audio_OboeAudioSink_nativeClock(JNIEnv* env, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    auto* output = lookup(handle);
    if (!output || !output->stream || output->error.load(std::memory_order_acquire)) return nullptr;
    auto& stream = *output->stream;
    const auto now = now_us();
    const auto stamp = stream.getTimestamp(CLOCK_MONOTONIC);
    const bool valid = stamp && now * 1000 >= stamp.value().timestamp &&
        now * 1000 - stamp.value().timestamp <= 250000000;
    const int64_t played = valid ? stamp.value().position +
        (now * 1000 - stamp.value().timestamp) * stream.getSampleRate() / 1000000000 : -1;
    const int64_t device_frames = valid ? std::max<int64_t>(0, stream.getFramesWritten() - played) : stream.getBufferSizeInFrames();
    const jlong values[] = {now, output->ring.queued() * 1000000LL / output->sample_rate +
        device_frames * 1000000LL / stream.getSampleRate(), valid ? 1 : 0, played};
    auto result = env->NewLongArray(4);
    if (result) env->SetLongArrayRegion(result, 0, 4, values);
    return result;
}
