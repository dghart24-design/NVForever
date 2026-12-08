package org.nvforever.android;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Experimental support for loading custom Adreno/Turnip drivers via libadrenotools.
 * Drivers are stored in app-private storage under files/custom_driver/.
 */
public final class AdrenoDriver {
    private static final String TAG = "NVFAdrenoDriver";
    private static final String DIR_NAME = "custom_driver";
    private static boolean attempted = false;

    static {
        try {
            System.loadLibrary("adrenotools");
            Log.i(TAG, "libadrenotools loaded");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "libadrenotools not present in this build: " + e.getMessage());
        }
    }

    public static File driverDir(Context context) {
        return new File(context.getFilesDir(), DIR_NAME);
    }

    public static boolean isInstalled(Context context) {
        File dir = driverDir(context);
        return dir.isDirectory() && new File(dir, "meta.json").exists();
    }

    public static String status(Context context) {
        if (!isInstalled(context)) return "System Vulkan driver (no custom driver installed)";
        File meta = new File(driverDir(context), "meta.json");
        try {
            // Simple read of name if present; full parse optional.
            return "Custom driver installed (" + meta.length() + " byte meta.json)";
        } catch (Exception e) {
            return "Custom driver directory present";
        }
    }

    /** Call this as early as possible in GameActivity.onCreate, before super.onCreate. */
    public static void tryLoadCustomDriver(Context context) {
        if (attempted) return;
        attempted = true;
        if (!isInstalled(context)) {
            Log.i(TAG, "No custom driver installed. Using system Vulkan driver.");
            return;
        }
        Log.i(TAG, "Custom driver found at " + driverDir(context).getAbsolutePath() + ". Hook activation pending full JNI integration.");
        // TODO: call adrenotools_open_libvulkan via JNI once wrapper is ready.
    }

    /** Import an AdrenoTools-compatible ZIP (must contain meta.json + driver .so). */
    public static boolean importZip(Context context, Uri zipUri) {
        File dest = driverDir(context);
        if (dest.exists() && !deleteRecursive(dest)) return false;
        if (!dest.mkdirs()) return false;
        try (InputStream in = context.getContentResolver().openInputStream(zipUri);
             ZipInputStream zis = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                File out = new File(dest, new File(entry.getName()).getName()); // flatten for simplicity
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[8192];
                    int len;
                    while ((len = zis.read(buf)) > 0) fos.write(buf, 0, len);
                }
                zis.closeEntry();
            }
            return new File(dest, "meta.json").exists();
        } catch (IOException e) {
            Log.e(TAG, "Failed to import driver ZIP", e);
            deleteRecursive(dest);
            return false;
        }
    }

    public static boolean clear(Context context) {
        return deleteRecursive(driverDir(context));
    }

    private static boolean deleteRecursive(File file) {
        if (file == null || !file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File c : children) deleteRecursive(c);
        }
        return file.delete();
    }
}
