package cn.mhook.sodump.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.Adler32;

/**
 * Scans a live process for in-memory DEX / CompactDex blobs and writes them out.
 *
 * <p>Shell-unpacked DEX usually only exists in heap memory, so the scanner walks every
 * readable mapping of the target process, looks for the {@code dex\n03x} / {@code cdex001}
 * magic and validates the header (header size, file size, endian tag) before copying.
 * The SHA-1 signature and Adler-32 checksum are recalculated so the output opens in
 * baksmali / jadx without complaints.</p>
 *
 * <p>No Android SDK dependency.</p>
 */
public final class DexDumper {

    public static final long MAX_DEX = 128L * 1024L * 1024L;

    private static final int DEX_HEADER = 0x70;
    private static final int CDEX_HEADER = 0x58;
    private static final int SCAN_CHUNK = 1024 * 1024;
    private static final int OVERLAP = 8;
    private static final String METADATA_NAME = "metadata.tsv";

    private static final byte[][] MAGICS = {
            "dex\n035\0".getBytes(),
            "dex\n036\0".getBytes(),
            "dex\n037\0".getBytes(),
            "dex\n038\0".getBytes(),
            "dex\n039\0".getBytes(),
            "cdex001\0".getBytes(),
    };

    private static volatile boolean enabled = true;
    private static volatile boolean repair = true;
    private static volatile long scanLimitBytes = 1024L * 1024L * 1024L;

    private DexDumper() {
    }

    /** Global switch, mirror it from your own settings UI. */
    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** Recalculates signature and checksum of every extracted file. Default on. */
    public static void setRepair(boolean value) {
        repair = value;
    }

    public static boolean isRepair() {
        return repair;
    }

    /** Upper bound of memory scanned per run, protects against huge heap walks. */
    public static void setScanLimitBytes(long bytes) {
        scanLimitBytes = bytes <= 0 ? 0 : bytes;
    }

    public static final class DumpResult {
        public final int saved;
        public final File directory;
        public final File metadata;

        DumpResult(int saved, File directory, File metadata) {
            this.saved = saved;
            this.directory = directory;
            this.metadata = metadata;
        }
    }

    /** Dumps in-memory DEX of {@code pid} into {@code workDir/dex}. */
    public static DumpResult dump(String pkg, int pid, File workDir, RootShell shell) {
        File dexDir = new File(workDir, "dex");
        File metadata = new File(dexDir, METADATA_NAME);
        if (!enabled) return new DumpResult(0, dexDir, metadata);
        if (shell == null) shell = new RootShell.Su();
        if (!dexDir.exists() && !dexDir.mkdirs()) return new DumpResult(0, dexDir, metadata);

        File tempDir = new File(dexDir, ".tmp");
        if (!tempDir.exists() && !tempDir.mkdirs()) return new DumpResult(0, dexDir, metadata);

        if (pid <= 0) {
            writeSingle(dexDir, row(pkg, pid, "", "", "", "", "", "", "", "false", "false", "invalid pid"));
            return new DumpResult(0, dexDir, metadata);
        }

        RootShell.Result maps = shell.exec("cat /proc/" + pid + "/maps 2>/dev/null", 15000L);
        List<MapsEntry> entries = MapsEntry.parse(maps.out);
        if (entries.isEmpty()) {
            writeSingle(dexDir, row(pkg, pid, "", "", "", "", "", "", "", "false", "false",
                    "cannot read maps: " + clean(maps.out)));
            return new DumpResult(0, dexDir, metadata);
        }
        return scan(pkg, pid, entries, new ProcessMemory(pid, tempDir, shell), workDir);
    }

