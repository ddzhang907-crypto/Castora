#include <jni.h>
#include <sys/socket.h>
#include <poll.h>
#include <time.h>
#include <unistd.h>
#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <new>

namespace {
constexpr int kBatch = 16;
constexpr int kStride = 1216;
constexpr int kFields = 5;
struct Receiver {
    int fd;
    int64_t offset = 0;
    int64_t invalidUntil = 0;
    uint32_t drops = 0;
    bool batchSupported = true;
};
int64_t micros(clockid_t clock) {
    timespec value{};
    clock_gettime(clock, &value);
    return static_cast<int64_t>(value.tv_sec) * 1000000 + value.tv_nsec / 1000;
}
void fail(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/io/IOException"), message);
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_echo_xcast_receiver_NativeUdp_open(JNIEnv*, jobject, jint original) {
    int fd = dup(original);
    if (fd < 0) return 0;
    int enabled = 1;
    // A missing timestamp is explicitly reported, never fabricated as kernel arrival.
    setsockopt(fd, SOL_SOCKET, SO_TIMESTAMPNS, &enabled, sizeof(enabled));
    setsockopt(fd, SOL_SOCKET, SO_RXQ_OVFL, &enabled, sizeof(enabled));
    auto* receiver = new (std::nothrow) Receiver{fd};
    if (!receiver) { close(fd); return 0; }
    receiver->offset = micros(CLOCK_MONOTONIC) - micros(CLOCK_REALTIME);
    return reinterpret_cast<jlong>(receiver);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_echo_xcast_receiver_NativeUdp_receive(JNIEnv* env, jobject, jlong handle,
                                              jobject buffer, jlongArray metadata) {
    auto* receiver = reinterpret_cast<Receiver*>(handle);
    auto* bytes = static_cast<char*>(env->GetDirectBufferAddress(buffer));
    if (!receiver || !bytes || env->GetDirectBufferCapacity(buffer) < kBatch * kStride ||
        env->GetArrayLength(metadata) < kBatch * kFields) {
        fail(env, "Invalid UDP receive buffer"); return 0;
    }
    pollfd descriptor{receiver->fd, POLLIN, 0};
    int ready;
    do { ready = poll(&descriptor, 1, 10); } while (ready < 0 && errno == EINTR);
    if (ready == 0) return 0;
    if (ready < 0 || !(descriptor.revents & POLLIN)) {
        fail(env, "UDP receive poll failed"); return 0;
    }
    mmsghdr messages[kBatch]{};
    iovec vectors[kBatch]{};
    // cmsghdr alignment matters on both 32-bit ARM and arm64.
    struct Control {
        alignas(cmsghdr) char bytes[CMSG_SPACE(sizeof(timespec)) + CMSG_SPACE(sizeof(uint32_t))];
    } controls[kBatch]{};
    for (int i = 0; i < kBatch; ++i) {
        vectors[i] = {bytes + i * kStride, kStride};
        messages[i].msg_hdr.msg_iov = &vectors[i];
        messages[i].msg_hdr.msg_iovlen = 1;
        messages[i].msg_hdr.msg_control = controls[i].bytes;
        messages[i].msg_hdr.msg_controllen = sizeof(controls[i].bytes);
    }
    // Read only what is already available; never wait to fill a batch or use the
    // recvmmsg timeout (which may wait indefinitely for an incomplete batch).
    int count = -1;
    if (receiver->batchSupported) {
        do { count = recvmmsg(receiver->fd, messages, kBatch, MSG_DONTWAIT | MSG_TRUNC, nullptr); }
        while (count < 0 && errno == EINTR);
        if (count < 0 && errno == ENOSYS) receiver->batchSupported = false;
    }
    if (!receiver->batchSupported) {
        do { count = recvmsg(receiver->fd, &messages[0].msg_hdr, MSG_DONTWAIT | MSG_TRUNC); }
        while (count < 0 && errno == EINTR);
        if (count >= 0) { messages[0].msg_len = count; count = 1; }
    }
    if (count < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) return 0;
        fail(env, "UDP receive failed"); return 0;
    }
    const int64_t readUs = micros(CLOCK_MONOTONIC);
    const int64_t offset = micros(CLOCK_MONOTONIC) - micros(CLOCK_REALTIME);
    // Do not turn a wall-clock correction into artificial network congestion.
    if (std::llabs(offset - receiver->offset) > 10000) receiver->invalidUntil = readUs + 1000000;
    receiver->offset = offset;
    jlong output[kBatch * kFields]{};
    for (int i = 0; i < count; ++i) {
        int64_t arrival = readUs;
        bool timestamped = false;
        for (cmsghdr* c = CMSG_FIRSTHDR(&messages[i].msg_hdr); c;
             c = CMSG_NXTHDR(&messages[i].msg_hdr, c)) {
            if (c->cmsg_level != SOL_SOCKET) continue;
            if (c->cmsg_type == SCM_TIMESTAMPNS && c->cmsg_len >= CMSG_LEN(sizeof(timespec))) {
                timespec stamp{};
                std::memcpy(&stamp, CMSG_DATA(c), sizeof(stamp));
                int64_t mapped = static_cast<int64_t>(stamp.tv_sec) * 1000000 + stamp.tv_nsec / 1000 + offset;
                if (readUs >= receiver->invalidUntil && mapped <= readUs + 1000 && readUs - mapped <= 5000000) {
                    arrival = mapped < readUs ? mapped : readUs;
                    timestamped = true;
                }
            } else if (c->cmsg_type == SO_RXQ_OVFL && c->cmsg_len >= CMSG_LEN(sizeof(uint32_t))) {
                std::memcpy(&receiver->drops, CMSG_DATA(c), sizeof(receiver->drops));
            }
        }
        output[i * kFields] = messages[i].msg_len;
        output[i * kFields + 1] = arrival;
        output[i * kFields + 2] = readUs;
        output[i * kFields + 3] = receiver->drops;
        output[i * kFields + 4] = timestamped && !(messages[i].msg_hdr.msg_flags & MSG_CTRUNC);
    }
    env->SetLongArrayRegion(metadata, 0, count * kFields, output);
    return count;
}

extern "C" JNIEXPORT void JNICALL
Java_com_echo_xcast_receiver_NativeUdp_close(JNIEnv*, jobject, jlong handle) {
    auto* receiver = reinterpret_cast<Receiver*>(handle);
    if (receiver) { close(receiver->fd); delete receiver; }
}
