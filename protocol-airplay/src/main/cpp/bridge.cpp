#include "../../../../native/android/callbacks.hpp"
#include "airplay.hpp"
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
        server->pump(media, 45);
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
