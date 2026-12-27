package cn.mhook.sodump.core;

import java.util.ArrayList;
import java.util.List;

/** Parsed line of /proc/<pid>/maps. */
public final class MapsEntry {
    public final long start;
    public final long end;
    public final long offset;
    public final String perms;
    public final String dev;
    public final long inode;
    public final String path;

    public MapsEntry(long start, long end, long offset, String perms, String dev, long inode, String path) {
        this.start = start;
        this.end = end;
        this.offset = offset;
        this.perms = perms == null ? "" : perms;
        this.dev = dev == null ? "" : dev;
        this.inode = inode;
        this.path = path == null ? "" : path;
    }

    public long size() {
        return end - start;
    }

    public boolean readable() {
        return perms.length() > 0 && perms.charAt(0) == 'r';
    }

    public boolean writable() {
        return perms.length() > 1 && perms.charAt(1) == 'w';
    }

    public boolean executable() {
        return perms.length() > 2 && perms.charAt(2) == 'x';
    }

    /** True when the mapping is backed by a real file (not [anon], [stack], etc.). */
    public boolean fileBacked() {
        return path.length() > 0 && !path.startsWith("[");
    }

    public String range() {
        return Long.toHexString(start) + "-" + Long.toHexString(end);
    }

    public static List<MapsEntry> parse(String maps) {
        List<MapsEntry> list = new ArrayList<MapsEntry>();
        if (maps == null) return list;
        String[] lines = maps.split("\n");
        for (String line : lines) {
            line = line.trim();
            if (line.length() == 0) continue;
            String[] parts = line.split("\\s+", 6);
            if (parts.length < 5) continue;
            try {
                int dash = parts[0].indexOf('-');
                if (dash <= 0) continue;
                long start = Long.parseLong(parts[0].substring(0, dash), 16);
                long end = Long.parseLong(parts[0].substring(dash + 1), 16);
                long offset = Long.parseLong(parts[2], 16);
                long inode = 0L;
                try {
                    inode = Long.parseLong(parts[4]);
                } catch (NumberFormatException ignored) {
                }
                String path = parts.length > 5 ? parts[5].trim() : "";
                list.add(new MapsEntry(start, end, offset, parts[1], parts[3], inode, path));
            } catch (NumberFormatException ignored) {
                // Skip malformed lines instead of aborting the whole dump.
            }
        }
        return list;
    }
}