    /**
     * Scanner used by {@link #dump}; exposed so the same logic can run on a captured
     * memory snapshot or on a synthetic buffer during tests.
     */
    public static DumpResult scan(String pkg, int pid, List<MapsEntry> maps,
                                  ElfImage.MemoryReader reader, File workDir) {
        File dexDir = new File(workDir, "dex");
        File tempDir = new File(dexDir, ".tmp");
        File metadata = new File(dexDir, METADATA_NAME);
        if (!enabled) return new DumpResult(0, dexDir, metadata);
        if (!dexDir.exists() && !dexDir.mkdirs()) return new DumpResult(0, dexDir, metadata);
        if (!tempDir.exists() && !tempDir.mkdirs()) return new DumpResult(0, dexDir, metadata);

        int savedCount = 0;
        long budget = scanLimitBytes;
        Set<String> seen = new HashSet<String>();
        Writer out = null;
        byte[] buffer = new byte[SCAN_CHUNK];
        try {
            out = new OutputStreamWriter(new FileOutputStream(metadata), "UTF-8");
            out.write("package\tpid\tfile\taddress\tsize\tkind\tsha1\tsha256\trepaired\ttruncated"
                    + "\tsource_path\terror\n");
            out.flush();

            int mapIndex = 0;
            for (MapsEntry map : maps) {
                if (budget <= 0 || cn.mhook.sodump.SoDumpHook.cancelled()) break;
                if (!scannable(map)) continue;
                mapIndex++;
                if (mapIndex % 8 == 0) {
                    cn.mhook.sodump.SoDumpHook.log("[dex] 已扫描 " + mapIndex + " 段，命中 " + savedCount);
                }

                long cursor = map.start;
                while (cursor < map.end && budget > 0) {
                    int want = (int) Math.min(SCAN_CHUNK, map.end - cursor);
                    int got;
                    try {
                        got = reader.read(cursor, buffer, 0, want);
                    } catch (IOException e) {
                        break;
                    }
                    if (got <= 0) break;
                    budget -= got;

                    int index = 0;
                    while (index <= got - 8) {
                        int hit = findMagic(buffer, index, got);
                        if (hit < 0) break;
                        long address = cursor + hit;
                        try {
                            savedCount += extract(pkg, pid, map, address, reader, tempDir, dexDir, seen, out);
                        } catch (Exception e) {
                            out.write(row(pkg, pid, "", Long.toHexString(address), "", "dex", "", "",
                                    "false", "true", map.path, message(e)));
                        }
                        index = hit + 8;
                    }
                    if (got < want) break;
                    cursor += got - OVERLAP;
                }
            }
        } catch (Exception e) {
            try {
                if (out != null) {
                    out.write(row(pkg, pid, "", "", "", "dex", "", "", "false", "true", "", message(e)));
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            deleteRecursively(tempDir);
        }
        return new DumpResult(savedCount, dexDir, metadata);
    }

    private static int extract(String pkg, int pid, MapsEntry map, long address,
                               ElfImage.MemoryReader reader, File tempDir, File dexDir,
                               Set<String> seen, Writer out) throws IOException {
        byte[] header = new byte[DEX_HEADER];
        int got = reader.read(address, header, 0, header.length);
        if (got < 8) return 0;

        String kind = kindOf(header, got);
        if (kind == null || got < 44) return 0;
        long fileSize = u32(header, 32);
        long headerSize = u32(header, 36);
        int endian = (int) u32(header, 40);

        int minHeader = "cdex".equals(kind) ? CDEX_HEADER : DEX_HEADER;
        if (headerSize < minHeader || fileSize < headerSize || fileSize > MAX_DEX) return 0;
        if (endian != 0x12345678 && endian != 0x78563412) return 0;

        File temp = new File(tempDir, "scan_" + Long.toHexString(address) + ".dex");
        boolean truncated = false;
        long written = 0;
        FileOutputStream stream = new FileOutputStream(temp);
        try {
            stream.write(header, 0, got);
            int offset = got;
            written = got;

            byte[] chunk = new byte[1024 * 1024];
            while (offset < fileSize) {
                int want = (int) Math.min(chunk.length, fileSize - offset);
                int read = reader.read(address + offset, chunk, 0, want);
                if (read <= 0) {
                    truncated = true;
                    break;
                }
                stream.write(chunk, 0, read);
                offset += read;
                written += read;
                if (read < want) {
                    truncated = true;
                    break;
                }
            }
            while (written < fileSize) {
                int pad = (int) Math.min(chunk.length, fileSize - written);
                stream.write(chunk, 0, pad);
                written += pad;
            }
        } finally {
            stream.close();
        }

        if (written < DEX_HEADER) {
            temp.delete();
            return 0;
        }

        boolean repaired = false;
        if (repair) {
            try {
                repaired = fixChecksums(temp, (int) Math.min(written, fileSize), "cdex".equals(kind));
            } catch (IOException e) {
                repaired = false;
            }
        }

        String sha256 = sha256(temp);
        if (!seen.add(sha256)) {
            temp.delete();
            return 0;
        }

        String sha1 = sha1(temp, 32, (int) Math.min(written, fileSize));
        String base = "cdex".equals(kind) ? "cdex" : "classes";
        File target = new File(dexDir, base + "_" + sha256.substring(0, 12) + ".dex");
        if (target.exists() && target.length() == temp.length()) {
            temp.delete();
            return 0;
        }
        if (!temp.renameTo(target)) {
            copy(temp, target);
            temp.delete();
        }

        out.write(row(pkg, pid, target.getName(), Long.toHexString(address),
                Long.toString(written), kind, sha1, sha256,
                Boolean.toString(repaired), Boolean.toString(truncated), map.path, ""));
        out.flush();
        return 1;
    }

    /**
     * Rewrites header checksum and signature; returns true when the header changed.
     * Order matters: SHA-1 covers [32, size), Adler-32 covers [12, size), so the
     * signature has to be in place before the checksum is calculated.
     */
    private static boolean fixChecksums(File file, int size, boolean compact) throws IOException {
        int headerSkip = compact ? CDEX_HEADER : DEX_HEADER;
        if (size < Math.max(32, headerSkip)) return false;

        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            byte[] before = new byte[24];
            raf.seek(8);
            raf.readFully(before);

            byte[] signature = digest(raf, 32, size);
            raf.seek(12);
            raf.write(signature);

            int checksum = adler(raf, 12, size);
            raf.seek(8);
            // Dex stores the checksum as little-endian.
            raf.write(new byte[]{
                    (byte) checksum, (byte) (checksum >>> 8),
                    (byte) (checksum >>> 16), (byte) (checksum >>> 24)});

            byte[] after = new byte[24];
            raf.seek(8);
            raf.readFully(after);
            for (int i = 0; i < before.length; i++) {
                if (before[i] != after[i]) return true;
            }
            return false;
        } finally {
            raf.close();
        }
    }

    private static byte[] digest(RandomAccessFile raf, int from, int to) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[256 * 1024];
            raf.seek(from);
            int position = from;
            while (position < to) {
                int want = Math.min(buffer.length, to - position);
                int read = raf.read(buffer, 0, want);
                if (read <= 0) break;
                digest.update(buffer, 0, read);
                position += read;
            }
            return digest.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static int adler(RandomAccessFile raf, int from, int to) throws IOException {
        Adler32 adler = new Adler32();
        byte[] buffer = new byte[256 * 1024];
        raf.seek(from);
        int position = from;
        while (position < to) {
            int want = Math.min(buffer.length, to - position);
            int read = raf.read(buffer, 0, want);
            if (read <= 0) break;
            adler.update(buffer, 0, read);
            position += read;
        }
        return (int) adler.getValue();
    }

    private static boolean scannable(MapsEntry map) {
        if (!map.readable() || map.size() < DEX_HEADER) return false;
        String path = map.path;
        if (path.startsWith("/system/") || path.startsWith("/apex/")
                || path.startsWith("/vendor/") || path.startsWith("/product/")
                || path.startsWith("/system_ext/") || path.startsWith("/odm/")) {
            return false;
        }
        return !path.equals("[vvar]") && !path.equals("[vsyscall]");
    }

    private static int findMagic(byte[] data, int from, int limit) {
        for (int i = from; i <= limit - 8; i++) {
            if (data[i] != 'd' && data[i] != 'c') continue;
            for (byte[] magic : MAGICS) {
                boolean match = true;
                for (int j = 0; j < magic.length; j++) {
                    if (data[i + j] != magic[j]) {
                        match = false;
                        break;
                    }
                }
                if (match) return i;
            }
        }
        return -1;
    }

    private static String kindOf(byte[] data, int length) {
        if (length < 8) return null;
        if (data[0] == 'c' && data[1] == 'd' && data[2] == 'e' && data[3] == 'x') return "cdex";
        if (data[0] == 'd' && data[1] == 'e' && data[2] == 'x' && data[3] == '\n') return "dex";
        return null;
    }

    private static long u32(byte[] data, int offset) {
        return ((long) (data[offset] & 0xff))
                | ((long) (data[offset + 1] & 0xff) << 8)
                | ((long) (data[offset + 2] & 0xff) << 16)
                | ((long) (data[offset + 3] & 0xff) << 24);
    }

    private static String row(String pkg, int pid, String file, String address, String size,
                              String kind, String sha1, String sha256, String repaired,
                              String truncated, String path, String error) {
        String[] values = {pkg, Integer.toString(pid), file, address, size, kind, sha1, sha256,
                repaired, truncated, path, error};
        StringBuilder row = new StringBuilder();
        for (String value : values) row.append(clean(value)).append('\t');
        row.setLength(row.length() - 1);
        row.append('\n');
        return row.toString();
    }

    private static void writeSingle(File dir, String line) {
        try {
            Writer writer = new OutputStreamWriter(new FileOutputStream(new File(dir, METADATA_NAME)), "UTF-8");
            try {
                writer.write("package\tpid\tfile\taddress\tsize\tkind\tsha1\tsha256\trepaired"
                        + "\ttruncated\tsource_path\terror\n");
                writer.write(line);
            } finally {
                writer.close();
            }
        } catch (IOException ignored) {
        }
    }

    private static String sha1(File file, int from, int to) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            try {
                raf.seek(from);
                byte[] buffer = new byte[256 * 1024];
                int position = from;
                while (position < to) {
                    int want = Math.min(buffer.length, to - position);
                    int read = raf.read(buffer, 0, want);
                    if (read <= 0) break;
                    digest.update(buffer, 0, read);
                    position += read;
                }
            } finally {
                raf.close();
            }
            return hex(digest.digest());
        } catch (Exception e) {
            return "";
        }
    }

    private static String sha256(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            try {
                byte[] buffer = new byte[256 * 1024];
                int read;
                while ((read = raf.read(buffer)) > 0) digest.update(buffer, 0, read);
            } finally {
                raf.close();
            }
            return hex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return out.toString();
    }

    private static void copy(File source, File target) throws IOException {
        RandomAccessFile in = new RandomAccessFile(source, "r");
        FileOutputStream out = new FileOutputStream(target);
        try {
            byte[] buffer = new byte[256 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        } finally {
            try {
                in.close();
            } finally {
                out.close();
            }
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static String clean(String value) {
        if (value == null) return "";
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static String message(Exception e) {
        return clean(e.getClass().getSimpleName() + ": " + e.getMessage());
    }
}
