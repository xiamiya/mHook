#include <jni.h>
#include <android/log.h>
#include <sys/prctl.h>
#include <pthread.h>
#include <unistd.h>
#define ZL(...) __android_log_print(ANDROID_LOG_ERROR, "zfart", __VA_ARGS__)
#include <string>

#include "zygisk.hpp"
#include "payload_dex.h"
#include "targets.h"

using zygisk::Api;
using zygisk::AppSpecializeArgs;

// 壳会在初始化过程中把 dumpable 关回去，这里持续打回来，外部 memdump 才能读
static void *dumpable_keeper(void *) {
    for (int i = 0; i < 600; i++) {          // 约 3 分钟
        prctl(PR_SET_DUMPABLE, 1, 0, 0, 0);
        usleep(200 * 1000);
    }
    return nullptr;
}

static bool is_target(const std::string &pkg) {
    for (size_t i = 0; i < sizeof(kTargets) / sizeof(kTargets[0]); ++i) {
        std::string t = kTargets[i];
        if (pkg == t) return true;
        // 子进程形如 com.pkg:core / com.pkg:pushcore
        if (pkg.size() > t.size() && pkg.compare(0, t.size(), t) == 0 &&
            pkg[t.size()] == ':') {
            return true;
        }
    }
    return false;
}

class FartZygisk : public zygisk::ModuleBase {
public:
    void onLoad(Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(AppSpecializeArgs *args) override {
        pkg_.clear();
        if (args && args->nice_name) {
            const char *s = env_->GetStringUTFChars(args->nice_name, nullptr);
            if (s) {
                pkg_ = s;
                env_->ReleaseStringUTFChars(args->nice_name, s);
            }
        }
    }

    // 注意：这里不再起 pthread。全部放在 postAppSpecialize 的合法 Java 线程上做，
    // 否则 ART 会报 "Thread not suspended" 直接崩。
    void postAppSpecialize(const AppSpecializeArgs *) override {
        ZL("postAppSpecialize pkg=%s", pkg_.c_str());
        // 壳会把进程设为 dumpable=0（反内存 dump），我们在进程内改回来
        int r1 = prctl(PR_SET_DUMPABLE, 1, 0, 0, 0);
        ZL("prctl(PR_SET_DUMPABLE,1) = %d", r1);
        pthread_t kt;
        if (pthread_create(&kt, nullptr, dumpable_keeper, nullptr) == 0) pthread_detach(kt);
        if (pkg_.empty() || !is_target(pkg_)) return;
        JNIEnv *env = env_;

        // 用系统 ClassLoader 作父，只为了加载我们自己的 Boot
        jclass cClassLoader = env->FindClass("java/lang/ClassLoader");
        jmethodID mGetSys = env->GetStaticMethodID(cClassLoader, "getSystemClassLoader",
                                                   "()Ljava/lang/ClassLoader;");
        jobject sysCL = env->CallStaticObjectMethod(cClassLoader, mGetSys);
        ZL("A sysCL=%p exc=%d", sysCL, env->ExceptionCheck());

        jobject buf = env->NewDirectByteBuffer((void *) kPayloadDex, (jlong) kPayloadDexLen);
        jclass cIMDCL = env->FindClass("dalvik/system/InMemoryDexClassLoader");
        jmethodID ctor = env->GetMethodID(cIMDCL, "<init>",
                                          "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
        jobject loader = env->NewObject(cIMDCL, ctor, buf, sysCL);
        ZL("B loader=%p exc=%d", loader, env->ExceptionCheck());
        if (!loader || env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }

        jmethodID mLoadClass = env->GetMethodID(cClassLoader, "loadClass",
                                                "(Ljava/lang/String;)Ljava/lang/Class;");
        jstring jName = env->NewStringUTF("cn.mhook.zfart.Boot");
        jobject cBoot = env->CallObjectMethod(loader, mLoadClass, jName);
        ZL("C boot=%p exc=%d", cBoot, env->ExceptionCheck());
        if (!cBoot || env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }

        // Boot.start(String pkg)：内部自己起 Java 线程、自己等待、自己干活
        jmethodID mStart = env->GetStaticMethodID((jclass) cBoot, "start",
                                                  "(Ljava/lang/String;)V");
        ZL("D mStart=%p", mStart);
        if (mStart) {
            jstring jPkg = env->NewStringUTF(pkg_.c_str());
            env->CallStaticVoidMethod((jclass) cBoot, mStart, jPkg);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }

private:
    Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    std::string pkg_;
};

REGISTER_ZYGISK_MODULE(FartZygisk)
