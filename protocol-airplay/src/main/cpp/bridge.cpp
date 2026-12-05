#include "../../../../native/android/callbacks.hpp"
#include "airplay.hpp"
#include <android/log.h>
using castora::airplay::Server;
using namespace castora::android_bridge;
namespace {
void fail(JNIEnv *env) {
    if (!env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/io/IOException"), "AirPlay listener unavailable");
}
} // namespace
extern "C" JNIEXPORT jlong JNICALL Java_app_castora_airplay_NativeAirPlay_open(JNIEnv *e, jobject, jstring addr,
                                                                               jint prefix, jbyteArray name,
                                                                               jstring uuid, jstring public_key) {
    try {
        return reinterpret_cast<jlong>(new Server(ascii(e, addr), prefix, bytes(e, name), ascii(e, uuid),
                                                  ascii(e, public_key)));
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
        auto method = e->GetMethodID(e->GetObjectClass(callback), "crypto", "(I[B[B)[B");
        if (!method) throw std::runtime_error("Missing crypto provider");
        server->pump(media, 45, [&](castora::airplay::Primitive op, const std::string &a, const std::string &b) {
            if (e->PushLocalFrame(4) < 0) throw std::runtime_error("JNI frame");
            auto key = binary(e, a), data = binary(e, b);
            jbyteArray out = nullptr;
            if (!e->ExceptionCheck())
                out = static_cast<jbyteArray>(e->CallObjectMethod(callback, method, static_cast<int>(op), key, data));
            std::string result;
            if (out && !e->ExceptionCheck()) result = bytes(e, out);
            e->PopLocalFrame(nullptr);
            if (e->ExceptionCheck()) throw std::runtime_error("AirPlay crypto provider");
            return result;
        }, [](const char *stage, int code) {
            __android_log_print(ANDROID_LOG_DEBUG, "CastoraAirPlay", "%s %d", stage, code);
        });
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
