package cn.mhook.sodump.core;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Minimal little-endian ELF32/ELF64 parser and PT_LOAD file-layout rebuilder.
 * Zero dependencies, usable on desktop for offline analysis of dumps.
 */
public final class ElfImage {
    public static final long MAX_OUTPUT = 256L * 1024L * 1024L;

    private static final int CHUNK = 1024 * 1024;
    private static final int PT_LOAD = 1;

    public interface MemoryReader {
        /** Reads memory at address; a short read means missing/unreadable pages. */
        int read(long address, byte[] destination, int offset, int length) throws IOException;
    }

    public static final class Result {
        public final boolean truncated;
        public final boolean repaired;
        public final long size;
        public final long capturedBytes;

        public Result(boolean truncated, boolean repaired, long size, long capturedBytes) {
            this.truncated = truncated;
            this.repaired = repaired;
            this.size = size;
            this.capturedBytes = capturedBytes;
        }
    }

    private static final class Segment {
        long offset;
        long address;
        long fileSize;
        long memorySize;
    }

    private final boolean elf64;
    private final int machine;
    private final long programOffset;
    private final long sectionOffset;
    private final int sectionEntrySize;
    private final int sectionCount;
    private final int programCount;
    private final long headerBytes;
    private final List<Segment> segments = new ArrayList<Segment>();
    private long layoutSize;
    private byte[] headerPrefix;

    private ElfImage(boolean elf64, int machine, long programOffset, int programCount,
                     long sectionOffset, int sectionEntrySize, int sectionCount, long headerBytes) {
        this.elf64 = elf64;
        this.machine = machine;
        this.programOffset = programOffset;
        this.programCount = programCount;
        this.sectionOffset = sectionOffset;
        this.sectionEntrySize = sectionEntrySize;
        this.sectionCount = sectionCount;
        this.headerBytes = headerBytes;
    }

    public static ElfImage parse(byte[] data, int length) throws IOException {
        if (data == null || length < 52 || length > data.length
                || (data[0] & 0xff) != 0x7f || data[1] != 'E' || data[2] != 'L' || data[3] != 'F') {
            throw new IOException("invalid ELF magic or short header");
        }
        int type = data[4] & 0xff;
        if ((type != 1 && type != 2) || (data[5] & 0xff) != 1 || (data[6] & 0xff) != 1) {
            throw new IOException("only little-endian ELF32/ELF64 is supported");
        }
        boolean is64 = type == 2;
        int minimum = is64 ? 64 : 52;
        if (length < minimum) throw new EOFException("short ELF header");

        int fileType = u16(data, 16);
        if (fileType != 2 && fileType != 3) throw new IOException("not an executable/shared ELF");

        int machine = u16(data, 18);
        long phoff = is64 ? u64(data, 32) : u32(data, 28);
        long shoff = is64 ? u64(data, 40) : u32(data, 32);
        int phentsize = u16(data, is64 ? 54 : 42);
        int phnum = u16(data, is64 ? 56 : 44);
        int shentsize = u16(data, is64 ? 58 : 46);
        int shnum = u16(data, is64 ? 60 : 48);

        int expected = is64 ? 56 : 32;
        if (phnum <= 0 || phnum > 1024 || phentsize < expected) {
            throw new IOException("invalid ELF program header table");
        }
        long phBytes = safeAdd(phoff, safeMultiply(phnum, phentsize));
        if (phoff < minimum || phBytes > length || phBytes > MAX_OUTPUT) {
            throw new IOException("program headers outside captured data");
        }

        ElfImage image = new ElfImage(is64, machine, phoff, phnum, shoff, shentsize, shnum, phBytes);
        long outputSize = phBytes;
        for (int i = 0; i < phnum; i++) {
            int p = (int) (phoff + (long) i * phentsize);
            if (u32(data, p) != PT_LOAD) continue;
            Segment segment = new Segment();
            if (is64) {
                segment.offset = u64(data, p + 8);
                segment.address = u64(data, p + 16);
                segment.fileSize = u64(data, p + 32);
                segment.memorySize = u64(data, p + 40);
            } else {
                segment.offset = u32(data, p + 4);
                segment.address = u32(data, p + 8);
                segment.fileSize = u32(data, p + 16);
                segment.memorySize = u32(data, p + 20);
            }
            if (segment.fileSize > segment.memorySize
                    || segment.fileSize > MAX_OUTPUT || segment.memorySize > MAX_OUTPUT) {
                throw new IOException("invalid PT_LOAD sizes");
            }
            long end = safeAdd(segment.offset, segment.fileSize);
            safeAdd(segment.address, segment.memorySize);
            if (end > MAX_OUTPUT) throw new IOException("ELF output exceeds 256 MiB");
            outputSize = Math.max(outputSize, end);
            image.segments.add(segment);
        }
        if (image.segments.isEmpty()) throw new IOException("ELF has no PT_LOAD segments");

        image.layoutSize = outputSize;
        image.headerPrefix = Arrays.copyOf(data, (int) phBytes);
        return image;
    }

