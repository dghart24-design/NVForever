package org.nvforever.android;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;

/**
 * In-process mod archive extraction (zip, 7z, RAR4). The format comes from the file's first bytes,
 * never from its name. Every entry path is checked against the destination and the totals are capped.
 */
final class ArchiveExtractor {
    interface Progress { void entry(int count, String name); }

    static final long MAX_TOTAL_BYTES = 8L << 30;
    static final int MAX_ENTRIES = 200_000;

    private final File root;
    private final String rootPrefix;
    private final Progress progress;
    private int count;
    private long total;
    private long lastReport;

    private ArchiveExtractor(File root, Progress progress) throws IOException {
        this.root = root;
        this.rootPrefix = root.getCanonicalPath() + File.separator;
        this.progress = progress;
    }

    /** Extracts {@code archive} into {@code dest}; returns the number of files written. */
    static int extract(File archive, File dest, Progress progress) throws IOException {
        byte[] m = new byte[8];
        int n;
        try (FileInputStream in = new FileInputStream(archive)) { n = in.read(m); }
        ArchiveExtractor x = new ArchiveExtractor(dest, progress);
        if (n >= 2 && m[0] == 'P' && m[1] == 'K') x.zip(archive);
        else if (n >= 6 && (m[0] & 0xff) == 0x37 && m[1] == 0x7A && (m[2] & 0xff) == 0xBC && (m[3] & 0xff) == 0xAF) x.sevenZ(archive);
        else if (n >= 7 && m[0] == 'R' && m[1] == 'a' && m[2] == 'r' && m[3] == '!') {
            if (n >= 8 && m[6] == 1 && m[7] == 0) throw new IOException("RAR5 archives are not supported here. Re-pack the mod as .zip or .7z.");
            x.rar(archive);
        } else throw new IOException("Unrecognised archive format (expected zip, 7z or rar).");
        if (x.count == 0) throw new IOException("The archive contains no files.");
        return x.count;
    }

    /** Normalises an entry name; null when it must be skipped (absolute, parent traversal, empty). */
    static String cleanName(String raw) {
        if (raw == null) return null;
        String s = raw.replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        if (s.isEmpty() || s.indexOf(':') >= 0 || s.indexOf('\0') >= 0) return null;
        for (String part : s.split("/")) if (part.equals("..")) return null;
        return s;
    }

    private File target(String raw) throws IOException {
        String name = cleanName(raw);
        if (name == null) return null;
        File out = new File(root, name);
        if (!out.getCanonicalPath().startsWith(rootPrefix)) return null;
        if (++count > MAX_ENTRIES) throw new IOException("Archive has too many files.");
        File parent = out.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create " + parent.getName());
        report(name);
        return out;
    }

    private void report(String name) {
        long now = System.currentTimeMillis();
        if (progress != null && now - lastReport >= 250) {
            lastReport = now;
            progress.entry(count, name.length() > 36 ? "..." + name.substring(name.length() - 33) : name);
        }
    }

    private void copy(InputStream in, File out) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_TOTAL_BYTES) throw new IOException("Archive is larger than the extraction limit.");
                fos.write(buf, 0, n);
            }
        }
    }

    private void zip(File f) throws IOException {
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(f)) {
            Enumeration<? extends java.util.zip.ZipEntry> e = z.entries();
            while (e.hasMoreElements()) {
                java.util.zip.ZipEntry entry = e.nextElement();
                if (entry.isDirectory()) continue;
                File out = target(entry.getName());
                if (out == null) continue;
                try (InputStream in = z.getInputStream(entry)) { copy(in, out); }
            }
        }
    }

    private void sevenZ(File f) throws IOException {
        try (org.apache.commons.compress.archivers.sevenz.SevenZFile sz = new org.apache.commons.compress.archivers.sevenz.SevenZFile(f)) {
            org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry entry;
            while ((entry = sz.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                File out = target(entry.getName());
                if (out == null) continue;
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = sz.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_TOTAL_BYTES) throw new IOException("Archive is larger than the extraction limit.");
                        fos.write(buf, 0, n);
                    }
                }
                if (total % (32L << 20) < 32768) System.gc();
            }
        }
    }

    private void rar(File f) throws IOException {
        try (com.github.junrar.Archive arch = new com.github.junrar.Archive(f)) {
            com.github.junrar.rarfile.FileHeader fh;
            while ((fh = arch.nextFileHeader()) != null) {
                if (fh.isDirectory()) continue;
                File out = target(fh.getFileName());
                if (out == null) continue;
                try (FileOutputStream fos = new FileOutputStream(out)) { arch.extractFile(fh, fos); }
                total += out.length();
                if (total > MAX_TOTAL_BYTES) throw new IOException("Archive is larger than the extraction limit.");
            }
        } catch (com.github.junrar.exception.RarException e) {
            throw new IOException("RAR extraction failed: " + e.getMessage(), e);
        }
    }
}
