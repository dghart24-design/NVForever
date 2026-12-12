package org.nvforever.android;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Imports a copy through the directory picker; never writes to the source tree. */
public final class LauncherActivity extends Activity {
    private MobileLauncher launcher;
    private boolean busy;
    private File pendingInstallApk;
    private static final int PICK_GAME = 1;
    private static final int REQUEST_UNKNOWN_SOURCES = 2;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        try {
            launcher = new MobileLauncher(this);
        } catch (IOException | org.json.JSONException | LinkageError e) {
            new android.app.AlertDialog.Builder(this).setTitle("NVForever launcher")
                .setMessage("Could not open the launcher: " + e.getMessage())
                .setPositiveButton("Close", (dialog, which) -> finish()).setCancelable(false).show();
        }
    }
    @Override public void onResume() {
        super.onResume();
        if (launcher == null) return;
        String error = getIntent().getStringExtra("error");
        getIntent().removeExtra("error");
        launcher.refresh(busy, runningGame(), error);
        launcher.resume();
    }
    @Override protected void onPause() {
        if (launcher != null) launcher.pause();
        super.onPause();
    }
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); setIntent(intent); }
    void pickGame() {
        if (busy || runningGame()) return;
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), PICK_GAME);
    }
    boolean runningGame() {
        android.app.ActivityManager manager = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        var processes = manager.getRunningAppProcesses();
        if (processes != null) for (var p : processes)
            if (p.uid == android.os.Process.myUid() && p.processName.equals(getPackageName() + ":game")) return true;
        return false;
    }

    void pickDriverZip() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        try { startActivityForResult(Intent.createChooser(intent, "Select AdrenoTools / Turnip ZIP"), 42); }
        catch (Exception e) { launcher.message("Could not open file picker."); }
    }

    void pickMod() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(Intent.createChooser(intent, "Select mod archive (.zip, .7z, .rar) or folder"), 43);
            if (launcher != null) launcher.message("File picker opened. Choose a .zip, .7z, .rar, or .fomod archive.");
        } catch (Exception e) { if (launcher != null) launcher.message("Could not open file picker: " + e.getMessage()); }
    }

    private void working(boolean value, String message) {
        busy = value;
        if (!isDestroyed()) launcher.refresh(value, runningGame(), message);
    }
    String installedVersion() {
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return name == null || name.isEmpty() ? "0.0.0" : name;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return "0.0.0";
        }
    }
    void installUpdateApk(File apkFile) {
        if (apkFile == null || !apkFile.isFile()) {
            if (launcher != null) launcher.message("Update APK file is missing.");
            return;
        }
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingInstallApk = apkFile;
            new android.app.AlertDialog.Builder(this)
                .setTitle("Allow app updates")
                .setMessage("Android requires permission for NVForever to install downloaded updates. Enable \"Allow from this source\" on the next screen, then return to continue.")
                .setPositiveButton("Open settings", (dialog, which) -> {
                    Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                    startActivityForResult(intent, REQUEST_UNKNOWN_SOURCES);
                })
                .setNegativeButton("Cancel", (dialog, which) -> pendingInstallApk = null)
                .show();
            return;
        }
        pendingInstallApk = null;
        Uri uri = ApkUpdateProvider.uriFor(this, apkFile.getName());
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(uri, "application/vnd.android.package-archive");
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(install);
        } catch (android.content.ActivityNotFoundException e) {
            if (launcher != null) launcher.message("No package installer is available on this device.");
        }
    }
    @Override public void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (launcher == null) return;
        if (request == 43) {
            if (result != RESULT_OK || data == null || data.getData() == null) {
                if (launcher != null) launcher.message("Mod selection cancelled or empty.");
                return;
            }
            Uri uri = data.getData();
            try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
            working(true, "Staging mod…");
            new Thread(() -> {
                try {
                    File extractRoot = new File(getCacheDir(), "mod-extract-" + System.currentTimeMillis());
                    if (extractRoot.exists()) deleteRecursive(extractRoot);
                    extractRoot.mkdirs();
                    String displayName = "Imported Mod";
                    try {
                        String last = uri.getLastPathSegment();
                        if (last != null && !last.isEmpty()) {
                            int slash = last.lastIndexOf('/');
                            if (slash >= 0) last = last.substring(slash + 1);
                            int dot = last.lastIndexOf('.');
                            if (dot > 0) last = last.substring(0, dot);
                            last = last.replaceAll("[^A-Za-z0-9 _-]", "").trim();
                            if (!last.isEmpty()) displayName = last;
                        }
                    } catch (Exception ignored) {}
                    File tempArc = new File(getCacheDir(), "mod-src-" + System.currentTimeMillis());
                    try (InputStream raw = getContentResolver().openInputStream(uri);
                         java.io.FileOutputStream fos = new java.io.FileOutputStream(tempArc)) {
                        if (raw == null) throw new IOException("Could not open selected file");
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = raw.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                    byte[] magic = new byte[8];
                    int mread = 0;
                    try (java.io.FileInputStream fis = new java.io.FileInputStream(tempArc)) {
                        mread = fis.read(magic);
                    }
                    // Prefer bundled 7-Zip (more reliable for solid/nested archives)
                    boolean extractedWith7z = false;
                    File seven = getBundled7z();
                    try {
                        String bin = (seven != null) ? seven.getAbsolutePath() : "7z";
                        ProcessBuilder pb = new ProcessBuilder(bin, "x", "-y", "-o" + extractRoot.getAbsolutePath(), tempArc.getAbsolutePath());
                        pb.redirectErrorStream(true);
                        Process p = pb.start();
                        java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                        String line;
                        while ((line = br.readLine()) != null) {
                            final String msg = line.length() > 60 ? line.substring(0, 60) : line;
                            runOnUiThread(() -> working(true, "7z: " + msg));
                        }
                        int code = p.waitFor();
                        if (code == 0) extractedWith7z = true;
                    } catch (Exception ignored) {}
                    if (extractedWith7z) {
                        tempArc.delete();
                        runOnUiThread(() -> working(true, "7-Zip extraction complete. Checking structure…"));
                    } else {
                    try (java.io.FileInputStream in = new java.io.FileInputStream(tempArc)) {
                        String lower = "";
                        try { lower = getContentResolver().getType(uri) != null ? "" : ""; } catch (Exception ignored) {}
                        boolean isZip = mread >= 2 && magic[0] == 'P' && magic[1] == 'K';
                        boolean is7z = mread >= 6 && magic[0] == '7' && magic[1] == 'z' && magic[2] == (byte)0xBC && magic[3] == (byte)0xAF;
                        boolean isRar = mread >= 4 && magic[0] == 'R' && magic[1] == 'a' && magic[2] == 'r' && magic[3] == '!';
                        boolean any = false;
                        if (isZip) {
                            java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(in);
                            java.util.zip.ZipEntry entry;
                            int count = 0;
                            while ((entry = zis.getNextEntry()) != null) {
                                any = true;
                                if (entry.isDirectory()) continue;
                                String ename = entry.getName().replace("\\", "/");
                                if (ename.contains("..")) continue;
                                count++;
                                final int c = count;
                                final String shortName = ename.length() > 36 ? "..." + ename.substring(ename.length()-33) : ename;
                                runOnUiThread(() -> working(true, "Extracting (" + c + "): " + shortName));
                                File outFile = new File(extractRoot, ename);
                                outFile.getParentFile().mkdirs();
                                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                                    byte[] buf = new byte[8192]; int n;
                                    while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                                }
                                zis.closeEntry();
                            }
                            zis.close();
                            final int total = count;
                            runOnUiThread(() -> working(true, "Extracted " + total + " files. Checking structure…"));
                        } else if (is7z) {
                            org.apache.commons.compress.archivers.sevenz.SevenZFile seven = new org.apache.commons.compress.archivers.sevenz.SevenZFile.Builder().setInputStream(in).get();
                            org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry entry;
                            while ((entry = seven.getNextEntry()) != null) {
                                any = true;
                                if (entry.isDirectory()) continue;
                                String ename = entry.getName().replace("\\", "/");
                                if (ename.contains("..")) continue;
                                File outFile = new File(extractRoot, ename);
                                outFile.getParentFile().mkdirs();
                                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                                    byte[] buf = new byte[8192]; int n;
                                    while ((n = seven.read(buf)) > 0) fos.write(buf, 0, n);
                                }
                            }
                            seven.close();
                        } else if (isRar) {
                            com.github.junrar.Archive rar = new com.github.junrar.Archive(in);
                            com.github.junrar.rarfile.FileHeader fh;
                            while ((fh = rar.nextFileHeader()) != null) {
                                any = true;
                                if (fh.isDirectory()) continue;
                                String ename = fh.getFileName().replace("\\", "/");
                                if (ename.contains("..")) continue;
                                File outFile = new File(extractRoot, ename);
                                outFile.getParentFile().mkdirs();
                                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(outFile)) {
                                    rar.extractFile(fh, fos);
                                }
                            }
                            rar.close();
                        } else {
                            throw new IOException("Unsupported archive type (need ZIP, 7z, or RAR)");
                        }
                        if (!any) throw new IOException("Archive is empty");
                        tempArc.delete();
                    }
                    }
                    File fomodXml = findFomodXml(extractRoot);
                        final String fomodStatus = (fomodXml != null) ? "FOMod ModuleConfig.xml found at " + fomodXml.getAbsolutePath() : "No ModuleConfig.xml found in extracted tree";
                        runOnUiThread(() -> { if (launcher != null) launcher.message(fomodStatus); });
                        if (fomodXml != null) {
                            try {
                                java.util.List<FomodChooser.Step> steps = FomodChooser.parse(fomodXml);
                                if (steps.isEmpty()) throw new Exception("No install steps found in ModuleConfig.xml");
                                final File finalRoot = extractRoot;
                                final String finalDisplay = displayName;
                                runOnUiThread(() -> FomodChooser.show(LauncherActivity.this, steps, chosen -> {
                                    // Build a filtered tree containing only the selected plugins' files
                                    File filtered = new File(getCacheDir(), "fomod-selected-" + System.currentTimeMillis());
                                    filtered.mkdirs();
                                    try {
                                        for (FomodChooser.Plugin pl : chosen) {
                                            for (String f : pl.files) copyRelative(finalRoot, filtered, f);
                                            for (String f : pl.folders) copyRelative(finalRoot, filtered, f);
                                        }
                                        // Also copy any loose plugins at the root of the extract that are not under fomod/
                                        File[] kids = finalRoot.listFiles();
                                        if (kids != null) {
                                            for (File k : kids) {
                                                if (k.isFile() && (k.getName().toLowerCase().endsWith(".esp") || k.getName().toLowerCase().endsWith(".esm"))) {
                                                    java.nio.file.Files.copy(k.toPath(), new File(filtered, k.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                                }
                                            }
                                        }
                                        if (launcher != null) launcher.installExtracted(filtered.getAbsolutePath(), finalDisplay);
                                    } catch (Exception ex) {
                                        if (launcher != null) launcher.message("FOMod install failed: " + ex.getMessage());
                                    }
                                }));
                                return; // dialog will finish the install
                            } catch (Exception ex) {
                                runOnUiThread(() -> {
                                    if (launcher != null) launcher.message("FOMod parse failed: " + ex.getMessage() + ". Installing all files.");
                                });
                            }
                        }
                    }
                    runOnUiThread(() -> { if (launcher != null) launcher.message("No FOMod ModuleConfig.xml found. Installing all files."); });
                    final String finalName = displayName;
                    final String finalPath = extractRoot.getAbsolutePath();
                    final int fileCount = countFiles(extractRoot);
                    final boolean hasPlugin = hasPluginFile(extractRoot);
                    runOnUiThread(() -> {
                        working(false, null);
                        String note = "Extracted " + fileCount + " files" + (hasPlugin ? " (plugin found)" : " (no .esp/.esm at top levels)");
                        if (launcher != null) launcher.message(note + ". Installing…");
                        if (launcher != null) launcher.installExtracted(finalPath, finalName);
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        working(false, null);
                        if (launcher != null) launcher.message("Could not extract mod: " + e.getMessage());
                    });
                }
            }).start();
            return;
        }
        if (request == 42) {
            if (result != RESULT_OK || data == null || data.getData() == null) {
                if (launcher != null) launcher.message("Driver selection cancelled or empty.");
                return;
            }
            Uri zip = data.getData();
            try { getContentResolver().takePersistableUriPermission(zip, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
            working(true, "Importing driver ZIP…");
            new Thread(() -> {
                boolean ok = false;
                String err = "";
                try { ok = AdrenoDriver.importZip(this, zip); }
                catch (Throwable t) { err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage(); }
                final boolean finalOk = ok;
                final String finalErr = err;
                runOnUiThread(() -> {
                    working(false, null);
                    if (launcher != null) {
                        if (finalOk) {
                            launcher.message("Driver imported. Status updated.");
                            launcher.refresh(false, false, null);
                        } else launcher.message("Driver import failed" + (finalErr.isEmpty() ? "." : ": " + finalErr));
                    }
                });
            }).start();
            return;
        }
        if (false && request == 42 && result == RESULT_OK && data != null && data.getData() != null) {
            Uri zip = data.getData();
            working(true, "Importing driver ZIP…");
            new Thread(() -> {
                boolean ok = AdrenoDriver.importZip(this, zip);
                runOnUiThread(() -> {
                    working(false, null);
                    if (launcher != null) {
                        launcher.message(ok ? "Driver imported. Restart the game to apply." : "Driver import failed (no meta.json or bad ZIP).");
                        launcher.refresh(false, false, null);
                    }
                });
            }).start();
            return;
        }

        if (request == REQUEST_UNKNOWN_SOURCES) {
            File apk = pendingInstallApk;
            pendingInstallApk = null;
            if (apk != null && getPackageManager().canRequestPackageInstalls()) {
                installUpdateApk(apk);
            } else if (apk != null) {
                launcher.message("Install permission was not granted.");
            }
            return;
        }
        if (request != PICK_GAME || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        if (busy || runningGame()) { launcher.message("Close the game before importing another install."); return; }
        working(true, "Copying game files. Keep NVForever open until this finishes…");
        new Thread(() -> {
            File imported = null;
            boolean selected = false;
            try {
                File external = getExternalFilesDir(null);
                if (external == null) throw new IOException("App storage is unavailable");
                imported = new File(external, "game-" + java.util.UUID.randomUUID());
                if (!imported.mkdirs()) throw new IOException("Cannot create import directory");
                if (!new File(imported, ".nvf-import").createNewFile()) throw new IOException("Cannot mark import directory");
                String root = DocumentsContract.getTreeDocumentId(tree);
                String child = findChild(tree, root, "Data");
                String dataRoot = child == null ? root : child;
                if (findChild(tree, dataRoot, "FalloutNV.esm") == null) throw new IOException("Select the game folder or its Data folder (FalloutNV.esm is missing)");
                for (String required : InstallConfig.REQUIRED) {
                    if (findChild(tree, dataRoot, required) == null) throw new IOException("The selected game is incomplete: missing " + required);
                }
                copyDirectory(tree, dataRoot, new File(imported, "Data"), new HashSet<>(), 0);
                launcher.validateImport(imported.getAbsolutePath());
                if (child != null) {
                    String ini = findChild(tree, root, "Fallout_default.ini");
                    if (ini != null) copyFile(tree, ini, new File(imported, "Fallout_default.ini"));
                }
                File home = new File(getFilesDir(), "home");
                if (!home.isDirectory() && !home.mkdirs()) throw new IOException("Cannot create settings directory");
                android.util.AtomicFile config = new android.util.AtomicFile(new File(home, "NVForever.ini"));
                FileOutputStream out = null;
                try {
                    String old = "";
                    if (config.getBaseFile().isFile()) try (InputStream in = config.openRead()) {
                        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                        byte[] buffer = new byte[8192]; int n;
                        while ((n = in.read(buffer)) != -1) bytes.write(buffer, 0, n);
                        old = bytes.toString("UTF-8");
                    }
                    String updated = InstallConfig.updateGamePath(old, imported.getAbsolutePath());
                    out = config.startWrite(); out.write(updated.getBytes(StandardCharsets.UTF_8)); config.finishWrite(out);
                } catch (Exception e) { if (out != null) config.failWrite(out); throw e; }
                selected = true;
                var preferences = getSharedPreferences("imports", MODE_PRIVATE);
                String previous = preferences.getString("active", "");
                if (preferences.edit().putString("active", imported.getAbsolutePath()).commit() && !previous.isEmpty()) removeImport(new File(previous));
                runOnUiThread(() -> working(false, "Game files imported. Ready to start."));
            } catch (Exception e) { runOnUiThread(() -> working(false, "Import failed: " + e.getMessage() + ". The previous import is still selected.")); }
            finally { if (!selected && imported != null) removeImport(imported); }
        }, "nvf-import").start();
    }
    private void removeImport(File root) {
        try {
            File external = getExternalFilesDir(null);
            if (external == null || !InstallConfig.ownedImport(external, root)) return;
            String active = getSharedPreferences("imports", MODE_PRIVATE).getString("active", "");
            if (root.getCanonicalPath().equals(active)) return;
            deleteOwnedTree(root);
        } catch (IOException ignored) { /* An incomplete copy may be removed on app uninstall. */ }
    }
    private void deleteOwnedTree(File file) throws IOException {
        if (!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) throw new IOException("Cannot list import directory");
            for (File child : children) deleteOwnedTree(child);
        }
        if (!file.delete()) throw new IOException("Cannot remove old import file");
    }
    private String findChild(Uri tree, String parent, String name) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent);
        try (Cursor c = getContentResolver().query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c == null) throw new IOException("Cannot read the selected folder");
            while (c.moveToNext()) if (name.equalsIgnoreCase(c.getString(1))) return c.getString(0);
        }
        return null;
    }
    private void copyDirectory(Uri tree, String id, File target, Set<String> visited, int depth) throws IOException {
        if (depth > 128 || !visited.add(id)) throw new IOException("Recursive document tree refused");
        if (!target.mkdirs()) throw new IOException("Cannot create " + target.getName());
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        try (Cursor c = getContentResolver().query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (c == null) throw new IOException("Cannot read a game directory");
            while (c.moveToNext()) {
                String name = c.getString(1);
                InstallConfig.checkName(name);
                File child = new File(target, name);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) copyDirectory(tree, c.getString(0), child, visited, depth + 1);
                else copyFile(tree, c.getString(0), child);
            }
        }
    }
    private void copyFile(Uri tree, String id, File target) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id)); FileOutputStream out = new FileOutputStream(target)) {
            if (in == null) throw new IOException("Cannot open " + target.getName());
            byte[] buffer = new byte[1024 * 1024]; int n;
            while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
        }
    }
    void prepareAndStart(boolean resume) {
        if (busy || runningGame()) return;
        final String args;
        try {
            args = launcher.startArgs(resume);
        } catch (IOException | org.json.JSONException e) {
            launcher.startRefused(e.getMessage());
            return;
        }
        working(true, "Preparing engine schemas…");
        new Thread(() -> {
            try {
                copyAsset("schemas", new File(getFilesDir(), "runtime/schemas"));
                copyAsset("lang", new File(getFilesDir(), "home/lang"));
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    busy = false;
                    launcher.message("");
                    startActivity(new Intent(this, GameActivity.class).putExtra("args", args));
                });
            } catch (Exception e) { runOnUiThread(() -> working(false, "Startup failed: " + e.getMessage())); }
        }, "nvf-setup").start();
    }
    private void copyAsset(String asset, File target) throws IOException {
        String[] children = getAssets().list(asset);
        if (children != null && children.length > 0) {
            if (!target.isDirectory() && !target.mkdirs()) throw new IOException("Cannot extract schemas");
            for (String name : children) copyAsset(asset + "/" + name, new File(target, name));
        } else try (InputStream in = getAssets().open(asset); FileOutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[65536]; int n;
            while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
        }
    }

    private void copyRelative(File srcRoot, File destRoot, String rel) throws java.io.IOException {
        if (rel == null || rel.contains("..")) return;
        File src = new File(srcRoot, rel);
        if (!src.exists()) return;
        File dest = new File(destRoot, rel);
        if (src.isDirectory()) {
            copyDir(src, dest);
        } else {
            dest.getParentFile().mkdirs();
            java.nio.file.Files.copy(src.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
    private void copyDir(File src, File dest) throws java.io.IOException {
        dest.mkdirs();
        File[] kids = src.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File to = new File(dest, k.getName());
            if (k.isDirectory()) copyDir(k, to);
            else java.nio.file.Files.copy(k.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }


    private File getBundled7z() {
        File out = new File(getFilesDir(), "7zz");
        if (out.exists() && out.canExecute()) return out;
        try (java.io.InputStream in = getAssets().open("7zz");
             java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            out.setExecutable(true);
            return out;
        } catch (Exception e) {
            return null;
        }
    }
    private File findFomodXml(File root) {
        File direct = new File(root, "fomod/ModuleConfig.xml");
        if (direct.exists()) return direct;
        // Search one level down and in common places
        File[] kids = root.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (k.isDirectory()) {
                    File nested = new File(k, "fomod/ModuleConfig.xml");
                    if (nested.exists()) return nested;
                    File deep = findFomodXml(k);
                    if (deep != null) return deep;
                }
            }
        }
        return null;
    }


    private int countFiles(File dir) {
        int n = 0;
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        for (File k : kids) {
            if (k.isDirectory()) n += countFiles(k);
            else n++;
        }
        return n;
    }


    private boolean hasPluginFile(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            if (k.isFile()) {
                String n = k.getName().toLowerCase();
                if (n.endsWith(".esp") || n.endsWith(".esm") || n.endsWith(".esl")) return true;
            } else if (k.isDirectory() && hasPluginFile(k)) return true;
        }
        return false;
    }

}
