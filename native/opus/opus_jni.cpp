#include <jni.h>
#include <opus.h>
#include <array>
#include <cstdint>
#include <memory>
#include <mutex>
#include <unordered_map>

namespace {
struct Codec {
    OpusEncoder* encoder = nullptr;
    OpusDecoder* decoder = nullptr;
    ~Codec() { if (encoder) opus_encoder_destroy(encoder); if (decoder) opus_decoder_destroy(decoder); }
};
std::mutex registry_lock;
std::unordered_map<jlong, std::unique_ptr<Codec>> registry;
jlong next_id = 1;
jmethodID is_read_only;
void* writable(JNIEnv* env, jobject buffer, int size) {
    if (!buffer || size < 0 || env->GetDirectBufferCapacity(buffer) < size) return nullptr;
    const bool immutable = env->CallBooleanMethod(buffer, is_read_only);
    if (env->ExceptionCheck() || immutable) return nullptr;
    return env->GetDirectBufferAddress(buffer);
}
jlong create(bool encode) {
    std::lock_guard<std::mutex> guard(registry_lock);
    if (registry.size() >= 16 || next_id == INT64_MAX) return 0;
    auto codec = std::make_unique<Codec>();
    int error = 0;
    if (encode) {
        codec->encoder = opus_encoder_create(48000, 2, OPUS_APPLICATION_RESTRICTED_LOWDELAY, &error);
        if (!codec->encoder || error != OPUS_OK) return 0;
        if (opus_encoder_ctl(codec->encoder, OPUS_SET_BITRATE(128000)) != OPUS_OK ||
            opus_encoder_ctl(codec->encoder, OPUS_SET_VBR(1)) != OPUS_OK ||
            opus_encoder_ctl(codec->encoder, OPUS_SET_VBR_CONSTRAINT(1)) != OPUS_OK ||
            opus_encoder_ctl(codec->encoder, OPUS_SET_COMPLEXITY(5)) != OPUS_OK ||
            opus_encoder_ctl(codec->encoder, OPUS_SET_DTX(0)) != OPUS_OK ||
            opus_encoder_ctl(codec->encoder, OPUS_SET_INBAND_FEC(0)) != OPUS_OK) return 0;
    } else {
        codec->decoder = opus_decoder_create(48000, 2, &error);
        if (!codec->decoder || error != OPUS_OK) return 0;
    }
    const auto id = next_id++;
    registry.emplace(id, std::move(codec));
    return id;
}
void destroy(jlong id) { std::lock_guard<std::mutex> guard(registry_lock); registry.erase(id); }
}
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    auto type = env->FindClass("java/nio/ByteBuffer");
    if (!type) return JNI_ERR;
    is_read_only = env->GetMethodID(type, "isReadOnly", "()Z");
    env->DeleteLocalRef(type);
    return is_read_only ? JNI_VERSION_1_6 : JNI_ERR;
}
extern "C" JNIEXPORT jlong JNICALL Java_com_echo_xcast_sender_OpusEncoder_create(JNIEnv*, jobject) try {
    return create(true);
} catch (...) { return 0; }
extern "C" JNIEXPORT jint JNICALL Java_com_echo_xcast_sender_OpusEncoder_lookahead(JNIEnv*, jobject, jlong id) try {
    std::lock_guard<std::mutex> guard(registry_lock);
    const auto found = registry.find(id);
    if (found == registry.end() || !found->second->encoder) return -1;
    int samples = 0;
    return opus_encoder_ctl(found->second->encoder, OPUS_GET_LOOKAHEAD(&samples)) == OPUS_OK ? samples : -1;
} catch (...) { return -1; }
extern "C" JNIEXPORT jint JNICALL Java_com_echo_xcast_sender_OpusEncoder_encode(JNIEnv* env, jobject, jlong id,
    jobject input, jint frames, jobject output) try {
    if (frames != 240 && frames != 480) return -1;
    if (!input || env->GetDirectBufferCapacity(input) < frames * 4) return -1;
    auto* src = static_cast<const opus_int16*>(env->GetDirectBufferAddress(input));
    auto* dst = static_cast<unsigned char*>(writable(env, output, 1184));
    if (!src || !dst) return -1;
    std::lock_guard<std::mutex> guard(registry_lock);
    const auto found = registry.find(id);
    if (found == registry.end() || !found->second->encoder) return -1;
    return opus_encode(found->second->encoder, src, frames, dst, 1184);
} catch (...) { return -1; }
extern "C" JNIEXPORT void JNICALL Java_com_echo_xcast_sender_OpusEncoder_destroy(JNIEnv*, jobject, jlong id) try {
    destroy(id);
} catch (...) {}
extern "C" JNIEXPORT jlong JNICALL Java_com_echo_xcast_realtime_OpusDecoder_create(JNIEnv*, jobject) try {
    return create(false);
} catch (...) { return 0; }
extern "C" JNIEXPORT jint JNICALL Java_com_echo_xcast_realtime_OpusDecoder_decode(JNIEnv* env, jobject, jlong id,
    jobject input, jint size, jint frames, jobject output) try {
    if (size < 0 || size > 1184 || (frames != 240 && frames != 480)) return -1;
    const unsigned char* src = nullptr;
    if (size) {
        if (!input || env->GetDirectBufferCapacity(input) < size) return -1;
        src = static_cast<const unsigned char*>(env->GetDirectBufferAddress(input));
        if (!src || opus_packet_get_nb_samples(src, size, 48000) != frames) return -1;
    }
    auto* dst = static_cast<opus_int16*>(writable(env, output, frames * 4));
    if (!dst) return -1;
    std::lock_guard<std::mutex> guard(registry_lock);
    const auto found = registry.find(id);
    if (found == registry.end() || !found->second->decoder) return -1;
    return opus_decode(found->second->decoder, src, size, dst, frames, 0);
} catch (...) { return -1; }
extern "C" JNIEXPORT void JNICALL Java_com_echo_xcast_realtime_OpusDecoder_reset(JNIEnv*, jobject, jlong id) try {
    std::lock_guard<std::mutex> guard(registry_lock);
    const auto found = registry.find(id);
    if (found != registry.end() && found->second->decoder) opus_decoder_ctl(found->second->decoder, OPUS_RESET_STATE);
} catch (...) {}
extern "C" JNIEXPORT void JNICALL Java_com_echo_xcast_realtime_OpusDecoder_destroy(JNIEnv*, jobject, jlong id) try {
    destroy(id);
} catch (...) {}
