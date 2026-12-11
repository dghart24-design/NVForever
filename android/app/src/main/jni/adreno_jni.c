#include <jni.h>
#include <dlfcn.h>
#include <stdbool.h>
#include <android/log.h>

#define LOG_TAG "NVFAdrenoJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Match the signature from libadrenotools
typedef void *(*adrenotools_open_libvulkan_fn)(int, int, const char *, const char *, const char *, const char *, const char *, void **);

JNIEXPORT jboolean JNICALL
Java_org_nvforever_android_AdrenoDriver_nativeOpenLibvulkan(
    JNIEnv *env, jclass clazz,
    jstring nativeLibDir, jstring tmpDir, jstring hookDir,
    jstring driverName, jstring customDriverDir, jboolean hookApp)
{
    (void)clazz; (void)hookApp;
    const char *nativeLib = (*env)->GetStringUTFChars(env, nativeLibDir, NULL);
    const char *tmp = (*env)->GetStringUTFChars(env, tmpDir, NULL);
    const char *hook = (*env)->GetStringUTFChars(env, hookDir, NULL);
    const char *drvName = (*env)->GetStringUTFChars(env, driverName, NULL);
    const char *customDir = (*env)->GetStringUTFChars(env, customDriverDir, NULL);

    // Load adrenotools from the same directory the app loaded it
    void *handle = dlopen("libadrenotools.so", RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        LOGE("dlopen libadrenotools.so failed: %s", dlerror());
        (*env)->ReleaseStringUTFChars(env, nativeLibDir, nativeLib);
        (*env)->ReleaseStringUTFChars(env, tmpDir, tmp);
        (*env)->ReleaseStringUTFChars(env, hookDir, hook);
        (*env)->ReleaseStringUTFChars(env, driverName, drvName);
        (*env)->ReleaseStringUTFChars(env, customDriverDir, customDir);
        return JNI_FALSE;
    }
    adrenotools_open_libvulkan_fn open_fn = (adrenotools_open_libvulkan_fn)dlsym(handle, "adrenotools_open_libvulkan");
    if (!open_fn) {
        LOGE("dlsym adrenotools_open_libvulkan failed");
        dlclose(handle);
        (*env)->ReleaseStringUTFChars(env, nativeLibDir, nativeLib);
        (*env)->ReleaseStringUTFChars(env, tmpDir, tmp);
        (*env)->ReleaseStringUTFChars(env, hookDir, hook);
        (*env)->ReleaseStringUTFChars(env, driverName, drvName);
        (*env)->ReleaseStringUTFChars(env, customDriverDir, customDir);
        return JNI_FALSE;
    }

    // ADRENOTOOLS_DRIVER_CUSTOM = 1 << 0 (typical)
    int flags = 1;
    void *result = open_fn(RTLD_NOW, flags, tmp, nativeLib, customDir, drvName, NULL, NULL);
    LOGI("adrenotools_open_libvulkan returned %p", result);

    (*env)->ReleaseStringUTFChars(env, nativeLibDir, nativeLib);
    (*env)->ReleaseStringUTFChars(env, tmpDir, tmp);
    (*env)->ReleaseStringUTFChars(env, hookDir, hook);
    (*env)->ReleaseStringUTFChars(env, driverName, drvName);
    (*env)->ReleaseStringUTFChars(env, customDriverDir, customDir);
    dlclose(handle);
    return result != NULL ? JNI_TRUE : JNI_FALSE;
}