    public int getElfClass() {
        return elf64 ? 64 : 32;
    }

    public int getMachine() {
        return machine;
    }

    public long getLayoutSize() {
        return layoutSize;
    }

    /** Derives the load bias from the PT_LOAD that maps the ELF header at file offset 0. */
    public long findLoadBias(long headerAddress) throws IOException {
        for (Segment segment : segments) {
            if (segment.offset == 0 && segment.address <= headerAddress) {
                long bias = headerAddress - segment.address;
                if (bias >= 0) return bias;
            }
        }
        throw new IOException("cannot derive ELF load bias");
    }

    /** Rebuilds the on-disk layout from process memory and repairs a broken section table. */
    public Result rebuild(File output, MemoryReader reader, long loadBias) throws IOException {
        if (reader == null || loadBias < 0) throw new IOException("invalid memory reader or load bias");
        boolean truncated = false;
        long capturedBytes = 0;
        RandomAccessFile raf = new RandomAccessFile(output, "rw");
        try {
            raf.setLength(layoutSize);
            raf.seek(0);
            raf.write(headerPrefix);

            byte[] chunk = new byte[CHUNK];
            for (Segment segment : segments) {
                long done = 0;
                while (done < segment.fileSize) {
                    int wanted = (int) Math.min(chunk.length, segment.fileSize - done);
                    Arrays.fill(chunk, 0, wanted, (byte) 0);
                    int got = 0;
                    try {
                        got = reader.read(safeAdd(loadBias, safeAdd(segment.address, done)), chunk, 0, wanted);
                    } catch (IOException ignored) {
                        // Missing page: keep a zero-filled hole and mark truncation.
                    }
                    if (got < 0 || got > wanted) got = 0;
                    if (got < wanted) truncated = true;
                    capturedBytes += got;
                    raf.seek(segment.offset + done);
                    raf.write(chunk, 0, wanted);
                    done += wanted;
                }
            }

            boolean repaired = false;
            if (!validSectionTable()) {
                stripSectionTable(raf);
                repaired = true;
            }
            return new Result(truncated, repaired, layoutSize, capturedBytes);
        } finally {
            raf.close();
        }
    }

    private boolean validSectionTable() {
        if (sectionCount == 0) return sectionOffset == 0;
        int expected = elf64 ? 64 : 40;
        if (sectionOffset < headerBytes || sectionEntrySize < expected) return false;
        try {
            long end = safeAdd(sectionOffset, safeMultiply(sectionCount, sectionEntrySize));
            if (end > layoutSize) return false;
            for (Segment segment : segments) {
                if (sectionOffset >= segment.offset && end <= safeAdd(segment.offset, segment.fileSize)) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private void stripSectionTable(RandomAccessFile raf) throws IOException {
        raf.seek(elf64 ? 40 : 32);
        raf.write(new byte[elf64 ? 8 : 4]);
        raf.seek(elf64 ? 60 : 48);
        raf.write(new byte[2]);
        raf.write(new byte[2]);
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xff)) | ((long) (b[o + 1] & 0xff) << 8)
                | ((long) (b[o + 2] & 0xff) << 16) | ((long) (b[o + 3] & 0xff) << 24);
    }

    private static long u64(byte[] b, int o) {
        long value = 0;
        for (int i = 7; i >= 0; i--) value = (value << 8) | (b[o + i] & 0xffL);
        if (value < 0) throw new IllegalArgumentException("ELF value exceeds signed 63-bit range");
        return value;
    }

    private static long safeAdd(long a, long b) throws IOException {
        if (a < 0 || b < 0 || a > Long.MAX_VALUE - b) throw new IOException("ELF offset overflow");
        return a + b;
    }

    private static long safeMultiply(long a, long b) throws IOException {
        if (a < 0 || b < 0 || (a != 0 && b > Long.MAX_VALUE / a)) throw new IOException("ELF size overflow");
        return a * b;
    }
}
