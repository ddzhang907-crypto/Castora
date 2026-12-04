#include "protocol.hpp"
#include <jni.h>
#include <limits>
#include <stdexcept>
using namespace castora::dlna;
#include "../../../../native/android/callbacks.hpp"
using namespace castora::android_bridge;
namespace {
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
        auto backend = callbacks(e, callback);
        reinterpret_cast<Server *>(handle)->pump(backend, 45);
    } catch (const std::exception &) {
        fail(e);
    }
}
extern "C" JNIEXPORT void JNICALL Java_app_castora_dlna_NativeDlna_close(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Server *>(handle);
}
