package org.nvforever.android;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Experimental support for loading custom Adreno/Turnip drivers via libadrenotools. */
public final class AdrenoDriver {
    private static final String TAG = "NVFAdrenoDriver";
    private static final String DIR_NAME = "custom_driver";
    private static boolean attempted = false;
    private static boolean hookOk = false;
    private static String lastError = "";

    static {
        try {
            System.loadLibrary("adrenotools");
            System.loadLibrary("adreno_jni");
            Log.i(TAG, "libadrenotools loaded");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "libadrenotools not present: " + e.getMessage());
        }
    }

    public static File driverDir(Context context) {
        return new File(context.getFilesDir(), DIR_NAME);
    }

    public static boolean isInstalled(Context context) {
        File dir = driverDir(context);
        if (!dir.isDirectory()) return false;
        File[] files = dir.listFiles();
        if (files == null) return false;
        boolean hasSo = false;
        for (File f : files) {
            String n = f.getName().toLowerCase();
            if (n.endsWith(".so")) hasSo = true;
        }
        return hasSo;
    }

    public static String status(Context context) {
        if (!isInstalled(context)) return "System Vulkan driver (no custom driver installed)";
        String name = readMetaName(context);
        if (hookOk) return "Custom driver active: " + name;
        if (!lastError.isEmpty()) return "Custom driver present (" + name + ") but hook failed: " + lastError;
        return "Custom driver installed: " + name + " (hook not yet attempted)";
    }

    private static String readMetaName(Context context) {
        File meta = new File(driverDir(context), "meta.json");
        try (FileInputStream in = new FileInputStream(meta)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int read;
            while ((read = in.read(tmp)) > 0) bos.write(tmp, 0, read);
            byte[] buf = bos.toByteArray();
            JSONObject o = new JSONObject(new String(buf, StandardCharsets.UTF_8));
            String n = o.optString("name", "");
            if (n.isEmpty()) n = o.optString("driverName", "Turnip");
            String v = o.optString("version", "");
            return v.isEmpty() ? n : n + " " + v;
        } catch (Exception e) {
            return "Turnip";
        }
    }

    /** Call as early as possible in GameActivity.onCreate, before super.onCreate. */
    public static void tryLoadCustomDriver(Context context) {
        if (attempted) return;
        attempted = true;
        if (!isInstalled(context)) {
            Log.i(TAG, "No custom driver installed. Using system Vulkan driver.");
            return;
        }
        File dir = driverDir(context);
        String so = new File(dir, "libvulkan_freedreno.so").exists()
                ? "libvulkan_freedreno.so" : "libvulkan.so";
        try {
            // adrenotools_open_libvulkan(nativeLibraryDir, tmpDir, hookDir, driverName, customDriverDir, hookApp)
            boolean ok = nativeOpenLibvulkan(
                context.getApplicationInfo().nativeLibraryDir,
                context.getCacheDir().getAbsolutePath(),
                dir.getAbsolutePath(),
                so,
                dir.getAbsolutePath(),
                true
            );
            hookOk = ok;
            long handle = nativeGetVulkanHandle();
            Log.i(TAG, "Vulkan handle: " + handle);
            lastError = ok ? "" : "adrenotools_open_libvulkan returned false";
            Log.i(TAG, ok ? "Custom driver hook succeeded" : "Custom driver hook failed");
        } catch (UnsatisfiedLinkError e) {
            hookOk = false;
            lastError = "JNI method missing";
            Log.w(TAG, "adrenotools JNI not available: " + e.getMessage());
        } catch (Throwable t) {
            hookOk = false;
            lastError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            Log.e(TAG, "Driver hook failed", t);
        }
    }

    private static native long nativeGetVulkanHandle();
    private static native boolean nativeOpenLibvulkan(
        String nativeLibDir, String tmpDir, String hookDir,
        String driverName, String customDriverDir, boolean hookApp);

    public static boolean clear(Context context) {
        File dir = driverDir(context);
        if (!dir.exists()) return true;
        return deleteRecursive(dir);
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        return f.delete();
    }

    public static boolean importZip(Context context, android.net.Uri zip) {
        if (zip == null) return false;
        File dest = driverDir(context);
        if (dest.exists()) deleteRecursive(dest);
        dest.mkdirs();
        try (java.io.InputStream raw = context.getContentResolver().openInputStream(zip);
             java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(raw)) {
            if (raw == null) return false;
            java.util.zip.ZipEntry entry;
            boolean any = false;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace("\\", "/");
                if (name.contains("..")) continue;
                // Keep only the last path component for simplicity, or preserve structure
                File out = new File(dest, new File(name).getName());
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                }
                any = true;
                zis.closeEntry();
            }
            // Accept the import if we extracted anything; isInstalled is stricter
            if (!any) return false;
            // Write a minimal meta.json if the ZIP did not include one
            File meta = new File(dest, "meta.json");
            if (!meta.exists()) {
                try (java.io.FileWriter w = new java.io.FileWriter(meta)) {
                    w.write("{\"name\":\"Imported Turnip\",\"version\":\"unknown\"}");
                }
            }
            return true;
        } catch (Exception e) {
            android.util.Log.e(TAG, "importZip failed", e);
            return false;
        }
    }
}
