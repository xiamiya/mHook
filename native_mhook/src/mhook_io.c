/*
 * mhook_sigbypass - native signature-check bypass via IO redirection.
 *
 * Strategy (ZenPatch-derived, Xposed-free):
 *   Agent Application calls mhook_init() as the first statement in
 *   attachBaseContext(). This registers Dobby inline hooks (NOT PLT hooks,
 *   so a hardened shell that resolves libc symbols by hand cannot bypass us)
 *   that redirect every open/stat/read of the process's own base.apk to a
 *   pristine copy of the ORIGINAL APK (assets/origin.apk extracted to
 *   /data/data/<pkg>/cache/origin.apk by the agent application).
 *
 *   Result: any native anti-tamper that parses the APK on disk (v2/v3
 *   signing block, file hashes, inode checks, dex checksums) sees the
 *   original bytes and original stat attributes.
 *
 * Build: NDK + prebuilt libdobby.a (shadow3aaa/dobby-api).
 */

#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>
#include <dlfcn.h>
#include <sys/uio.h>
#include <sys/syscall.h>

#include "dobby.h"

#define LOG_TAG "mhook_sig"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ------------------------------------------------------------------ */
/* State                                                              */
/* ------------------------------------------------------------------ */

static bool g_enabled = false;

/* absolute path of the process's own base.apk (computed at init from
 * /proc/self/cmdline + /proc/self/maps first base.apk) */
static char g_self_apk[4096];
static size_t g_self_apk_len;

/* absolute path of the pristine original APK placed by the agent app */
static char g_origin_apk[4096];
static size_t g_origin_apk_len;

/* inode of origin.apk to fake for fstat/statx */
static ino_t g_origin_ino;

/* ------------------------------------------------------------------ */
/* syscall forward declarations                                       */
/* ------------------------------------------------------------------ */

typedef int (*openat64_t)(int dirfd, const char *path, int flags, ...);
typedef int (*open_t)(const char *path, int flags, ...);
typedef int (*fstat64_t)(int fd, struct stat64 *buf);
typedef int (*fstatat64_t)(int dirfd, const char *path, struct stat64 *buf, int flags);
typedef int (*stat64_t)(const char *path, struct stat64 *buf);
typedef int (*statx_t)(int dirfd, const char *path, int flags, unsigned int mask, void *buf);
typedef ssize_t (*read_t)(int fd, void *buf, size_t count);
typedef ssize_t (*pread64_t)(int fd, void *buf, size_t count, off_t offset);
typedef ssize_t (*preadv64_t)(int fd, const struct iovec *iov, int iovcnt, off_t offset);

static openat64_t orig_openat64;
static open_t orig_open;
static fstat64_t orig_fstat64;
static fstatat64_t orig_fstatat64;
static stat64_t orig_stat64;
static statx_t orig_statx;
static read_t orig_read;
static pread64_t orig_pread64;
static preadv64_t orig_preadv64;

/* ------------------------------------------------------------------ */
/* path helpers                                                       */
/* ------------------------------------------------------------------ */

/* Build a resolved absolute path for a given dirfd+path pair into out
 * (best effort).  Returns true on success. */
static bool make_abs_path(int dirfd, const char *path, char *out, size_t outsz) {
    if (path == NULL) return false;
    if (path[0] == '/') {
        snprintf(out, outsz, "%s", path);
        return true;
    }
    if (dirfd == AT_FDCWD) {
        if (getcwd(out, (size_t)outsz) == NULL) return false;
        size_t len = strlen(out);
        snprintf(out + len, outsz - len, "/%s", path);
        return true;
    }
    /* resolve dirfd via /proc/self/fd/<dirfd> */
    char fdpath[64];
    snprintf(fdpath, sizeof(fdpath), "/proc/self/fd/%d", dirfd);
    char link[4096];
    ssize_t n = readlink(fdpath, link, sizeof(link) - 1);
    if (n <= 0) return false;
    link[n] = '\0';
    snprintf(out, outsz, "%s/%s", link, path);
    return true;
}

static bool is_self_apk_path(const char *path) {
    if (path == NULL || g_self_apk_len == 0) return false;
    /* exact match, or .../base.apk under the app data path */
    if (strcmp(path, g_self_apk) == 0) return true;
    if (strstr(path, "base.apk") != NULL) return true;
    return false;
}

/* resolve an fd back to its path via /proc/self/fd/<fd> */
static bool fd_to_path(int fd, char *out, size_t outsz) {
    char fdpath[64];
    snprintf(fdpath, sizeof(fdpath), "/proc/self/fd/%d", fd);
    char link[4096];
    ssize_t n = readlink(fdpath, link, sizeof(link) - 1);
    if (n <= 0) return false;
    link[n] = '\0';
    snprintf(out, outsz, "%s", link);
    return true;
}

/* Is this fd the process's own base.apk? Used to gate the inode camouflage:
 * faking the inode for EVERY fd would break SQLite (it keys its global lock
 * table on st_dev/st_ino and would think the database is origin.apk). */
