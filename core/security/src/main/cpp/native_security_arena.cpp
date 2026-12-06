/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://gnu.org>.
 */

#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>
#include <dlfcn.h>
#include <linux/seccomp.h>
#include <linux/filter.h>
#include <linux/audit.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <cstddef>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include <fcntl.h>
#include <android/log.h>
#include <algorithm>
#include <syscall.h>
#include <cstring>
#include <cerrno>
#include <mutex>

#define LOG_TAG "NativeSecurityArena"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

using AFileDescriptorGetFdFn = int (*)(JNIEnv*, jobject);

std::once_flag g_fd_api_once;
AFileDescriptorGetFdFn g_afiledescriptor_get_fd = nullptr;

void ResolveNdkFileDescriptorApi() {
    g_afiledescriptor_get_fd = reinterpret_cast<AFileDescriptorGetFdFn>(
        dlsym(RTLD_DEFAULT, "AFileDescriptor_getFd")
    );
}

__attribute__((no_sanitize("cfi-icall")))
int CallAFileDescriptorGetFd(AFileDescriptorGetFdFn fn, JNIEnv* env, jobject fdObj) {
    return fn(env, fdObj);
}

int ResolveFileDescriptor(JNIEnv* env, jobject fdObj) {
    if (!fdObj) return -1;
    std::call_once(g_fd_api_once, ResolveNdkFileDescriptorApi);
    if (g_afiledescriptor_get_fd) {
        int fd = CallAFileDescriptorGetFd(g_afiledescriptor_get_fd, env, fdObj);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return -1;
        }
        return fd;
    }

    jclass fdClass = env->GetObjectClass(fdObj);
    if (!fdClass) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return -1;
    }
    jfieldID fdField = env->GetFieldID(fdClass, "descriptor", "I");
    if (env->ExceptionCheck() || !fdField) {
        env->ExceptionClear();
        env->DeleteLocalRef(fdClass);
        return -1;
    }
    int fd = env->GetIntField(fdObj, fdField);
    env->DeleteLocalRef(fdClass);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    return fd;
}

#if defined(__aarch64__)
#define FFS_AUDIT_ARCH AUDIT_ARCH_AARCH64
#elif defined(__x86_64__)
#define FFS_AUDIT_ARCH AUDIT_ARCH_X86_64
#endif

#define FFS_DENY(nr) BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (nr), 0, 1), BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM)

std::mutex g_seccomp_mutex;
bool g_seccomp_installed = false;

bool VerifySeccompDenyList() {
    errno = 0;
    int inet_fd = socket(AF_INET, SOCK_STREAM, 0);
    if (inet_fd >= 0) {
        close(inet_fd);
        return false;
    }
    if (errno != EPERM) {
        return false;
    }
    errno = 0;
    int unix_fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (unix_fd >= 0) {
        close(unix_fd);
        return false;
    }
    if (errno != EPERM) {
        return false;
    }
    errno = 0;
    struct sockaddr dummy_addr {};
    dummy_addr.sa_family = AF_UNSPEC;
    int rc = connect(-1, &dummy_addr, sizeof(dummy_addr));
    if (rc == 0 || errno != EPERM) {
        return false;
    }
    return true;
}

constexpr jlong FIND_NOT_FOUND = -1;
constexpr jlong FIND_UNAVAILABLE = -2;

