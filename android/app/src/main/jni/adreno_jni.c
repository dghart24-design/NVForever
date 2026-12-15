#include <jni.h>
#include <dlfcn.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <android/log.h>
#include <adrenotools/driver.h>   /* ADRENOTOOLS_DRIVER_* flag values come from the header, never guessed */

#define LOG_TAG "NVFAdrenoJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* The libvulkan loaded in libadrenotools' namespace with the custom driver behind it. Never
 * closed: the engine's Vulkan instance keeps using it for the life of the process. */
static void *g_custom_vulkan = NULL;

typedef void *(*open_libvulkan_fn)(int, int, const char *, const char *, const char *,
                                   const char *, const char *, void **);

/* Opens the custom driver. On success its loader's vkGetInstanceProcAddr is exported to the
 * engine as env NVF_VK_GIPA (hex address); the engine makes its Vulkan instance from it
 * (RawVulkanInitSettings::set_vulkan_get_instance_proc_addr). On any failure the variable is
 * left unset and the engine uses the system driver. */
JNIEXPORT jboolean JNICALL
Java_org_nvforever_android_AdrenoDriver_nativeOpenLibvulkan(
    JNIEnv *env, jclass clazz,
    jstring nativeLibDir, jstring tmpDir, jstring hookDir,
    jstring driverName, jstring customDriverDir, jboolean gpuMapping)
{
    (void)clazz; (void)hookDir;
    int flags = ADRENOTOOLS_DRIVER_CUSTOM;
#ifndef NVF_NO_GPU_MAPPING
    /* Optional, user-controlled: also load libgsl_alloc_hook.so so the driver can import host memory. */
    if (gpuMapping) flags |= ADRENOTOOLS_DRIVER_GPU_MAPPING_IMPL;
#else
    (void)gpuMapping;
#endif
    unsetenv("NVF_VK_GIPA");
    const char *nativeLib = (*env)->GetStringUTFChars(env, nativeLibDir, NULL);
    const char *tmp = (*env)->GetStringUTFChars(env, tmpDir, NULL);
    const char *drvName = (*env)->GetStringUTFChars(env, driverName, NULL);
    const char *customDir = (*env)->GetStringUTFChars(env, customDriverDir, NULL);
    jboolean ok = JNI_FALSE;

    void *lib = dlopen("libadrenotools.so", RTLD_NOW | RTLD_GLOBAL);
    if (!lib) {
        LOGE("dlopen libadrenotools.so failed: %s", dlerror());
    } else {
        open_libvulkan_fn open_fn = (open_libvulkan_fn)dlsym(lib, "adrenotools_open_libvulkan");
        if (!open_fn) {
            LOGE("dlsym adrenotools_open_libvulkan failed: %s", dlerror());
        } else {
            void *handle = open_fn(RTLD_NOW, flags, tmp, nativeLib,
                                   customDir, drvName, NULL, NULL);
            LOGI("adrenotools_open_libvulkan returned %p", handle);
            if (handle) {
                void *gipa = dlsym(handle, "vkGetInstanceProcAddr");
                if (gipa) {
                    char hex[32];
                    snprintf(hex, sizeof(hex), "%llx", (unsigned long long)(uintptr_t)gipa);
                    setenv("NVF_VK_GIPA", hex, 1);
                    g_custom_vulkan = handle;
                    ok = JNI_TRUE;
                } else {
                    LOGE("custom libvulkan has no vkGetInstanceProcAddr: %s", dlerror());
                }
            }
        }
        /* libadrenotools.so stays loaded: the handle above depends on it. */
    }
    (*env)->ReleaseStringUTFChars(env, nativeLibDir, nativeLib);
    (*env)->ReleaseStringUTFChars(env, tmpDir, tmp);
    (*env)->ReleaseStringUTFChars(env, driverName, drvName);
    (*env)->ReleaseStringUTFChars(env, customDriverDir, customDir);
    return ok;
}

JNIEXPORT jlong JNICALL
Java_org_nvforever_android_AdrenoDriver_nativeGetVulkanHandle(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jlong)(uintptr_t)g_custom_vulkan;
}