static bool fd_is_self_apk(int fd) {
    char link[4096];
    if (!fd_to_path(fd, link, sizeof(link))) return false;
    return is_self_apk_path(link);
}

static const char *redirect_path(const char *path) {
    if (g_enabled && g_origin_apk_len > 0 && is_self_apk_path(path)) {
        return g_origin_apk;
    }
    return path;
}

/* ------------------------------------------------------------------ */
/* hooked functions                                                   */
/* ------------------------------------------------------------------ */

static int fake_openat64(int dirfd, const char *path, int flags, ...) {
    va_list ap;
    va_start(ap, flags);
    mode_t mode = va_arg(ap, mode_t);
    va_end(ap);

    char abs[4096];
    const char *use = path;
    if (make_abs_path(dirfd, path, abs, sizeof(abs))) {
        const char *r = redirect_path(abs);
        if (r != abs) {
            LOGI("openat64 redirect '%s' -> '%s'", abs, r);
            use = r;
            dirfd = AT_FDCWD;
        }
    }
    return orig_openat64(dirfd, use, flags, mode);
}

static int fake_open(const char *path, int flags, ...) {
    va_list ap;
    va_start(ap, flags);
    mode_t mode = va_arg(ap, mode_t);
    va_end(ap);

    char abs[4096];
    const char *use = path;
    if (make_abs_path(AT_FDCWD, path, abs, sizeof(abs))) {
        const char *r = redirect_path(abs);
        if (r != abs) {
            LOGI("open redirect '%s' -> '%s'", abs, r);
            use = r;
        }
    }
    return orig_open(use, flags, mode);
}

static int fake_fstat64(int fd, struct stat64 *buf) {
    int ret = orig_fstat64(fd, buf);
    if (ret == 0 && g_origin_ino != 0 && buf != NULL && fd_is_self_apk(fd)) {
        buf->st_ino = g_origin_ino;
    }
    return ret;
}

static int fake_fstatat64(int dirfd, const char *path, struct stat64 *buf, int flags) {
    char abs[4096] = "";
    const char *use = path;
    if (make_abs_path(dirfd, path, abs, sizeof(abs))) {
        const char *r = redirect_path(abs);
        if (r != abs) {
            LOGI("fstatat64 redirect '%s' -> '%s'", abs, r);
            use = r;
            dirfd = AT_FDCWD;
        }
    }
    int ret = orig_fstatat64(dirfd, use, buf, flags);
    if (ret == 0 && g_origin_ino != 0 && buf != NULL && is_self_apk_path(abs)) {
        buf->st_ino = g_origin_ino;
    }
    return ret;
}

static int fake_stat64(const char *path, struct stat64 *buf) {
    char abs[4096] = "";
    const char *use = path;
    if (make_abs_path(AT_FDCWD, path, abs, sizeof(abs))) {
        const char *r = redirect_path(abs);
        if (r != abs) {
            LOGI("stat64 redirect '%s' -> '%s'", abs, r);
            use = r;
        }
    }
    int ret = orig_stat64(use, buf);
    if (ret == 0 && g_origin_ino != 0 && buf != NULL && is_self_apk_path(abs)) {
        buf->st_ino = g_origin_ino;
    }
    return ret;
}

static int fake_statx(int dirfd, const char *path, int flags, unsigned int mask, void *buf) {
    char abs[4096];
    const char *use = path;
    if (make_abs_path(dirfd, path, abs, sizeof(abs))) {
        const char *r = redirect_path(abs);
        if (r != abs) {
            LOGI("statx redirect '%s' -> '%s'", abs, r);
            use = r;
            dirfd = AT_FDCWD;
        }
    }
    return orig_statx(dirfd, use, flags, mask, buf);
}

/* ------------------------------------------------------------------ */
/* init / JNI                                                         */
/* ------------------------------------------------------------------ */

static ino_t stat_origin_ino(void) {
    if (g_origin_apk_len == 0) return 0;
    struct stat64 st;
    if (stat64(g_origin_apk, &st) == 0) {
        return st.st_ino;
    }
    return 0;
}

static void discover_self_apk(void) {
    /* 1) read /proc/self/cmdline (com.app.pkg) -> /data/app/.../base.apk is
     *    not directly derivable; instead scan /proc/self/maps for the first
     *    base.apk mapped by our own uid. */
    FILE *f = fopen("/proc/self/maps", "r");
    if (f == NULL) return;
    char line[1024];
    while (fgets(line, sizeof(line), f) != NULL) {
        char *path = strrchr(line, ' ');
        if (path == NULL) continue;
        path++;
        size_t plen = strcspn(path, "\r\n");
        if (plen >= 8 && strncmp(path + plen - 8, "base.apk", 8) == 0) {
            size_t n = plen;
            if (n >= sizeof(g_self_apk)) n = sizeof(g_self_apk) - 1;
            memcpy(g_self_apk, path, n);
            g_self_apk[n] = '\0';
            g_self_apk_len = n;
            break;
        }
    }
    fclose(f);
    if (g_self_apk_len == 0) {
        LOGE("discover_self_apk: no base.apk found in maps");
    } else {
        LOGI("self apk: %s", g_self_apk);
    }
}

