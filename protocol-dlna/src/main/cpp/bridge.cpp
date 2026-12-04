#include "protocol.hpp"
#include <jni.h>
#include <limits>
#include <stdexcept>
using namespace castora::dlna;
namespace {
// The pump and its handle have one coroutine owner. JNI references live only for this synchronous call.
std::string ascii(JNIEnv *e, jstring s) {
    const char *str = e->GetStringUTFChars(s, nullptr);
    if (!str)
        throw std::runtime_error("String unavailable");
    std::string result(str);
    e->ReleaseStringUTFChars(s, str);
    return result;
}
std::string bytes(JNIEnv *e, jbyteArray data) {
    std::string out(static_cast<size_t>(e->GetArrayLength(data)), 0);
    e->GetByteArrayRegion(data, 0, static_cast<jsize>(out.size()), reinterpret_cast<jbyte *>(out.data()));
    return out;
}
jbyteArray binary(JNIEnv *e, const std::string &s) {
    auto out = e->NewByteArray(static_cast<jsize>(s.size()));
    if (out)
        e->SetByteArrayRegion(out, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    return out;
}
void fail(JNIEnv *e) {
    if (!e->ExceptionCheck())
        e->ThrowNew(e->FindClass("java/io/IOException"), "DLNA network operation failed");
}
} // namespace
extern "C" JNIEXPORT jlong JNICALL Java_app_castora_dlna_NativeDlna_open(JNIEnv *e, jobject, jstring address,
                                                                         jint prefix, jbyteArray name,
                                                                         jstring uuid) {
    try {
        return reinterpret_cast<jlong>(new Server(ascii(e, address), prefix, bytes(e, name), ascii(e, uuid)));
    } catch (const std::exception &) {
        fail(e);
        return 0;
    }
}
extern "C" JNIEXPORT void JNICALL Java_app_castora_dlna_NativeDlna_pump(JNIEnv *e, jobject, jlong handle,
                                                                        jobject callback) {
    if (!handle || !callback) {
        fail(e);
        return;
    }
    try {
        auto cls = e->GetObjectClass(callback);
        auto act = e->GetMethodID(cls, "command", "(I[B[B[B[BJ)I");
        auto clock = e->GetMethodID(cls, "clock", "()[J");
        if (!act || !clock)
            return;
        Backend backend;
        backend.command = [&](const Command &c) {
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
        backend.playback = [&]() {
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
        reinterpret_cast<Server *>(handle)->pump(backend, 45);
    } catch (const std::exception &) {
        fail(e);
    }
}
extern "C" JNIEXPORT void JNICALL Java_app_castora_dlna_NativeDlna_close(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Server *>(handle);
}