jlong FindSequenceInFd(JNIEnv* env, int fd, jlong startOffset, jlong size, jbyteArray sequence) {
    if (fd < 0 || !sequence || size <= 0 || startOffset < 0 || startOffset >= size) {
        return FIND_UNAVAILABLE;
    }

    jsize seq_len = env->GetArrayLength(sequence);
    if (seq_len <= 0 || seq_len > 4096) return FIND_UNAVAILABLE;

    uint8_t seq_data[4096];
    env->GetByteArrayRegion(sequence, 0, seq_len, reinterpret_cast<jbyte*>(seq_data));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return FIND_UNAVAILABLE;
    }

    const size_t CHUNK_SIZE = 256 * 1024;
    const size_t remaining_span = static_cast<size_t>(
        std::min<jlong>(static_cast<jlong>(CHUNK_SIZE), size - startOffset)
    );
    const size_t mmap_size = std::max<size_t>(4096, (remaining_span + 4095) & ~static_cast<size_t>(4095));
    void* temp_mmap = mmap(nullptr, mmap_size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (temp_mmap == MAP_FAILED) {
        return FIND_UNAVAILABLE;
    }
    uint8_t* const buffer = static_cast<uint8_t*>(temp_mmap);

    jlong current_offset = startOffset;
    const uint8_t target = seq_data[0];
#if defined(__aarch64__)
    const uint8x16_t seq_vec = vdupq_n_u8(target);
#endif
    jlong found_offset = FIND_NOT_FOUND;
    bool io_error = false;

    while (current_offset < size) {
        size_t to_read = static_cast<size_t>(std::min<jlong>(static_cast<jlong>(mmap_size), size - current_offset));
        if (to_read < static_cast<size_t>(seq_len)) break;

        ssize_t bytes_read;
        do {
            bytes_read = pread(fd, buffer, to_read, current_offset);
        } while (bytes_read == -1 && errno == EINTR);

        if (bytes_read < 0) {
            io_error = true;
            break;
        }
        if (bytes_read < seq_len) break;

        ssize_t limit = bytes_read - seq_len;
        ssize_t i = 0;

#if defined(__aarch64__)
        for (; i + 15 <= limit; i += 16) {
            uint8x16_t data_vec = vld1q_u8(&buffer[i]);
            uint8x16_t cmp_res = vceqq_u8(data_vec, seq_vec);

            uint64x2_t res_64 = vreinterpretq_u64_u8(cmp_res);
            if (vgetq_lane_u64(res_64, 0) != 0 || vgetq_lane_u64(res_64, 1) != 0) {
                for (int j = 0; j < 16 && (i + j) <= limit; ++j) {
                    if (buffer[i + j] == target && std::memcmp(&buffer[i + j], seq_data, seq_len) == 0) {
                        found_offset = current_offset + i + j;
                        break;
                    }
                }
                if (found_offset >= 0) break;
            }
        }
#endif

        if (found_offset < 0) {
            for (; i <= limit; ++i) {
                if (buffer[i] == target && std::memcmp(&buffer[i], seq_data, seq_len) == 0) {
                    found_offset = current_offset + i;
                    break;
                }
            }
        }

        posix_fadvise(fd, current_offset, bytes_read, POSIX_FADV_DONTNEED);

        if (found_offset >= 0 || current_offset + bytes_read >= size) break;
        current_offset += (bytes_read - seq_len + 1);
    }

    munmap(temp_mmap, mmap_size);
    return (found_offset < 0 && io_error) ? FIND_UNAVAILABLE : found_offset;
}

}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_hlebkukleuski_fullfilestudio_core_security_SecurityArena_setupSeccompBPF(JNIEnv*, jobject) {
#if defined(FFS_AUDIT_ARCH)
    std::lock_guard<std::mutex> lock(g_seccomp_mutex);
    if (g_seccomp_installed) return VerifySeccompDenyList() ? JNI_TRUE : JNI_FALSE;

    /* Pre-warm Android liblog before installing the filter so its /dev/socket/logdw descriptor
     * is already connected and subsequent log writes use writev() without needing socket/connect. */
    LOGI("seccomp: pre-warming logd channel and installing thread-sync syscall filter");

    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, FFS_AUDIT_ARCH, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
#if defined(__x86_64__)
        BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, 0x40000000, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
#endif
        /* Isolated render process uses Binder ioctl + ashmem/memfd mmap exclusively;
         * block ALL socket creation (including AF_UNIX and socketpair) and ALL socket I/O uniformly. */
        FFS_DENY(__NR_socket),
        FFS_DENY(__NR_socketpair),
        FFS_DENY(__NR_connect),
        FFS_DENY(__NR_bind),
        FFS_DENY(__NR_listen),
        FFS_DENY(__NR_accept4),
#if defined(__NR_accept)
        FFS_DENY(__NR_accept),
#endif
        FFS_DENY(__NR_sendto),
        FFS_DENY(__NR_recvfrom),
        FFS_DENY(__NR_sendmsg),
        FFS_DENY(__NR_recvmsg),
#if defined(__NR_sendmmsg)
        FFS_DENY(__NR_sendmmsg),
#endif
#if defined(__NR_recvmmsg)
        FFS_DENY(__NR_recvmmsg),
#endif
        FFS_DENY(__NR_setsockopt),
        FFS_DENY(__NR_getsockopt),
        FFS_DENY(__NR_ptrace),
        FFS_DENY(__NR_process_vm_readv),
        FFS_DENY(__NR_process_vm_writev),
        FFS_DENY(__NR_execve),
        FFS_DENY(__NR_execveat),
        FFS_DENY(__NR_bpf),
        FFS_DENY(__NR_perf_event_open),
        FFS_DENY(__NR_keyctl),
        FFS_DENY(__NR_add_key),
        FFS_DENY(__NR_request_key),
        FFS_DENY(__NR_mount),
        FFS_DENY(__NR_umount2),
        FFS_DENY(__NR_pivot_root),
        FFS_DENY(__NR_init_module),
        FFS_DENY(__NR_finit_module),
        FFS_DENY(__NR_delete_module),
        FFS_DENY(__NR_kexec_load),
#if defined(__NR_kexec_file_load)
        FFS_DENY(__NR_kexec_file_load),
#endif
        FFS_DENY(__NR_swapon),
        FFS_DENY(__NR_swapoff),
        FFS_DENY(__NR_reboot),
        FFS_DENY(__NR_setns),
        FFS_DENY(__NR_unshare),
        FFS_DENY(__NR_acct),
#if defined(__NR_io_uring_setup)
        FFS_DENY(__NR_io_uring_setup),
        FFS_DENY(__NR_io_uring_enter),
        FFS_DENY(__NR_io_uring_register),
#endif
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {
        static_cast<unsigned short>(sizeof(filter) / sizeof(filter[0])),
        filter,
    };

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        LOGE("seccomp: PR_SET_NO_NEW_PRIVS failed: %d", errno);
        return JNI_FALSE;
    }
    if (syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, &prog) != 0) {
        LOGE("seccomp: filter install failed: %d", errno);
        return JNI_FALSE;
    }
    g_seccomp_installed = true;
    bool verified = VerifySeccompDenyList();
    LOGI("seccomp: deny-list active, socket/connect verified=%d", verified ? 1 : 0);
    return verified ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_me_hlebkukleuski_fullfilestudio_core_security_SecurityArena_fadviseDontNeedFdNative(JNIEnv*, jobject, jint fd, jlong offset, jlong len) {
    if (fd < 0 || offset < 0 || len <= 0) return;
    posix_fadvise(fd, offset, len, POSIX_FADV_DONTNEED);
}

extern "C" JNIEXPORT void JNICALL
Java_me_hlebkukleuski_fullfilestudio_core_security_SecurityArena_fadviseDontNeedNative(JNIEnv* env, jobject, jobject fdObj, jlong offset, jlong len) {
    if (!fdObj || offset < 0 || len <= 0) return;
    int fd = ResolveFileDescriptor(env, fdObj);
    if (fd >= 0) {
        posix_fadvise(fd, offset, len, POSIX_FADV_DONTNEED);
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_hlebkukleuski_fullfilestudio_core_security_SecurityArena_findSequenceNeonFdNative(JNIEnv* env, jobject, jint fd, jlong startOffset, jlong size, jbyteArray sequence) {
    return FindSequenceInFd(env, fd, startOffset, size, sequence);
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_hlebkukleuski_fullfilestudio_core_security_SecurityArena_findSequenceNeonNative(JNIEnv* env, jobject, jobject fdObj, jlong startOffset, jlong size, jbyteArray sequence) {
    if (!fdObj) return FIND_UNAVAILABLE;
    int fd = ResolveFileDescriptor(env, fdObj);
    return FindSequenceInFd(env, fd, startOffset, size, sequence);
}
