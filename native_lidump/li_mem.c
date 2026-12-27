/*
 * li_mem.c — 内存读取三件套（arm64 inline svc + x86_64 syscall 双支持）
 * 对齐 Layout Inspect libflass.so：isValid(0x928) / protect(0x9a8) / dumpToFile(0xa08)
 */
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include <unistd.h>
#include <sys/uio.h>
#include <fcntl.h>
#include <errno.h>
#include "li_mem.h"

#if defined(__aarch64__)
static inline long li_sys6(long n, long a, long b, long c, long d, long e, long f) {
    register long x8 __asm__("x8") = n;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory");
    return x0;
}
#define LI_SYS_getpid           172
#define LI_SYS_process_vm_readv 270
#define LI_SYS_mprotect         226
#define LI_SYS_openat           56
#define LI_SYS_write            64
#define LI_SYS_close            57
#else
#include <sys/syscall.h>
#ifndef SYS_process_vm_readv
#if defined(__x86_64__)
#define SYS_process_vm_readv 310
#endif
#endif
static inline long li_sys6(long n, long a, long b, long c, long d, long e, long f) {
    return (long)syscall(n, a, b, c, d, e, f);
}
#define LI_SYS_getpid           SYS_getpid
#define LI_SYS_process_vm_readv SYS_process_vm_readv
#define LI_SYS_mprotect         SYS_mprotect
#define LI_SYS_openat           SYS_openat
#define LI_SYS_write            SYS_write
#define LI_SYS_close            SYS_close
#endif

#define LI_AT_FDCWD (-100)

int li_is_valid_mem(uint64_t addr) {
    if (addr < 0x1000) return 0;
    unsigned char probe = 0;
    struct iovec local  = { &probe, 1 };
    struct iovec remote = { (void *)(uintptr_t)addr, 1 };
    long pid = li_sys6(LI_SYS_getpid, 0, 0, 0, 0, 0, 0);
    long r = li_sys6(LI_SYS_process_vm_readv, pid,
                     (long)(uintptr_t)&local, 1,
                     (long)(uintptr_t)&remote, 1, 0);
    return r == 1;
}

/* 从自身地址读 len 字节到 buf；返回实际读到的字节数（<0 表示错误）。不触碰裸指针，避免 SIGSEGV。 */
long li_read_mem_raw(uint64_t addr, void *buf, size_t len) {
    if (!buf || !len || !addr) return -1;
    long pid = li_sys6(LI_SYS_getpid, 0, 0, 0, 0, 0, 0);
    struct iovec local = { buf, len };
    struct iovec remote = { (void *)(uintptr_t)addr, len };
    return li_sys6(LI_SYS_process_vm_readv, pid,
                   (long)(uintptr_t)&local, 1,
                   (long)(uintptr_t)&remote, 1, 0);
}

int li_dump_mem_read(uint64_t addr, void *buf, size_t len) {
    long r = li_read_mem_raw(addr, buf, len);
    return (r == (long)len) ? 0 : -1;
}

int li_protect_mem(uint64_t addr, uint64_t len, int prot) {
    long page = sysconf(_SC_PAGESIZE);
    if (page <= 0) page = 4096;
    uint64_t start = addr & ~((uint64_t)page - 1);
    uint64_t size = (addr + len) - start;
    long r = li_sys6(LI_SYS_mprotect, (long)start, (long)size, prot, 0, 0, 0);
    return r == 0;
}

/* 用分块 process_vm_readv + write，避免把裸地址直接交给内核 write 触发 EFAULT/短写。 */
int li_dump_to_file(const char *path, uint64_t addr, uint64_t len, int append) {
    if (!path || !*path || addr == 0) return -EINVAL;
    int flags = append ? (O_WRONLY | O_CREAT | O_APPEND)
                       : (O_WRONLY | O_CREAT | O_TRUNC);
    long fd = li_sys6(LI_SYS_openat, LI_AT_FDCWD, (long)(uintptr_t)path, flags, 0666, 0, 0);
    if (fd < 0) return (int)fd;
    unsigned char *buf = (unsigned char *)malloc(0x10000);
    if (!buf) {
        li_sys6(LI_SYS_close, fd, 0, 0, 0, 0, 0);
        return -ENOMEM;
    }
    uint64_t done = 0;
    int rc = 0;
    while (done < len) {
        size_t chunk = (size_t)(len - done > 0x10000 ? 0x10000 : len - done);
        long got = li_read_mem_raw(addr + done, buf, chunk);
        if (got <= 0) { rc = -EIO; break; }
        size_t off = 0;
        while (off < (size_t)got) {
            long w = li_sys6(LI_SYS_write, fd, (long)(uintptr_t)(buf + off),
                             (long)((size_t)got - off), 0, 0, 0);
            if (w <= 0) { rc = -EIO; break; }
            off += (size_t)w;
            done += (uint64_t)w;
        }
        if (rc != 0) break;
    }
    free(buf);
    li_sys6(LI_SYS_close, fd, 0, 0, 0, 0, 0);
    return (rc == 0 && done == len) ? 0 : (rc != 0 ? rc : -EIO);
}

/* ---------- JNI 导出（包名 cn.mhook.lidump） ---------- */
JNIEXPORT jboolean JNICALL
Java_cn_mhook_lidump_MemUtil_isValid(JNIEnv *e, jclass c, jlong addr) {
    (void)e; (void)c;
    return li_is_valid_mem((uint64_t)addr) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_cn_mhook_lidump_MemUtil_protect(JNIEnv *e, jclass c, jlong addr, jlong len, jint prot) {
    (void)e; (void)c;
    return li_protect_mem((uint64_t)addr, (uint64_t)len, prot) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_cn_mhook_lidump_MemUtil_dumpToFile(JNIEnv *e, jclass c, jstring path,
                                        jlong addr, jlong len, jboolean append) {
    (void)c;
    const char *p = (*e)->GetStringUTFChars(e, path, NULL);
    if (!p) return -EINVAL;
    int r = li_dump_to_file(p, (uint64_t)addr, (uint64_t)len, append == JNI_TRUE);
    (*e)->ReleaseStringUTFChars(e, path, p);
    return r;
}
