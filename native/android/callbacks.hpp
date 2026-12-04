#pragma once
#include "../media/backend.hpp"
#include <jni.h>
#include <stdexcept>
namespace castora::android_bridge {
using namespace castora::media;
// The pump and its handle have one coroutine owner. JNI references live only for this synchronous call.
inline std::string ascii(JNIEnv *e, jstring s) {
    const char *str = e->GetStringUTFChars(s, nullptr);
    if (!str)
        throw std::runtime_error("String unavailable");
    std::string result(str);
    e->ReleaseStringUTFChars(s, str);
    return result;
}
inline std::string bytes(JNIEnv *e, jbyteArray data) {
    std::string out(static_cast<size_t>(e->GetArrayLength(data)), 0);
    e->GetByteArrayRegion(data, 0, static_cast<jsize>(out.size()), reinterpret_cast<jbyte *>(out.data()));
    return out;
}
inline jbyteArray binary(JNIEnv *e, const std::string &s) {
    auto out = e->NewByteArray(static_cast<jsize>(s.size()));
    if (out)
        e->SetByteArrayRegion(out, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    return out;
}
inline Backend callbacks(JNIEnv *e, jobject callback) {
    auto cls = e->GetObjectClass(callback);
    auto act = e->GetMethodID(cls, "command", "(I[B[B[B[BJ)I");
    auto clock = e->GetMethodID(cls, "clock", "()[J");
    if (!act || !clock)
        throw std::runtime_error("Missing media callbacks");
    Backend backend;
    backend.command = [e, callback, act](const Command &c) {
        if (e->PushLocalFrame(8) < 0)
            throw std::runtime_error("JNI frame");
        auto uri = binary(e, c.uri), mime = binary(e, c.mime), title = binary(e, c.title),
             artist = binary(e, c.artist);
        jint code = 501;
        if (!e->ExceptionCheck())
            code = e->CallIntMethod(callback, act, static_cast<jint>(c.action), uri, mime, title, artist,
                                    static_cast<jlong>(c.value));
        e->PopLocalFrame(nullptr);
        if (e->ExceptionCheck())
            throw std::runtime_error("Media callback");
        return static_cast<int>(code);
    };
    backend.playback = [e, callback, clock]() {
        auto array = static_cast<jlongArray>(e->CallObjectMethod(callback, clock));
        if (e->ExceptionCheck() || !array || e->GetArrayLength(array) != 6)
            throw std::runtime_error("Invalid media clock");
        jlong v[6]{};
        e->GetLongArrayRegion(array, 0, 6, v);
        e->DeleteLocalRef(array);
        if (v[0] < 0 || v[0] > 6)
            throw std::runtime_error("Invalid state");
        return Playback{static_cast<State>(v[0]), v[1], v[2], static_cast<int>(v[3]), v[4] != 0, v[5] != 0};
    };
    return backend;
}
} // namespace castora::android_bridge
