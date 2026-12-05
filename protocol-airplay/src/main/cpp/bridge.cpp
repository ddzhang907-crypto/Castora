#include "../../../../native/android/callbacks.hpp"
#include "airplay.hpp"
#include "hls.hpp"
#include <android/log.h>
#include <charconv>
using castora::airplay::Server;
using namespace castora::android_bridge;
namespace {
void fail(JNIEnv *env) {
    if (!env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/io/IOException"), "AirPlay listener unavailable");
}
} // namespace
extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_castora_airplay_NativeAirPlay_preparePlaylist(JNIEnv *e, jobject, jbyteArray input) {
    if (!input || e->GetArrayLength(input) > 4 * 1024 * 1024)
        return nullptr;
    try {
        auto text = bytes(e, input);
        std::string output;
        if (e->ExceptionCheck() || !castora::airplay::expand_hls_playlist(text, output))
            return nullptr;
        return output.empty() ? input : binary(e, output);
    } catch (const std::exception &) {
        return nullptr;
    }
}
extern "C" JNIEXPORT jlong JNICALL Java_app_castora_airplay_NativeAirPlay_open(JNIEnv *e, jobject, jstring addr,
                                                                               jint prefix, jbyteArray name,
                                                                               jstring uuid,
                                                                               jstring public_key, jboolean skip_ads) {
    try {
        return reinterpret_cast<jlong>(
            new Server(ascii(e, addr), prefix, bytes(e, name), ascii(e, uuid), ascii(e, public_key), skip_ads));
    } catch (const std::exception &) {
        fail(e);
        return 0;
    }
}
extern "C" JNIEXPORT jboolean JNICALL Java_app_castora_airplay_NativeAirPlay_pump(JNIEnv *e, jobject,
                                                                                  jlong handle,
                                                                                  jobject callback) {
    try {
        if (!handle || !callback)
            throw std::invalid_argument("Invalid listener");
        auto media = callbacks(e, callback);
        auto server = reinterpret_cast<Server *>(handle);
        auto cls = e->GetObjectClass(callback);
        auto method = e->GetMethodID(cls, "crypto", "(I[B[B)[B");
        auto open = e->GetMethodID(cls, "openLive", "(Z)I");
        auto replaceAudio = e->GetMethodID(cls, "replaceLiveAudio", "([B[B)I");
        auto sample = e->GetMethodID(cls, "liveSample", "(ILjava/nio/ByteBuffer;JII)Z");
        auto active = e->GetMethodID(cls, "liveActive", "()Z");
        auto stop = e->GetMethodID(cls, "stopLive", "()V");
        auto flush = e->GetMethodID(cls, "flushLive", "()V");
        if (!method || !open || !replaceAudio || !sample || !active || !stop || !flush)
            throw std::runtime_error("Missing platform provider");
        auto checked = [&] {
            if (e->ExceptionCheck())
                throw std::runtime_error("Live media callback");
        };
        auto take = e->GetMethodID(cls, "takeResource", "()[Ljava/lang/String;");
        auto deliver = e->GetMethodID(cls, "deliverResource", "(J[BI[B[B)I");
        if (!take || !deliver)
            throw std::runtime_error("Missing sender resource provider");
        castora::airplay::ResourceBackend resources;
        auto retry = e->GetMethodID(cls, "retryResources", "()V");
        if (!retry)
            throw std::runtime_error("Missing sender resource callback");
        resources.retry = [&] {
            e->CallVoidMethod(callback, retry);
            checked();
        };
        resources.take = [&]() -> std::optional<castora::airplay::ResourceRead> {
            auto fields = static_cast<jobjectArray>(e->CallObjectMethod(callback, take));
            checked();
            if (!fields)
                return {};
            if (e->GetArrayLength(fields) != 3)
                throw std::runtime_error("Invalid resource request");
            std::string values[3];
            for (int i = 0; i < 3; i++) {
                auto field = static_cast<jstring>(e->GetObjectArrayElement(fields, i));
                checked();
                values[i] = ascii(e, field);
                e->DeleteLocalRef(field);
            }
            e->DeleteLocalRef(fields);
            uint64_t id = 0;
            if (std::from_chars(values[0].data(), values[0].data() + values[0].size(), id).ec != std::errc{})
                throw std::runtime_error("Invalid resource ID");
            return castora::airplay::ResourceRead{id, std::move(values[1]), std::move(values[2])};
        };
        resources.deliver = [&](uint64_t id, const std::string &url, int code, const std::string &range,
                                const std::string &payload) {
            if (e->PushLocalFrame(4) < 0)
                throw std::runtime_error("JNI frame");
            auto uri = binary(e, url), header = binary(e, range), data = binary(e, payload);
            int result = 500;
            if (!e->ExceptionCheck())
                result = e->CallIntMethod(callback, deliver, static_cast<jlong>(id), uri, code, header, data);
            e->PopLocalFrame(nullptr);
            checked();
            return result;
        };
        castora::airplay::LiveBackend live;
        auto metadata = e->GetMethodID(cls, "liveMetadata", "([B[B[B)V");
        auto progress = e->GetMethodID(cls, "liveProgress", "(JJZJ)V");
        auto takeCommand = e->GetMethodID(cls, "takeLiveCommand", "(Z)[J");
        auto remoteStatus = e->GetMethodID(cls, "liveRemoteStatus", "(ZI)V");
        auto ack = e->GetMethodID(cls, "ackLiveCommand", "(JZ)V");
        auto volume = e->GetMethodID(cls, "liveVolume", "(D)V");
        if (!metadata || !progress || !volume || !takeCommand || !ack || !remoteStatus)
            throw std::runtime_error("Missing music provider");
        live.metadata = [&](const std::string &title, const std::string &artist,
                            const std::optional<std::string> &art) {
            if (e->PushLocalFrame(4) < 0)
                throw std::runtime_error("JNI frame");
            auto t = binary(e, title), a = binary(e, artist), cover = art ? binary(e, *art) : nullptr;
            if (!e->ExceptionCheck())
                e->CallVoidMethod(callback, metadata, t, a, cover);
            e->PopLocalFrame(nullptr);
            checked();
        };
        live.progress = [&](int64_t pos, int64_t dur, bool canSeek, uint64_t revision) {
            e->CallVoidMethod(callback, progress, static_cast<jlong>(pos), static_cast<jlong>(dur),
                              static_cast<jboolean>(canSeek), static_cast<jlong>(revision));
            checked();
        };
        live.remoteStatus = [&](bool controls, int state) {
            e->CallVoidMethod(callback, remoteStatus, static_cast<jboolean>(controls), static_cast<jint>(state));
            checked();
        };
        live.command = [&](bool seek) -> std::optional<castora::airplay::MusicCommand> {
            auto a = static_cast<jlongArray>(e->CallObjectMethod(callback, takeCommand, static_cast<jboolean>(seek)));
            checked();
            if (!a)
                return {};
            if (e->GetArrayLength(a) != 4)
                throw std::runtime_error("Invalid music command");
            jlong v[4];
            e->GetLongArrayRegion(a, 0, 4, v);
            e->DeleteLocalRef(a);
            checked();
            return castora::airplay::MusicCommand{static_cast<uint64_t>(v[0]), static_cast<uint64_t>(v[1]),
                                                  v[2], static_cast<castora::airplay::MusicCommand::Kind>(v[3])};
        };
        live.ack = [&](uint64_t id, bool ok) {
            e->CallVoidMethod(callback, ack, static_cast<jlong>(id), static_cast<jboolean>(ok));
            checked();
        };
        live.volume = [&](double gain) {
            e->CallVoidMethod(callback, volume, gain);
            checked();
        };
        live.open = [&](bool mirror) {
            int code = e->CallIntMethod(callback, open, static_cast<jboolean>(mirror));
            checked();
            return code;
        };
        live.replaceAudio = [&](const castora::media::Command &command) {
            if (e->PushLocalFrame(2) < 0) throw std::runtime_error("JNI frame");
            auto uri = binary(e, command.uri), mime = binary(e, command.mime);
            int code = e->ExceptionCheck() ? 503 : e->CallIntMethod(callback, replaceAudio, uri, mime);
            e->PopLocalFrame(nullptr);
            checked();
            return code;
        };
        live.active = [&] {
            bool ok = e->CallBooleanMethod(callback, active);
            checked();
            return ok;
        };
        live.stop = [&] {
            e->CallVoidMethod(callback, stop);
            checked();
        };
        live.flush = [&] {
            e->CallVoidMethod(callback, flush);
            checked();
        };
        live.sample = [&](castora::airplay::SampleFormat format, const char *data, size_t size, int64_t pts,
                          int rate, int channels) {
            auto buf = e->NewDirectByteBuffer(const_cast<char *>(data), size);
            checked();
            bool ok = e->CallBooleanMethod(callback, sample, static_cast<int>(format), buf,
                                           static_cast<jlong>(pts), rate, channels);
            e->DeleteLocalRef(buf);
            checked();
            return ok;
        };
        server->pump(
            media, 45,
            [&](castora::airplay::Primitive op, const std::string &a, const std::string &b) {
                if (e->PushLocalFrame(4) < 0)
                    throw std::runtime_error("JNI frame");
                auto key = binary(e, a), data = binary(e, b);
                jbyteArray out = nullptr;
                if (!e->ExceptionCheck())
                    out = static_cast<jbyteArray>(
                        e->CallObjectMethod(callback, method, static_cast<int>(op), key, data));
                std::string result;
                if (out && !e->ExceptionCheck())
                    result = bytes(e, out);
                e->PopLocalFrame(nullptr);
                if (e->ExceptionCheck())
                    throw std::runtime_error("AirPlay crypto provider");
                return result;
            },
            [](const char *stage, int code) {
                __android_log_print(ANDROID_LOG_DEBUG, "CastoraAirPlay", "%s %d", stage, code);
            },
            live, resources);
        return server->ready();
    } catch (const std::exception &) {
        fail(e);
        return JNI_FALSE;
    }
}
extern "C" JNIEXPORT void JNICALL Java_app_castora_airplay_NativeAirPlay_close(JNIEnv *, jobject,
                                                                               jlong handle) {
    delete reinterpret_cast<Server *>(handle);
}
