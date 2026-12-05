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
        auto cls=e->GetObjectClass(callback);
        auto method = e->GetMethodID(cls, "crypto", "(I[B[B)[B");
        auto open=e->GetMethodID(cls,"openLive","(Z)I");
        auto sample=e->GetMethodID(cls,"liveSample","(ILjava/nio/ByteBuffer;JII)Z");
        auto active=e->GetMethodID(cls,"liveActive","()Z");
        auto stop=e->GetMethodID(cls,"stopLive","()V");
        auto flush=e->GetMethodID(cls,"flushLive","()V");
        if (!method || !open || !sample || !active || !stop || !flush) throw std::runtime_error("Missing platform provider");
        auto checked=[&] {if(e->ExceptionCheck())throw std::runtime_error("Live media callback");};
        castora::airplay::LiveBackend live;
        live.open=[&](bool mirror){int code=e->CallIntMethod(callback,open,static_cast<jboolean>(mirror));checked();return code;};
        live.active=[&]{bool ok=e->CallBooleanMethod(callback,active);checked();return ok;};
        live.stop=[&]{e->CallVoidMethod(callback,stop);checked();};
        live.flush=[&]{e->CallVoidMethod(callback,flush);checked();};
        live.sample=[&](castora::airplay::SampleFormat format,const char *data,size_t size,int64_t pts,int rate,int channels){
            auto buf=e->NewDirectByteBuffer(const_cast<char*>(data),size);
            checked();
            bool ok=e->CallBooleanMethod(callback,sample,static_cast<int>(format),buf,static_cast<jlong>(pts),rate,channels);
            e->DeleteLocalRef(buf);checked();return ok;
        };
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
        },live);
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
