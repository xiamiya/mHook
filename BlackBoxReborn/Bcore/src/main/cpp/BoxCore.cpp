



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <jni.h>
#include <unistd.h>
#include <fcntl.h>
#include <cstring>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
#include "Utils/HexDump.h"
#include "hidden_api.h"

struct {
    JavaVM *vm;
    jclass NativeCoreClass;
    jmethodID getCallingUidId;
    jmethodID redirectPathString;
    jmethodID redirectPathFile;
    jmethodID loadEmptyDex;
    jmethodID loadEmptyDexL;
    int api_level;
} VMEnv;


JNIEnv *getEnv() {
    JNIEnv *env;
    VMEnv.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

JNIEnv *ensureEnvCreated() {
    JNIEnv *env = getEnv();
    if (env == NULL) {
        VMEnv.vm->AttachCurrentThread(&env, NULL);
    }
    return env;
}

int BoxCore::getCallingUid(JNIEnv *env, int orig) {
    env = ensureEnvCreated();
    return env->CallStaticIntMethod(VMEnv.NativeCoreClass, VMEnv.getCallingUidId, orig);
}

jstring BoxCore::redirectPathString(JNIEnv *env, jstring path) {
    env = ensureEnvCreated();
    return (jstring) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathString, path);
}

jobject BoxCore::redirectPathFile(JNIEnv *env, jobject path) {
    env = ensureEnvCreated();
    return env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathFile, path);
}

jlongArray BoxCore::loadEmptyDex(JNIEnv *env) {
    env = ensureEnvCreated();
    return (jlongArray) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.loadEmptyDex);
}

int BoxCore::getApiLevel() {
    return VMEnv.api_level;
}

JavaVM *BoxCore::getJavaVM() {
    return VMEnv.vm;
}

void nativeHook(JNIEnv *env) {
    BaseHook::init(env);
    UnixFileSystemHook::init(env);
    FileSystemHook::init();
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
}

void init(JNIEnv *env, jobject clazz, jint api_level) {
    ALOGD("NativeCore init.");
    VMEnv.api_level = api_level;
    VMEnv.NativeCoreClass = (jclass) env->NewGlobalRef(env->FindClass(VMCORE_CLASS));
    VMEnv.getCallingUidId = env->GetStaticMethodID(VMEnv.NativeCoreClass, "getCallingUid", "(I)I");
    VMEnv.redirectPathString = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                      "(Ljava/lang/String;)Ljava/lang/String;");
    VMEnv.redirectPathFile = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                    "(Ljava/io/File;)Ljava/io/File;");
    VMEnv.loadEmptyDex = env->GetStaticMethodID(VMEnv.NativeCoreClass, "loadEmptyDex",
                                                "()[J");

    JniHook::InitJniHook(env, api_level);
}

void addIORule(JNIEnv *env, jclass clazz, jstring target_path,
               jstring relocate_path) {
    ALOGD("set addIORule");
    IO::addRule(env->GetStringUTFChars(target_path, JNI_FALSE),
                env->GetStringUTFChars(relocate_path, JNI_FALSE));
}

void enableIO(JNIEnv *env, jclass clazz) {
    ALOGD("set enableIO");
    IO::init(env);
    nativeHook(env);
}

bool disableHiddenApi(JNIEnv *env, jclass clazz) {
    ALOGD("set disableHiddenApi");
    if(!disable_hidden_api(env)){
        ALOGD("set disableHiddenApi Fail!!!");
        return false;
    }
    return true;
}

bool disableResourceLoading(JNIEnv *env, jclass clazz) {
    ALOGD("set disableResourceLoading");
    if(!disable_resource_loading()){
        ALOGD("set disableResourceLoading Fail!!!");
        return false;
    }
    return true;
}

// ART Offset Verifier — returns the raw ArtMethod* for a java.lang.reflect.Method.
//
// NOTE: FromReflectedMethod() returns an ENCODED jmethodID in modern ART (API 31+),
// not a raw ArtMethod* pointer. The real pointer is stored in the `artMethod` long
// field of java.lang.reflect.Executable. This is the same approach used by LSPosed,
// SandHook, and every serious ART hooking framework.
static jlong getArtMethodPtr(JNIEnv *env, jclass, jobject method) {
    if (method == nullptr) return 0;

    // Try java.lang.reflect.Executable.artMethod (API 26+)
    jclass executableClass = env->FindClass("java/lang/reflect/Executable");
    if (!executableClass) { env->ExceptionClear(); }

    // Fallback: java.lang.reflect.AbstractMethod (API < 26)
    if (!executableClass) {
        executableClass = env->FindClass("java/lang/reflect/AbstractMethod");
        if (!executableClass) { env->ExceptionClear(); return 0; }
    }

    jfieldID artMethodField = env->GetFieldID(executableClass, "artMethod", "J");
    if (!artMethodField) {
        env->ExceptionClear();
        ALOGE("getArtMethodPtr: artMethod field not found");
        return 0;
    }

    return env->GetLongField(method, artMethodField);
}

// ART Offset Verifier — reads 4 raw bytes from a native address.
// Used to scan ArtMethod fields and locate access_flags / dex_code_item_offset.
// Only called with pointers obtained from getArtMethodPtr — not arbitrary memory.
static jint readNativeInt(JNIEnv *env, jclass, jlong address) {
    if (address == 0) return 0;
    return *reinterpret_cast<jint *>(address);
}

// Thread name disguise: write /proc/self/task/<tid>/comm to rename any thread in this process (comm max 15 chars)
static void setThreadName(JNIEnv *env, jclass, jint tid, jstring name) {
    const char *n = name ? env->GetStringUTFChars(name, NULL) : NULL;
    if (n == NULL) return;
    char buf[16];
    strncpy(buf, n, 15);
    buf[15] = '\0';
    env->ReleaseStringUTFChars(name, n);
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/task/%d/comm", (int) tid);
    int fd = open(path, O_WRONLY);
    if (fd >= 0) {
        write(fd, buf, strlen(buf));
        close(fd);
    }
}

static JNINativeMethod gMethods[] = {
        {"disableHiddenApi",    "()Z",                               (void *) disableHiddenApi},
        {"disableResourceLoading", "()Z",                            (void *) disableResourceLoading},
        {"hideXposed",          "()V",                               (void *) hideXposed},
        {"addIORule",           "(Ljava/lang/String;Ljava/lang/String;)V", (void *) addIORule},
        {"enableIO",            "()V",                               (void *) enableIO},
        {"init",                "(I)V",                              (void *) init},
        {"getArtMethodPtr",     "(Ljava/lang/reflect/Method;)J",     (void *) getArtMethodPtr},
        {"readNativeInt",       "(J)I",                              (void *) readNativeInt},
        {"setThreadName",       "(ILjava/lang/String;)V",            (void *) setThreadName},
};

int registerNativeMethods(JNIEnv *env, const char *className,
                          JNINativeMethod *gMethods, int numMethods) {
    jclass clazz;
    clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }
    if (env->RegisterNatives(clazz, gMethods, numMethods) < 0) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

int registerNatives(JNIEnv *env) {
    if (!registerNativeMethods(env, VMCORE_CLASS, gMethods,
                               sizeof(gMethods) / sizeof(gMethods[0])))
        return JNI_FALSE;
    return JNI_TRUE;
}

void registerMethod(JNIEnv *jenv) {
    registerNatives(jenv);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    VMEnv.vm = vm;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_EVERSION;
    }
    registerMethod(env);
    return JNI_VERSION_1_6;
}