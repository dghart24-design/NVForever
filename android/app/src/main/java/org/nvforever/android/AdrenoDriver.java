package org.nvforever.android;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Experimental support for loading custom Adreno/Turnip drivers via libadrenotools. */
public final class AdrenoDriver {
    private static final String TAG = "NVFAdrenoDriver";
    private static final String DIR_NAME = "custom_driver";
    private static final long MAX_ZIP_BYTES = 200L << 20;
    private static boolean attempted = false;
    private static boolean nativeLoaded = false;

    static {
        try {
            System.loadLibrary("adrenotools");
            System.loadLibrary("adreno_jni");
            nativeLoaded = true;
            Log.i(TAG, "libadrenotools loaded");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "libadrenotools not present: " + e.getMessage());
        }
    }

    public static File driverDir(Context context) { return new File(context.getFilesDir(), DIR_NAME); }

    /** The game process writes these; the launcher process reads them (static fields are per process). */
    private static File statusFile(Context c) { return new File(c.getFilesDir(), "custom_driver_status.txt"); }
    private static File turboFlag(Context c) { return new File(c.getFilesDir(), "gpu_turbo"); }
    private static boolean turboApplied;
    /** Present while the GPU may still be held at top clocks, so any later process can hand them back. */
    private static File turboActive(Context c) { return new File(c.getFilesDir(), "gpu_turbo_active"); }

    /** Hold the Adreno GPU at its top clocks while the game runs (heat and battery cost; thermal limits still apply). */
    public static boolean turbo(Context c) { return turboFlag(c).exists(); }

    public static void setTurbo(Context c, boolean on) {
        try { if (on) turboFlag(c).createNewFile(); else turboFlag(c).delete(); }
        catch (IOException ignored) { /* the option simply stays as it was */ }
    }

    /** Only Qualcomm Adreno devices have the kernel interface this uses. */
    public static boolean supportsTurbo() { return isAdreno(); }

    private static void applyTurbo(Context c) {
        if (!turbo(c) || !isAdreno() || !nativeLoaded) return;
        try {
            turboApplied = nativeSetTurbo(true);
            if (turboApplied) turboActive(c).createNewFile();
        }
        catch (Throwable t) { Log.w(TAG, "GPU turbo unavailable", t); }
    }

    private static File attemptMarker(Context c) { return new File(c.getFilesDir(), "custom_driver_attempt"); }
    /** Written when the engine reports an error itself (a lost GPU device), then ends its own process. */
    private static File faultMarker(Context c) { return new File(c.getFilesDir(), "custom_driver_fault"); }
    private static File disabledDir(Context c) { return new File(c.getFilesDir(), DIR_NAME + ".disabled"); }
    private static File crashCount(Context c) { return new File(c.getFilesDir(), "custom_driver_crashes"); }

    private static void writeStatus(Context c, String text) {
        try (FileOutputStream out = new FileOutputStream(statusFile(c))) { out.write(text.getBytes(StandardCharsets.UTF_8)); }
        catch (IOException ignored) { /* status is informational */ }
    }

    private static String readStatus(Context c) {
        try (FileInputStream in = new FileInputStream(statusFile(c))) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] t = new byte[1024]; int n;
            while ((n = in.read(t)) > 0) b.write(t, 0, n);
            return b.toString("UTF-8").trim();
        } catch (IOException e) { return ""; }
    }

    public static boolean isInstalled(Context context) { return driverLibrary(driverDir(context)) != null; }

    /** The driver's library file: meta.json's libraryName when it names a real .so, else the usual names. */
    private static String driverLibrary(File dir) {
        if (!dir.isDirectory()) return null;
        String named = metaString(dir, "libraryName");
        if (named != null && named.endsWith(".so") && !named.contains("/") && new File(dir, named).isFile()) return named;
        for (String n : new String[]{"libvulkan_freedreno.so", "libvulkan.so"}) if (new File(dir, n).isFile()) return n;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            String n = f.getName();
            if (n.startsWith("libvulkan") && n.endsWith(".so") && f.isFile()) return n;
        }
        return null;
    }

    private static String metaString(File dir, String key) {
        try (FileInputStream in = new FileInputStream(new File(dir, "meta.json"))) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] t = new byte[4096]; int n;
            while ((n = in.read(t)) > 0) b.write(t, 0, n);
            String v = new JSONObject(new String(b.toByteArray(), StandardCharsets.UTF_8)).optString(key, "");
            return v.isEmpty() ? null : v;
        } catch (Exception e) { return null; }
    }

    private static String displayName(File dir) {
        String n = metaString(dir, "name");
        if (n == null) n = metaString(dir, "driverName");
        if (n == null) n = "Turnip";
        String v = metaString(dir, "driverVersion");
        if (v == null) v = metaString(dir, "version");
        return v == null ? n : n + " " + v;
    }

    private static boolean isAdreno() {
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MANUFACTURER != null && Build.SOC_MANUFACTURER.equalsIgnoreCase("Qualcomm")) return true;
        return "qcom".equalsIgnoreCase(Build.HARDWARE);
    }

    public static String status(Context context) {
        if (isDisabled(context)) return displayName(disabledDir(context)) + ": turned off after "
            + DriverCrashPolicy.LIMIT + " crashes in a row. The game uses the system driver.";
        if (!isInstalled(context)) return "System Vulkan driver (no custom driver installed)";
        String name = displayName(driverDir(context));
        if (!isAdreno()) return "Custom driver installed (" + name + ") but this device does not look like Qualcomm Adreno, so it is not used";
        String s = readStatus(context);
        if (s.isEmpty()) return "Custom driver installed: " + name + " (not used yet; start the game once)";
        return name + ": " + s;
    }

    /** Call as early as possible in GameActivity.onCreate, before super.onCreate. */
    public static void tryLoadCustomDriver(Context context) {
        if (attempted) return;
        attempted = true;
        applyTurbo(context);
        File dir = driverDir(context);
        String so = driverLibrary(dir);
        if (so == null) { Log.i(TAG, "No custom driver installed. Using system Vulkan driver."); return; }
        if (!isAdreno()) { writeStatus(context, "skipped: not an Adreno GPU"); return; }
        if (attemptMarker(context).exists()) {
            // The last launch did not report a clean end. Count it only if the game really failed.
            boolean blame = lastLaunchFailed(context);
            attemptMarker(context).delete();
            faultMarker(context).delete();
            int n = 0;
            if (blame) {
                try { n = Integer.parseInt(new String(java.nio.file.Files.readAllBytes(crashCount(context).toPath())).trim()); } catch (Exception ignored) {}
                n++;
                try { java.nio.file.Files.write(crashCount(context).toPath(), String.valueOf(n).getBytes()); } catch (Exception ignored) {}
            }
            if (n >= DriverCrashPolicy.LIMIT) {
                File off = disabledDir(context);
                deleteRecursive(off);
                if (dir.renameTo(off)) {
                    return; // status() reports the disabled driver
                }
            }
        }
        if (!nativeLoaded) { writeStatus(context, "unavailable: libadrenotools is not in this build"); return; }
        try {
            if (!attemptMarker(context).createNewFile()) Log.w(TAG, "could not write the attempt marker");
            boolean ok = nativeOpenLibvulkan(
                context.getApplicationInfo().nativeLibraryDir,
                context.getCacheDir().getAbsolutePath(),
                context.getApplicationInfo().nativeLibraryDir,
                so,
                dir.getAbsolutePath() + File.separator);
            if (ok) writeStatus(context, "opened (" + so + "); the game has not confirmed it yet");
            else { attemptMarker(context).delete(); writeStatus(context, "failed to load (" + so + "); using the system driver"); }
        } catch (Throwable t) {
            attemptMarker(context).delete();
            writeStatus(context, "failed: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            Log.e(TAG, "Driver hook failed", t);
        }
    }

    /** The game ended cleanly, so the driver did not crash it. */
    public static void markHealthy(Context context) {
        markHandover(context);
        restoreClocks(context);
    }

    /**
     * The game is about to be stopped and started again to load a save, which is not a crash. The GPU
     * clocks stay as they are: the next game process wants the same ones.
     */
    public static void markHandover(Context context) {
        attemptMarker(context).delete();
        faultMarker(context).delete();
        crashCount(context).delete();
    }

    /** The engine stopped with an error. It ends its own process, so the exit record alone would look harmless. */
    public static void markFault(Context context) {
        if (attemptMarker(context).exists()) {
            try { faultMarker(context).createNewFile(); }
            catch (IOException e) { Log.w(TAG, "could not record the engine error", e); }
        }
        restoreClocks(context);
    }

    /** The engine's own report of the driver it renders with, shown in Settings. */
    static void driverInUse(Context context, String report) {
        if (report == null || report.length() < 2 || report.charAt(1) != '|') return;
        String driver = report.substring(2).trim();
        if (driver.isEmpty()) driver = "unnamed driver";
        writeStatus(context, report.charAt(0) == '1'
            ? "used last launch. The game reported this driver: " + driver
            : "not used last launch. The game fell back to: " + driver);
    }

    private static boolean lastLaunchFailed(Context context) {
        boolean fault = faultMarker(context).exists();
        if (Build.VERSION.SDK_INT < 30) return DriverCrashPolicy.blamesDriver(fault, DriverCrashPolicy.NO_RECORD, 0);
        long started = attemptMarker(context).lastModified();
        String game = context.getPackageName() + ":game";
        int reason = DriverCrashPolicy.NO_RECORD, status = 0;
        try {
            android.app.ActivityManager manager = context.getSystemService(android.app.ActivityManager.class);
            // Newest first. File times may be cut to whole seconds, which only makes `started` earlier.
            for (android.app.ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(null, 0, 16)) {
                if (!game.equals(exit.getProcessName()) || exit.getTimestamp() < started) continue;
                reason = exit.getReason();
                status = exit.getStatus();
                break;
            }
        } catch (RuntimeException e) { Log.w(TAG, "no exit records", e); }
        boolean blame = DriverCrashPolicy.blamesDriver(fault, reason, status);
        Log.i(TAG, "last launch: exit reason " + reason + ", status " + status + ", engine error " + fault + ", counted " + blame);
        return blame;
    }

    /** A driver set aside after repeated crashes, still on disk. */
    public static boolean isDisabled(Context context) {
        return !isInstalled(context) && driverLibrary(disabledDir(context)) != null;
    }

    /** Puts a disabled driver back with a clean crash count, without importing its ZIP again. */
    public static boolean reenable(Context context) {
        if (!isDisabled(context)) return false;
        deleteRecursive(driverDir(context));
        if (!disabledDir(context).renameTo(driverDir(context))) return false;
        markHandover(context);
        statusFile(context).delete();
        return true;
    }

    /**
     * Hand the GPU clocks back to Android's governor. The kernel setting is device-wide, so a game that
     * crashed or was killed would leave it forced; the launcher calls this too when it comes to the front.
     */
    public static void restoreClocks(Context context) {
        if (!turboActive(context).exists() || !nativeLoaded) return;
        try { nativeSetTurbo(false); turboActive(context).delete(); }
        catch (Throwable t) { Log.w(TAG, "could not restore GPU clocks", t); }
        turboApplied = false;
    }

    private static native boolean nativeOpenLibvulkan(
        String nativeLibDir, String tmpDir, String hookDir,
        String driverName, String customDriverDir);

    private static native boolean nativeSetTurbo(boolean on);

    public static boolean clear(Context context) {
        markHandover(context);
        statusFile(context).delete();
        deleteRecursive(disabledDir(context));
        return deleteRecursive(driverDir(context));
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        return f.delete();
    }

    private static boolean isArm64Elf(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] h = new byte[20];
            if (in.read(h) < 20) return false;
            // 0x7F 'E' 'L' 'F', 64-bit, little endian, machine 0xB7 (AArch64)
            return h[0] == 0x7F && h[1] == 'E' && h[2] == 'L' && h[3] == 'F' && h[4] == 2 && h[5] == 1 && (h[18] & 0xff) == 0xB7;
        } catch (IOException e) { return false; }
    }

    /** Imports a driver ZIP into a staging folder first; the installed driver is replaced only if it checks out. */
    public static boolean importZip(Context context, android.net.Uri zip) {
        if (zip == null) return false;
        File staging = new File(context.getFilesDir(), DIR_NAME + ".new");
        deleteRecursive(staging);
        staging.mkdirs();
        long total = 0;
        try (java.io.InputStream raw = context.getContentResolver().openInputStream(zip)) {
            if (raw == null) return false;
            java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(raw);
            java.util.zip.ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String base = new File(entry.getName().replace("\\", "/")).getName();
                // Only the driver library and its meta.json are kept; paths inside the ZIP are ignored.
                if (!(base.endsWith(".so") || base.equals("meta.json"))) continue;
                File out = new File(staging, base);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = zis.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_ZIP_BYTES) throw new IOException("driver ZIP too large");
                        fos.write(buf, 0, n);
                    }
                }
            }
            String so = driverLibrary(staging);
            if (so == null || !isArm64Elf(new File(staging, so))) {
                Log.w(TAG, "importZip: no arm64 driver library in the ZIP");
                deleteRecursive(staging);
                return false;
            }
            File meta = new File(staging, "meta.json");
            if (!meta.exists()) {
                try (java.io.FileWriter w = new java.io.FileWriter(meta)) {
                    w.write("{\"name\":\"Imported Turnip\",\"libraryName\":\"" + so + "\"}");
                }
            }
            File dest = driverDir(context);
            deleteRecursive(dest);
            markHandover(context); // a fresh import starts with a clean crash count
            statusFile(context).delete();
            deleteRecursive(disabledDir(context));
            if (!staging.renameTo(dest)) { deleteRecursive(staging); return false; }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "importZip failed", e);
            deleteRecursive(staging);
            return false;
        }
    }
}
