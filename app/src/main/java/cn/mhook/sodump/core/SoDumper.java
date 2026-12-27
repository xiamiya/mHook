package cn.mhook.sodump.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Root-assisted SO capture for one process.
 *
 * <p>Two sources are used per library: the original file on disk (when the mapping is
 * file backed) and a rebuilt ELF from process memory using the PT_LOAD table. The memory
 * copy is kept when its hash differs from the disk copy, for example after a packer has
 * decrypted or modified the library in place.</p>
 *
 * <p>No Android SDK dependency: pass a {@link RootShell} implementation and a writable
 * directory.</p>
 */
public final class SoDumper {

    public static final int MAX_CANDIDATES = 64;
    public static final long MAX_FILE = ElfImage.MAX_OUTPUT;
    public static final long MAX_TOTAL = 1024L * 1024L * 1024L;
    public static final String METADATA_NAME = "metadata.tsv";

    private static final int HEADER_CAPTURE = 64 * 1024;
    private static volatile boolean enabled = true;

    private SoDumper() {
    }

    /** Global switch, mirror it from your own settings UI. */
    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** Result of one dump run. */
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

    private static final class Group {
        final String path;
        final List<MapsEntry> maps = new ArrayList<MapsEntry>();
        int score;

        Group(String path, int score) {
            this.path = path;
            this.score = score;
        }

        long firstAddress() {
            long best = Long.MAX_VALUE;
            for (MapsEntry entry : maps) best = Math.min(best, entry.start);
            return best;
        }
    }

    private static final class Saved {
        File file;
        long size;
        String sha256 = "";
        boolean truncated;
        boolean repaired;
        String origin = "";
    }

    /**
     * Dumps shared objects of {@code pid} into {@code workDir/so}.
     * When the switch is off, nothing is touched and a zero result is returned.
     */
    public static DumpResult dump(String pkg, int pid, File workDir, RootShell shell) {
        File soDir = new File(workDir, "so");
        File tempDir = new File(soDir, ".tmp");
        File metadataFile = new File(soDir, METADATA_NAME);
        if (!enabled) return new DumpResult(0, soDir, metadataFile);
        if (shell == null) shell = new RootShell.Su();
        if (!soDir.exists() && !soDir.mkdirs()) {
            return new DumpResult(0, soDir, metadataFile);
        }
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            return new DumpResult(0, soDir, metadataFile);
        }

