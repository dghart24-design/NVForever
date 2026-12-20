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
        AdrenoDriver.restoreClocks(this); // the game is not running: undo GPU turbo a crash may have left on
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
            clearStaleModCache();
            new Thread(() -> {
                try {
                    File extractRoot = new File(getCacheDir(), "mod-extract-" + System.currentTimeMillis());
                    if (extractRoot.exists()) deleteRecursive(extractRoot);
                    extractRoot.mkdirs();
                    String displayName = modDisplayName(uri);
                    // Large mods: prefer external cache so internal storage and heap stay free
                    File cacheBase = getExternalCacheDir();
                    if (cacheBase == null) cacheBase = getCacheDir();
                    File tempArc = new File(cacheBase, "mod-src-" + System.currentTimeMillis());
                    try {
                        try (InputStream raw = getContentResolver().openInputStream(uri);
                             java.io.FileOutputStream fos = new java.io.FileOutputStream(tempArc)) {
                            if (raw == null) throw new IOException("Could not open selected file");
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = raw.read(buf)) > 0) fos.write(buf, 0, n);
                        }
                        long arcSize = tempArc.length();
                        if (arcSize > 50L * 1024 * 1024) {
                            runOnUiThread(() -> { if (launcher != null) launcher.message("Large archive (" + (arcSize/1024/1024) + " MB). Extracting with low memory mode…"); });
                            System.gc();
                        }
                        try {
                            ArchiveExtractor.extract(tempArc, extractRoot, (c, nm) ->
                                runOnUiThread(() -> { if (launcher != null) launcher.message("Extracting (" + c + "): " + nm); }));
                        } catch (OutOfMemoryError oom) {
                            throw new IOException("Archive is too large to extract on this device (out of memory).");
                        } catch (Throwable t) {
                            throw new IOException("Extraction failed: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
                        }
                    } catch (IOException ex) {
                        deleteRecursive(extractRoot);
                        throw ex;
                    } finally {
                        tempArc.delete();
                    }
                    File fomodXml = findFomodXml(extractRoot);
                    final String finalName = displayName;
                    final String finalPath = extractRoot.getAbsolutePath();
                    final int fileCount = countFiles(extractRoot);
                    final File fomodBase = fomodXml == null ? extractRoot : fomodXml.getParentFile().getParentFile();
                    if (fomodXml != null) {
                        try {
                            java.util.List<FomodChooser.Step> steps = FomodChooser.parse(fomodXml);
                            runOnUiThread(() -> {
                                working(false, null);
                                launcher.message("FOMod found. Opening options…");
                                FomodChooser.show(LauncherActivity.this, steps, chosen -> {
                                    File filtered = new File(getCacheDir(), "fomod-selected-" + System.currentTimeMillis());
                                    filtered.mkdirs();
                                    try {
                                        for (String entry : requiredFor(fomodXml)) {
                                            String[] parts = entry.split("\\|", 2);
                                            copyRelative(fomodBase, filtered, parts[0], parts.length > 1 ? parts[1] : parts[0]);
                                        }
                                        // Collect flags from selected plugins and apply conditionalFileInstalls
                                        java.util.Map<String, String> flags = new java.util.HashMap<>();
                                        for (FomodChooser.Plugin pl : chosen) flags.putAll(pl.flags);
                                        try {
                                            for (String entry : FomodChooser.conditionalFiles(fomodXml, flags)) {
                                                String[] parts = entry.split("\\|", 2);
                                                copyRelative(fomodBase, filtered, parts[0], parts.length > 1 ? parts[1] : parts[0]);
                                            }
                                        } catch (Exception ignored) {}
                                        pullRootPlugins(fomodBase, filtered, FomodChooser.referencedNames(fomodXml));
                                        for (FomodChooser.Plugin pl : chosen) {
                                            for (String entry : pl.files) {
                                                String[] parts = entry.split("\\|", 2);
                                                copyRelative(fomodBase, filtered, parts[0], parts.length > 1 ? parts[1] : parts[0]);
                                            }
                                            for (String entry : pl.folders) {
                                                String[] parts = entry.split("\\|", 2);
                                                copyRelative(fomodBase, filtered, parts[0], parts.length > 1 ? parts[1] : parts[0]);
                                            }
                                        }
                                        int selectedCount = countFiles(filtered);
                                        if (selectedCount == 0 && !copyUsableContent(fomodBase, filtered)) {
                                            launcher.message("Nothing was installed: the options you picked list no files, and this FOMOD has no plain Data folder to fall back on. Its installer may need conditions this launcher cannot evaluate.");
                                            deleteRecursive(filtered);
                                            deleteRecursive(extractRoot);
                                            return;
                                        }
                                        selectedCount = countFiles(filtered);
                                        final int finalCount = selectedCount;
                                        if (finalCount < 3) {
                                            new android.app.AlertDialog.Builder(LauncherActivity.this)
                                                .setTitle("FOMod produced few files")
                                                .setMessage("The selected options only produced " + finalCount + " files. Install all usable content from the archive instead? (Recommended for most FOMods that do not list every file.)")
                                                .setPositiveButton("Install all usable", (d, w) -> {
                                                    try { copyUsableContent(fomodBase, filtered); } catch (Exception ignored) {}
                                                    launcher.message("Installing usable content (" + countFiles(filtered) + " files).");
                                                    launcher.installExtracted(filtered.getAbsolutePath(), finalName, () -> {
                                                        deleteRecursive(filtered);
                                                        deleteRecursive(extractRoot);
                                                    });
                                                })
                                                .setNegativeButton("Install only selected", (d, w) -> {
                                                    launcher.message("Installing selected FOMod options (" + chosen.size() + ", " + finalCount + " files).");
                                                    launcher.installExtracted(filtered.getAbsolutePath(), finalName, () -> {
                                                        deleteRecursive(filtered);
                                                        deleteRecursive(extractRoot);
                                                    });
                                                })
                                                .show();
                                            return;
                                        }
                                        launcher.message("Installing selected FOMod options (" + chosen.size() + ", " + selectedCount + " files).");
                                        launcher.installExtracted(filtered.getAbsolutePath(), finalName, () -> {
                                            deleteRecursive(filtered);
                                            deleteRecursive(extractRoot);
                                        });
                                    } catch (Exception ex) {
                                        launcher.message("FOMod install failed: " + ex.getMessage());
                                        deleteRecursive(filtered);
                                        deleteRecursive(extractRoot);
                                    }
                                });
                            });
                            return;
                        } catch (Exception ex) {
                            runOnUiThread(() -> launcher.message("FOMod parse failed: " + ex.getMessage() + ". Installing all."));
                        }
                    }
                    runOnUiThread(() -> {
                        working(false, null);
                        new android.app.AlertDialog.Builder(LauncherActivity.this)
                            .setTitle("Install mod")
                            .setMessage("This archive has no FOMod installer. Install all " + fileCount + " files (including any .esp and asset folders) as a mod? Files go to NVForever's own mods folder; the game folder is not touched.")
                            .setPositiveButton("Install all", (d, w) -> {
                                launcher.message("Installing mod…");
                                launcher.installExtracted(finalPath, finalName, () -> deleteRecursive(extractRoot));
                            })
                            .setNegativeButton("Cancel", (d, w) -> deleteRecursive(extractRoot))
                            .setOnCancelListener(d -> deleteRecursive(extractRoot))
                            .show();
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

    private static java.util.List<String> requiredFor(File xml) {
        try { return FomodChooser.requiredFiles(xml); } catch (Exception e) { return new java.util.ArrayList<>(); }
    }

    /** Removes extraction leftovers from earlier runs that were cancelled or killed. */
    private void clearStaleModCache() {
        File[] kids = getCacheDir().listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String n = k.getName();
            if (n.startsWith("mod-extract-") || n.startsWith("mod-src-") || n.startsWith("fomod-selected-")) deleteRecursive(k);
        }
    }

    /** The picked file's real name (from the provider), minus its extension, reduced to safe characters. */
    private String modDisplayName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) { /* fall back to the path */ }
        if (name == null || name.isEmpty()) {
            String last = uri.getLastPathSegment();
            if (last != null) name = last.substring(last.lastIndexOf('/') + 1);
        }
        if (name == null) return "Imported Mod";
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        name = name.replaceAll("[^A-Za-z0-9 _.-]", "").replaceAll("^[. ]+|[. ]+$", "");
        if (name.length() > 80) name = name.substring(0, 80).trim();
        return name.isEmpty() ? "Imported Mod" : name;
    }

    /** Resolves a FOMOD path inside {@code root} ignoring case and separator style; null when absent. */
    private static File resolveCaseInsensitive(File root, String rel) {
        File cur = root;
        for (String part : rel.replace('\\', '/').split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            File next = new File(cur, part);
            if (!next.exists()) {
                File[] kids = cur.listFiles();
                next = null;
                if (kids != null) for (File k : kids) if (k.getName().equalsIgnoreCase(part)) { next = k; break; }
                if (next == null) return null;
            }
            cur = next;
        }
        return cur;
    }

    private void copyRelative(File srcRoot, File destRoot, String srcRel, String destRel) throws java.io.IOException {
        String s = ArchiveExtractor.cleanName(srcRel);
        if (s == null || destRel == null) return;
        String d = destRel.replace('\\', '/');
        while (d.startsWith("/")) d = d.substring(1);
        if (d.equals(".") || d.equals("./")) d = "";
        if (!d.isEmpty() && ArchiveExtractor.cleanName(d) == null) return;
        File src = resolveCaseInsensitive(srcRoot, s);
        if (src == null) return;
        if (src.isDirectory()) {
            copyDir(src, d.isEmpty() ? destRoot : new File(destRoot, d));
        } else {
            // A destination that is empty or ends in "/" names a folder: keep the source file name.
            File dest = d.isEmpty() || d.endsWith("/") ? new File(new File(destRoot, d), src.getName()) : new File(destRoot, d);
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

    void deleteRecursive(File f) {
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
        File f = findXmlRecursive(root, "moduleconfig.xml");
        return f;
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


    private File findXmlRecursive(File dir, String nameLower) {
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            if (k.isDirectory()) {
                File r = findXmlRecursive(k, nameLower);
                if (r != null) return r;
            } else if (k.getName().toLowerCase().equals(nameLower)
                       && k.getParentFile() != null && k.getParentFile().getName().equalsIgnoreCase("fomod")) {
                return k;
            }
        }
        return null;
    }

    /** Folder names a Data root can hold; used to tell a real Data layout from a FOMOD's option folders. */
    private static final java.util.Set<String> DATA_NAMES = new java.util.HashSet<>(java.util.Arrays.asList(
        "meshes", "textures", "sound", "music", "video", "shaders", "scripts", "menus", "interface", "lodsettings",
        "nvse", "fose", "obse", "config", "strings", "facegen", "grass", "trees", "seq", "ini", "calientetools"));

    private static boolean looksLikeData(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            String n = k.getName().toLowerCase();
            if (k.isDirectory() && DATA_NAMES.contains(n)) return true;
            if (k.isFile() && (n.endsWith(".esp") || n.endsWith(".esm") || n.endsWith(".esl") || n.endsWith(".bsa"))) return true;
        }
        return false;
    }

    /**
     * Fallback when a FOMOD's choices produced nothing: copies the archive's Data layout, but only when it
     * has one. A FOMOD's option folders are never copied wholesale (that would install every option).
     * Returns false when there was nothing safe to copy.
     */
    private boolean copyUsableContent(File srcRoot, File destRoot) {
        File data = new File(srcRoot, "Data");
        File from = data.isDirectory() ? data : (looksLikeData(srcRoot) ? srcRoot : null);
        if (from == null) return false;
        File[] kids = from.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            String n = k.getName().toLowerCase();
            if (n.equals("fomod") || n.equals("meta") || n.startsWith(".")) continue;
            try { copyRelative(from, destRoot, k.getName(), k.getName()); } catch (Exception ignored) {}
        }
        return true;
    }

    /** Copies root-level plugins the installer XML never mentions (the ones it would otherwise forget). */
    private void pullRootPlugins(File srcRoot, File destRoot, java.util.Set<String> referenced) {
        File[] kids = srcRoot.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (!k.isFile()) continue;
            String n = k.getName().toLowerCase();
            // A plugin the installer names (e.g. "Mod - Lite.esp" vs "Mod - Full.esp") is the installer's to
            // place, only when its option is picked; copying it here would switch every variant on.
            if ((n.endsWith(".esp") || n.endsWith(".esm") || n.endsWith(".esl")) && !referenced.contains(n)) {
                try { copyRelative(srcRoot, destRoot, k.getName(), k.getName()); } catch (Exception ignored) {}
            }
        }
    }
}