static void register_hooks(void) {
    void *sym_openat64 = dlsym(RTLD_DEFAULT, "openat64");
    void *sym_open = dlsym(RTLD_DEFAULT, "open");
    void *sym_fstat64 = dlsym(RTLD_DEFAULT, "fstat64");
    void *sym_fstatat64 = dlsym(RTLD_DEFAULT, "fstatat64");
    void *sym_stat64 = dlsym(RTLD_DEFAULT, "stat64");
    void *sym_statx = dlsym(RTLD_DEFAULT, "statx");

    if (sym_openat64 != NULL &&
        DobbyHook(sym_openat64, (dobby_dummy_func_t)fake_openat64,
                  (dobby_dummy_func_t *)&orig_openat64) != 0) {
        LOGW("DobbyHook openat64 failed");
    } else if (sym_openat64 != NULL) {
        LOGI("hooked openat64");
    }
    if (sym_open != NULL &&
        DobbyHook(sym_open, (dobby_dummy_func_t)fake_open,
                  (dobby_dummy_func_t *)&orig_open) != 0) {
        LOGW("DobbyHook open failed");
    } else if (sym_open != NULL) {
        LOGI("hooked open");
    }
    if (sym_fstat64 != NULL &&
        DobbyHook(sym_fstat64, (dobby_dummy_func_t)fake_fstat64,
                  (dobby_dummy_func_t *)&orig_fstat64) != 0) {
        LOGW("DobbyHook fstat64 failed");
    } else if (sym_fstat64 != NULL) {
        LOGI("hooked fstat64");
    }
    if (sym_fstatat64 != NULL &&
        DobbyHook(sym_fstatat64, (dobby_dummy_func_t)fake_fstatat64,
                  (dobby_dummy_func_t *)&orig_fstatat64) != 0) {
        LOGW("DobbyHook fstatat64 failed");
    } else if (sym_fstatat64 != NULL) {
        LOGI("hooked fstatat64");
    }
    if (sym_stat64 != NULL &&
        DobbyHook(sym_stat64, (dobby_dummy_func_t)fake_stat64,
                  (dobby_dummy_func_t *)&orig_stat64) != 0) {
        LOGW("DobbyHook stat64 failed");
    } else if (sym_stat64 != NULL) {
        LOGI("hooked stat64");
    }
    /* statx may be present on newer devices; not fatal if missing */
    if (sym_statx != NULL &&
        DobbyHook(sym_statx, (dobby_dummy_func_t)fake_statx,
                  (dobby_dummy_func_t *)&orig_statx) == 0) {
        LOGI("hooked statx");
    }
}

void mhook_init(const char *origin_apk_path) {
    if (g_enabled) return;
    LOGI("mhook_init called with origin=%s", origin_apk_path ? origin_apk_path : "(null)");

    if (origin_apk_path != NULL && origin_apk_path[0] != '\0') {
        size_t n = strlen(origin_apk_path);
        if (n >= sizeof(g_origin_apk)) n = sizeof(g_origin_apk) - 1;
        memcpy(g_origin_apk, origin_apk_path, n);
        g_origin_apk[n] = '\0';
        g_origin_apk_len = n;
    }

    discover_self_apk();
    if (g_self_apk_len == 0) {
        LOGE("abort init: cannot locate self apk");
        return;
    }
    g_origin_ino = stat_origin_ino();
    if (g_origin_ino == 0) {
        LOGW("origin apk not present yet, inode faking disabled");
    }

    register_hooks();
    g_enabled = true;
    LOGI("mhook_sigbypass initialized (origin ino=%lu)", (unsigned long)g_origin_ino);
}

/* Native method for the agent Application:
 *   static native void init(String originApkPath);  -> mhook_init
 * We register it via JNI_OnLoad so Java can call:
 *   System.loadLibrary("mhook"); Mhook.init(originPath);
 */
JNIEXPORT void JNICALL
Java_dev_mhook_sigbypass_Mhook_init(JNIEnv *env, jclass clazz, jstring origin) {
    const char *cstr = origin == NULL ? NULL : (*env)->GetStringUTFChars(env, origin, NULL);
    mhook_init(cstr);
    if (origin != NULL && cstr != NULL) {
        (*env)->ReleaseStringUTFChars(env, origin, cstr);
    }
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

/*
 * Export a trivial C symbol so the loader can confirm linkage, and so the
 * constructor attribute path also works if we later drop the JNI call:
 */
__attribute__((constructor)) static void mhook_ctor(void) {
    /* The constructor runs too early to safely dlopen hooks (linker not fully
     * ready); we only log.  Actual hook registration happens in mhook_init()
     * called from the agent Application's attachBaseContext. */
    LOGI("mhook_sigbypass loaded (constructor)");
}
