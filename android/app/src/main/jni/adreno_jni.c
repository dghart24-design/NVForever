#include <jni.h>
#include <dlfcn.h>
#include <stdbool.h>
#include <android/log.h>
#include <stdio.h>
#include <string.h>
#include <stdint.h>

#define LOG_TAG "NVFAdrenoJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static void *g_custom_vulkan = NULL;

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

    void *handle = dlopen("libadrenotools.so", RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        LOGE("dlopen libadrenotools.so failed: %s", dlerror());
        goto cleanup;
    }
    adrenotools_open_libvulkan_fn open_fn = (adrenotools_open_libvulkan_fn)dlsym(handle, "adrenotools_open_libvulkan");
    if (!open_fn) {
        LOGE("dlsym adrenotools_open_libvulkan failed");
        dlclose(handle);
        goto cleanup;
    }

    int flags = 1;
    void *result = open_fn(RTLD_NOW, flags, tmp, nativeLib, customDir, drvName, NULL, NULL);
    LOGI("adrenotools_open_libvulkan returned %p", result);
    g_custom_vulkan = result;

    // Write the path the renderer can load
    char path[1024];
    snprintf(path, sizeof(path), "%s/%s", customDir, drvName);
    FILE *f = fopen("/data/data/org.nvforever.android/files/custom_driver/vulkan_path.txt", "w");
    if (f) {
        fprintf(f, "%s\n", path);
        fclose(f);
    }

    dlclose(handle);
    (*env)->ReleaseStringUTFChars(env, nativeLibDir, nativeLib);
    (*env)->ReleaseStringUTFChars(env, tmpDir, tmp);
    (*env)->ReleaseStringUTFChars(env, hookDir, hook);
    (*env)->ReleaseStringUTFChars(env, driverName, drvName);
    (*env)->ReleaseStringUTFChars(env, customDriverDir, customDir);
    return result != NULL ? JNI_TRUE : JNI_FALSE;

cleanup:
    (*env)->ReleaseStringUTFChars(env, nativeLibDir, nativeLib);
    (*env)->ReleaseStringUTFChars(env, tmpDir, tmp);
    (*env)->ReleaseStringUTFChars(env, hookDir, hook);
    (*env)->ReleaseStringUTFChars(env, driverName, drvName);
    (*env)->ReleaseStringUTFChars(env, customDriverDir, customDir);
    return JNI_FALSE;
}

// Expose the path for the launcher / engine to pick up
JNIEXPORT jstring JNICALL
Java_org_nvforever_android_AdrenoDriver_nativeGetVulkanPath(JNIEnv *env, jclass clazz) {
    (void)clazz;
    FILE *f = fopen("/data/data/org.nvforever.android/files/custom_driver/vulkan_path.txt", "r");
    if (!f) return NULL;
    char buf[1024] = {0};
    if (fgets(buf, sizeof(buf), f)) {
        fclose(f);
        // strip newline
        size_t n = strlen(buf);
        if (n && buf[n-1] == '\n') buf[n-1] = 0;
        return (*env)->NewStringUTF(env, buf);
    }
    fclose(f);
    return NULL;
}

JNIEXPORT jlong JNICALL
Java_org_nvforever_android_AdrenoDriver_nativeGetVulkanHandle(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jlong)(uintptr_t)g_custom_vulkan;
}