        int savedCount = 0;
        long totalBytes = 0;
        Writer metadata = null;
        List<String> pending = new ArrayList<String>();
        try {
            metadata = new OutputStreamWriter(new FileOutputStream(metadataFile), "UTF-8");
            metadata.write("package\tpid\tfile\tsource_path\tmap_range\telf_class\tmachine"
                    + "\torigin\tsize\tsha256\ttruncated\trepaired\terror\n");
            metadata.flush();

            if (pid <= 0) {
                metadata.write(row(pkg, pid, "", "", "", "", "", "error", "0", "",
                        "false", "false", "invalid pid"));
                return new DumpResult(0, soDir, metadataFile);
            }

            RootShell.Result mapsResult = shell.exec("cat /proc/" + pid + "/maps 2>/dev/null", 15000L);
            List<MapsEntry> maps = MapsEntry.parse(mapsResult.out);
            if (maps.isEmpty()) {
                metadata.write(row(pkg, pid, "", "", "", "", "", "error", "0", "",
                        "false", "false", "cannot read maps: " + clean(mapsResult.out)));
                return new DumpResult(0, soDir, metadataFile);
            }

            List<Group> groups = collectGroups(maps);
            ProcessMemory reader = new ProcessMemory(pid, tempDir, shell);
            int index = 0;

            int groupTotal = groups.size();
            for (Group group : groups) {
                if (cn.mhook.sodump.SoDumpHook.cancelled()) break;
                if (index >= MAX_CANDIDATES || totalBytes >= MAX_TOTAL) break;
                int slot = index++;
                cn.mhook.sodump.SoDumpHook.progress(slot, Math.min(groupTotal, MAX_CANDIDATES));
                cn.mhook.sodump.SoDumpHook.log("[so] " + (slot + 1) + "/" + groupTotal + " " + group.path);

                MapsEntry headerMap = null;
                ElfImage image = null;
                for (MapsEntry map : sortedByOffset(group.maps)) {
                    int wanted = (int) Math.min(HEADER_CAPTURE, Math.max(0L, map.size()));
                    if (wanted < 52) continue;
                    byte[] header = new byte[wanted];
                    int got = reader.read(map.start, header, 0, wanted);
                    if (got < 52 || !isElf(header, got)) continue;
                    try {
                        ElfImage parsed = ElfImage.parse(header, got);
                        parsed.findLoadBias(map.start);
                        headerMap = map;
                        image = parsed;
                        break;
                    } catch (Exception ignored) {
                        // Try the next mapping of this group.
                    }
                }

                if (image == null || headerMap == null) {
                    pending.add(row(pkg, pid, "", group.path, range(group), "", "", "error", "0", "",
                            "true", "false", "no valid ELF header/program table"));
                    continue;
                }

                String elfClass = Integer.toString(image.getElfClass());
                String machine = Integer.toString(image.getMachine());

                Saved disk = null;
                try {
                    disk = copyFileBacked(group.path, tempDir, slot, shell);
                    if (disk != null) {
                        disk.size = disk.file.length();
                        disk.sha256 = sha256(disk.file);
                        if (disk.size > MAX_FILE || totalBytes + disk.size > MAX_TOTAL) {
                            disk.file.delete();
                            pending.add(row(pkg, pid, "", group.path, headerMap.range(), elfClass, machine,
                                    "error", Long.toString(disk.size), "", "false", "false",
                                    "size budget exceeded"));
                            disk = null;
                        } else {
                            disk.file = finishRename(disk.file, group.path, "file", disk.sha256, soDir);
                            disk.origin = "file";
                            totalBytes += disk.size;
                            savedCount++;
                            metadata.write(savedRow(pkg, pid, group, headerMap, elfClass, machine, disk));
                            metadata.flush();
                        }
                    }
                } catch (Exception e) {
                    pending.add(row(pkg, pid, "", group.path, headerMap.range(), elfClass, machine,
                            "error", "0", "", "false", "false", message(e)));
                }

                File memoryFile = new File(tempDir, "memory_" + pid + "_" + slot + ".so");
                try {
                    if (totalBytes >= MAX_TOTAL || image.getLayoutSize() > MAX_TOTAL - totalBytes) {
                        pending.add(row(pkg, pid, "", group.path, headerMap.range(), elfClass, machine,
                                "error", Long.toString(image.getLayoutSize()), "", "true", "false",
                                "size budget exceeded"));
                        continue;
                    }
                    long bias = image.findLoadBias(headerMap.start);
                    ElfImage.Result rebuilt = image.rebuild(memoryFile, reader, bias);
                    if (rebuilt.capturedBytes < 52) throw new IOException("no PT_LOAD data captured");
                    String memoryHash = sha256(memoryFile);
                    if (disk != null && disk.sha256.equals(memoryHash)) {
                        memoryFile.delete();
                    } else {
                        Saved memory = new Saved();
                        memory.file = finishRename(memoryFile, group.path, "mem", memoryHash, soDir);
                        memory.size = rebuilt.size;
                        memory.sha256 = memoryHash;
                        memory.truncated = rebuilt.truncated;
                        memory.repaired = rebuilt.repaired;
                        memory.origin = "memory";
                        totalBytes += memory.size;
                        savedCount++;
                        metadata.write(savedRow(pkg, pid, group, headerMap, elfClass, machine, memory));
                        metadata.flush();
                    }
                } catch (Exception e) {
                    memoryFile.delete();
                    if (disk == null) {
                        pending.add(row(pkg, pid, "", group.path, headerMap.range(), elfClass, machine,
                                "error", "0", "", "true", "false", message(e)));
                    }
                }
            }

            for (String line : pending) metadata.write(line);
            metadata.flush();
            return new DumpResult(savedCount, soDir, metadataFile);
        } catch (Exception e) {
            try {
                if (metadata != null) {
                    metadata.write(row(pkg, pid, "", "", "", "", "", "error", "0", "",
                            "false", "false", message(e)));
                    metadata.flush();
                }
            } catch (Exception ignored) {
            }
            return new DumpResult(savedCount, soDir, metadataFile);
        } finally {
            if (metadata != null) {
                try {
                    metadata.close();
                } catch (IOException ignored) {
                }
            }
            deleteRecursively(tempDir);
        }
    }

    /** Finds the primary pid of a package through the root shell. Returns -1 when absent. */
    public static int findPid(String pkg, RootShell shell) {
        if (pkg == null || pkg.length() == 0) return -1;
        if (shell == null) shell = new RootShell.Su();

        RootShell.Result pidof = shell.exec("pidof " + quote(pkg) + " 2>/dev/null", 10000L);
        int pid = firstPid(pidof.out);
        if (pid > 0) return pid;

        RootShell.Result ps = shell.exec("ps -A -o PID,NAME 2>/dev/null || ps 2>/dev/null", 15000L);
        String[] lines = ps.out.split("\n");
        for (String line : lines) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2) continue;
            if (!pkg.equals(parts[parts.length - 1])) continue;
            try {
                return Integer.parseInt(parts[0]);
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private static int firstPid(String out) {
        if (out == null) return -1;
        for (String token : out.trim().split("\\s+")) {
            try {
                int value = Integer.parseInt(token);
                if (value > 0) return value;
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    /** Copies workDir/so into destination/so. Returns the number of copied files. */
    public static int exportTo(File workDir, File destination) {
        File source = new File(workDir, "so");
        if (!source.isDirectory()) return 0;
        File target = new File(destination, "so");
        if (!target.exists() && !target.mkdirs()) return 0;

        int copied = 0;
        File[] files = source.listFiles();
        if (files == null) return 0;
        for (File file : files) {
            if (!file.isFile()) continue;
            try {
                copy(file, new File(target, file.getName()));
                copied++;
            } catch (IOException ignored) {
            }
        }
        return copied;
    }

    private static List<Group> collectGroups(List<MapsEntry> maps) {
        Map<String, Group> byKey = new LinkedHashMap<String, Group>();
        for (MapsEntry map : maps) {
            if (!map.readable() || map.size() < 4096 || map.size() > MAX_FILE) continue;
            String path = cleanPath(map.path);
            if (isSystemPath(path)) continue;

            String lower = path.toLowerCase(Locale.ROOT);
            boolean so = lower.contains(".so");
            boolean memfd = lower.contains("memfd");
            boolean anonymous = path.length() == 0 || path.startsWith("[");
            boolean appExec = isAppPath(path) && map.executable();
            if (!so && !memfd && !appExec && !(anonymous && map.executable())) continue;

            int score = so ? 100 : memfd ? 90 : appExec ? 50 : 20;
            if (map.writable()) score += 5;

            // Anonymous pages are unrelated to each other: one candidate per mapping.
            String key;
            if (anonymous) {
                key = "anon@" + Long.toHexString(map.start);
            } else if (memfd) {
                key = "memfd:" + path;
            } else {
                key = path + "|" + map.dev + ":" + map.inode;
            }

            Group group = byKey.get(key);
            if (group == null) {
                group = new Group(path, score);
                byKey.put(key, group);
            } else {
                group.score = Math.max(group.score, score);
            }
            group.maps.add(map);
        }

        List<Group> groups = new ArrayList<Group>(byKey.values());
        Collections.sort(groups, new Comparator<Group>() {
            @Override
            public int compare(Group a, Group b) {
                int byScore = Integer.compare(b.score, a.score);
                return byScore != 0 ? byScore : Long.compare(a.firstAddress(), b.firstAddress());
            }
        });
        return groups;
    }

    private static List<MapsEntry> sortedByOffset(List<MapsEntry> maps) {
        List<MapsEntry> ordered = new ArrayList<MapsEntry>(maps);
        Collections.sort(ordered, new Comparator<MapsEntry>() {
            @Override
            public int compare(MapsEntry a, MapsEntry b) {
                int byOffset = Long.compare(a.offset, b.offset);
                return byOffset != 0 ? byOffset : Long.compare(a.start, b.start);
            }
        });
        return ordered;
    }

    private static Saved copyFileBacked(String path, File tempDir, int slot, RootShell shell)
            throws IOException {
        if (path.length() == 0 || path.startsWith("[") || path.contains("!/") || !path.contains(".so")) {
            return null;
        }
        File output = new File(tempDir, "disk_" + slot + ".so");
        String command = "cp " + quote(path) + " " + quote(output.getAbsolutePath())
                + " 2>/dev/null && chmod 0644 " + quote(output.getAbsolutePath());
        RootShell.Result result = shell.exec(command, 60000L);
        if (!result.ok() || !output.isFile() || output.length() < 52 || output.length() > MAX_FILE) {
            output.delete();
            return null;
        }
        byte[] magic = new byte[4];
        FileInputStream in = new FileInputStream(output);
        try {
            int read = in.read(magic);
            if (read < 4 || !isElf(magic, read)) {
                output.delete();
                return null;
            }
        } finally {
            in.close();
        }
        Saved saved = new Saved();
        saved.file = output;
        return saved;
    }

    private static File finishRename(File input, String originalPath, String kind, String hash, File soDir)
            throws IOException {
        String base = originalPath;
        int cut = Math.max(base.lastIndexOf('/'), base.lastIndexOf('!'));
        if (cut >= 0) base = base.substring(cut + 1);

        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        if (base.length() == 0 || base.length() > 80) base = "library";
        if (base.toLowerCase(Locale.ROOT).endsWith(".so")) {
            base = base.substring(0, base.length() - 3);
        }

        File output = new File(soDir, base + "." + kind + "." + hash.substring(0, 12) + ".so");
        if (output.exists() && output.length() == input.length()) {
            input.delete();
            return output;
        }
        if (!input.renameTo(output)) {
            copy(input, output);
            input.delete();
        }
        return output;
    }

    private static String savedRow(String pkg, int pid, Group group, MapsEntry map,
                                   String elfClass, String machine, Saved saved) {
        return row(pkg, pid, saved.file.getName(), group.path, map.range(), elfClass, machine,
                saved.origin, Long.toString(saved.size), saved.sha256,
                Boolean.toString(saved.truncated), Boolean.toString(saved.repaired), "");
    }

    private static String row(String pkg, int pid, String file, String path, String range,
                              String elfClass, String machine, String origin, String size,
                              String hash, String truncated, String repaired, String error) {
        StringBuilder row = new StringBuilder();
        String[] values = {pkg, Integer.toString(pid), file, path, range, elfClass, machine,
                origin, size, hash, truncated, repaired, error};
        for (String value : values) row.append(clean(value)).append('\t');
        row.setLength(row.length() - 1);
        row.append('\n');
        return row.toString();
    }

    private static boolean isElf(byte[] data, int length) {
        return length >= 4 && (data[0] & 0xff) == 0x7f
                && data[1] == 'E' && data[2] == 'L' && data[3] == 'F';
    }

    private static String cleanPath(String path) {
        if (path == null) return "";
        String value = path.trim();
        if (value.endsWith(" (deleted)")) value = value.substring(0, value.length() - 10);
        return value;
    }

    private static boolean isSystemPath(String path) {
        return path.startsWith("/system/") || path.startsWith("/apex/")
                || path.startsWith("/vendor/") || path.startsWith("/product/")
                || path.startsWith("/system_ext/") || path.startsWith("/odm/");
    }

    private static boolean isAppPath(String path) {
        return path.startsWith("/data/") || path.startsWith("/mnt/")
                || path.startsWith("/storage/") || path.startsWith("/sdcard/");
    }

    private static String range(Group group) {
        long start = Long.MAX_VALUE;
        long end = 0;
        for (MapsEntry entry : group.maps) {
            start = Math.min(start, entry.start);
            end = Math.max(end, entry.end);
        }
        return Long.toHexString(start) + "-" + Long.toHexString(end);
    }

    private static String sha256(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            FileInputStream in = new FileInputStream(file);
            try {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (read > 0) digest.update(buffer, 0, read);
                }
            } finally {
                in.close();
            }
            byte[] hash = digest.digest();
            StringBuilder out = new StringBuilder(64);
            for (byte b : hash) out.append(String.format("%02x", b & 0xff));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static void copy(File source, File target) throws IOException {
        FileInputStream in = new FileInputStream(source);
        FileOutputStream out = new FileOutputStream(target);
        try {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) out.write(buffer, 0, read);
            }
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

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String clean(String value) {
        if (value == null) return "";
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static String message(Exception e) {
        return clean(e.getClass().getSimpleName() + ": " + e.getMessage());
    }
}
