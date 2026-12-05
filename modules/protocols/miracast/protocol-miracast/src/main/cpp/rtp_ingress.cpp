#include <jni.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <poll.h>
#include <time.h>
#include <unistd.h>
#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <new>

namespace {
constexpr int kBatch = 8;
constexpr int kStride = 65535;
constexpr int kFields = 6;
struct Receiver {
    int fd;
    unsigned char address[16]{};
    int addressSize = 0;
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
int peerPort(const Receiver* receiver, const sockaddr_storage& address, socklen_t size) {
    if (address.ss_family == AF_INET && size >= static_cast<socklen_t>(sizeof(sockaddr_in))) {
        const auto* peer = reinterpret_cast<const sockaddr_in*>(&address);
        if (receiver->addressSize == 4 && std::memcmp(receiver->address, &peer->sin_addr, 4) == 0)
            return ntohs(peer->sin_port);
    } else if (address.ss_family == AF_INET6 && size >= static_cast<socklen_t>(sizeof(sockaddr_in6))) {
        const auto* peer = reinterpret_cast<const sockaddr_in6*>(&address);
        if (receiver->addressSize == 16 && std::memcmp(receiver->address, &peer->sin6_addr, 16) == 0)
            return ntohs(peer->sin6_port);
        if (receiver->addressSize == 4 && IN6_IS_ADDR_V4MAPPED(&peer->sin6_addr) &&
            std::memcmp(receiver->address, &peer->sin6_addr.s6_addr[12], 4) == 0)
            return ntohs(peer->sin6_port);
    }
    return -1;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_echo_xcast_miracast_transport_NativeRtpIngress_open(JNIEnv* env, jobject, jint original, jbyteArray address) {
    const int size = env->GetArrayLength(address);
    if (size != 4 && size != 16) return 0;
    int fd = dup(original);
    if (fd < 0) return 0;
    auto* receiver = new (std::nothrow) Receiver{fd};
    if (!receiver) { close(fd); return 0; }
    env->GetByteArrayRegion(address, 0, size, reinterpret_cast<jbyte*>(receiver->address));
    if (env->ExceptionCheck()) { close(fd); delete receiver; return 0; }
    receiver->addressSize = size;
    if (size == 16) {
        in6_addr expected{};
        std::memcpy(&expected, receiver->address, 16);
        if (IN6_IS_ADDR_V4MAPPED(&expected)) {
            std::memmove(receiver->address, receiver->address + 12, 4);
            receiver->addressSize = 4;
        }
    }
    int enabled = 1;
    setsockopt(fd, SOL_SOCKET, SO_TIMESTAMPNS, &enabled, sizeof(enabled));
    setsockopt(fd, SOL_SOCKET, SO_RXQ_OVFL, &enabled, sizeof(enabled));
    receiver->offset = micros(CLOCK_MONOTONIC) - micros(CLOCK_REALTIME);
    return reinterpret_cast<jlong>(receiver);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_echo_xcast_miracast_transport_NativeRtpIngress_receive(JNIEnv* env, jobject, jlong handle,
                                                              jobject buffer, jlongArray metadata) {
    auto* receiver = reinterpret_cast<Receiver*>(handle);
    auto* bytes = static_cast<char*>(env->GetDirectBufferAddress(buffer));
    if (!receiver || !bytes || env->GetDirectBufferCapacity(buffer) < kBatch * kStride ||
        env->GetArrayLength(metadata) < kBatch * kFields) {
        fail(env, "Invalid RTP receive buffer"); return 0;
    }
    pollfd descriptor{receiver->fd, POLLIN, 0};
    int ready;
    do { ready = poll(&descriptor, 1, 10); } while (ready < 0 && errno == EINTR);
    if (ready == 0) return 0;
    if (ready < 0 || !(descriptor.revents & POLLIN)) {
        fail(env, "RTP receive poll failed"); return 0;
    }
    mmsghdr messages[kBatch]{};
    iovec vectors[kBatch]{};
    sockaddr_storage peers[kBatch]{};
    struct Control {
        alignas(cmsghdr) char bytes[CMSG_SPACE(sizeof(timespec)) + CMSG_SPACE(sizeof(uint32_t))];
    } controls[kBatch]{};
    for (int i = 0; i < kBatch; ++i) {
        vectors[i] = {bytes + i * kStride, kStride};
        messages[i].msg_hdr.msg_iov = &vectors[i];
        messages[i].msg_hdr.msg_iovlen = 1;
        messages[i].msg_hdr.msg_name = &peers[i];
        messages[i].msg_hdr.msg_namelen = sizeof(peers[i]);
        messages[i].msg_hdr.msg_control = controls[i].bytes;
        messages[i].msg_hdr.msg_controllen = sizeof(controls[i].bytes);
    }
    // Nonblocking drain of available datagrams: no extra wait for a full batch.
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
        fail(env, "RTP receive failed"); return 0;
    }
    const int64_t readUs = micros(CLOCK_MONOTONIC);
    const int64_t offset = micros(CLOCK_MONOTONIC) - micros(CLOCK_REALTIME);
    // Preserve the original timestamp through the queue. Reject wall-clock jumps
    // and missing/truncated control data rather than inventing a kernel arrival.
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
                const int64_t mapped = static_cast<int64_t>(stamp.tv_sec) * 1000000 + stamp.tv_nsec / 1000 + offset;
                if (readUs >= receiver->invalidUntil && mapped <= readUs + 1000 && readUs - mapped <= 5000000) {
                    arrival = mapped < readUs ? mapped : readUs;
                    timestamped = true;
                }
            } else if (c->cmsg_type == SO_RXQ_OVFL && c->cmsg_len >= CMSG_LEN(sizeof(uint32_t))) {
                std::memcpy(&receiver->drops, CMSG_DATA(c), sizeof(receiver->drops));
            }
        }
        if (messages[i].msg_hdr.msg_flags & MSG_CTRUNC) { timestamped = false; arrival = readUs; }
        const int port = peerPort(receiver, peers[i], messages[i].msg_hdr.msg_namelen);
        const bool accepted = port >= 0 && messages[i].msg_len <= kStride &&
            !(messages[i].msg_hdr.msg_flags & MSG_TRUNC);
        output[i * kFields] = accepted ? messages[i].msg_len : 0;
        output[i * kFields + 1] = arrival;
        output[i * kFields + 2] = readUs;
        output[i * kFields + 3] = receiver->drops;
        output[i * kFields + 4] = timestamped;
        output[i * kFields + 5] = port;
    }
    env->SetLongArrayRegion(metadata, 0, count * kFields, output);
    return count;
}

extern "C" JNIEXPORT void JNICALL
Java_com_echo_xcast_miracast_transport_NativeRtpIngress_close(JNIEnv*, jobject, jlong handle) {
    auto* receiver = reinterpret_cast<Receiver*>(handle);
    if (receiver) { close(receiver->fd); delete receiver; }
}
