package org.nvforever.android;

import android.content.Context;
import android.util.Log;
import java.io.File;

/** Minimal experimental support for loading custom Adreno/Turnip drivers via libadrenotools.
 * This is a skeleton. Full hooking requires the native library to be loaded very early.
 */
public final class AdrenoDriver {
    private static final String TAG = "NVFAdrenoDriver";
    private static boolean attempted = false;

    static {
        try {
            System.loadLibrary("adrenotools");
            Log.i(TAG, "libadrenotools loaded");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "libadrenotools not present in this build: " + e.getMessage());
        }
    }

    /** Call this as early as possible in GameActivity.onCreate, before super.onCreate. */
    public static void tryLoadCustomDriver(Context context) {
        if (attempted) return;
        attempted = true;
        File drivers = new File(context.getFilesDir(), "custom_driver");
        if (!drivers.isDirectory()) {
            Log.i(TAG, "No custom_driver directory found at " + drivers.getAbsolutePath() + ". Using system Vulkan driver.");
            return;
        }
        File meta = new File(drivers, "meta.json");
        if (!meta.exists()) {
            Log.w(TAG, "custom_driver directory exists but no meta.json. Skipping.");
            return;
        }
        Log.i(TAG, "Custom driver directory found. Attempting to activate via native hook (if available).");
        // Native call would go here once the JNI wrapper is linked.
        // For this minimal build the presence of the directory is logged.
    }
}
