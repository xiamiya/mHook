package cn.mhook.npatch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 就地替换 APK(zip) 中单个 entry 的内容。
 * 只改写该 entry 的数据和两个 header 里的 crc/大小，其余字节与偏移保持不动，
 * 因此不会破坏 zipalign 与 resources.arsc 的对齐要求。
 */
public class ZipEntryPatcher {

    public static boolean replace(File zip, String entryName, byte[] content) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(zip, "rw");
            long len = raf.length();
            long eocd = findEocd(raf, len);
            if (eocd < 0) return false;
            raf.seek(eocd + 10);
            int count = readU16LE(raf);
            long cdSize = readU32LE(raf);
            long cdOff = readU32LE(raf);
            if (cdOff + cdSize > len || cdSize > 64L * 1024 * 1024) return false;
            byte[] cd = new byte[(int) cdSize];
            raf.seek(cdOff);
            raf.readFully(cd);
            int pos = 0;
            for (int i = 0; i < count && pos + 46 <= cd.length; i++) {
                if (i32(cd, pos) != 0x02014b50) return false;
                int method = u16(cd, pos + 10);
                long compSize = u32(cd, pos + 20);
                int nameLen = u16(cd, pos + 28);
                int extraLen = u16(cd, pos + 30);
                int commentLen = u16(cd, pos + 32);
                long localOff = u32(cd, pos + 42);
                if (pos + 46 + nameLen > cd.length) return false;
                String name = new String(cd, pos + 46, nameLen, "UTF-8");
                if (entryName.equals(name)) {
                    return patchEntry(raf, cdOff + pos, localOff, method, compSize, content);
                }
                pos += 46 + nameLen + extraLen + commentLen;
            }
            return false;
        } catch (Throwable t) {
            return false;
        } finally {
            if (raf != null) {
                try { raf.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static boolean patchEntry(RandomAccessFile raf, long cenOff, long localOff,
                                      int method, long oldComp, byte[] content) throws IOException {
        byte[] payload;
        if (method == 0) {
            payload = content;
        } else if (method == 8) {
            payload = deflate(content);
        } else {
            return false;
        }
        // 新数据不能比原数据长，否则会移动后续 entry 的偏移（破坏对齐）
        if (payload.length > oldComp) return false;
        CRC32 crc = new CRC32();
        crc.update(content);
        long c = crc.getValue();
        raf.seek(localOff);
        byte[] lh = new byte[30];
        raf.readFully(lh);
        if (i32(lh, 0) != 0x04034b50) return false;
        int flags = u16(lh, 6);
        if ((flags & 8) != 0) return false; // 有 data descriptor，尺寸不在 header 里
        int nameLen = u16(lh, 26);
        int extraLen = u16(lh, 28);
        long dataOff = localOff + 30 + nameLen + extraLen;
        raf.seek(dataOff);
        raf.write(payload);
        raf.seek(localOff + 14);
        writeU32LE(raf, c);
        writeU32LE(raf, payload.length);
        writeU32LE(raf, content.length);
        raf.seek(cenOff + 16);
        writeU32LE(raf, c);
        writeU32LE(raf, payload.length);
        writeU32LE(raf, content.length);
        return true;
    }

    private static byte[] deflate(byte[] data) {
        Deflater d = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try {
            d.setInput(data);
            d.finish();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!d.finished()) {
                int n = d.deflate(buf);
                if (n <= 0) break;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            d.end();
        }
    }

    private static long findEocd(RandomAccessFile raf, long len) throws IOException {
        long start = Math.max(0, len - 65557);
        int size = (int) (len - start);
        byte[] b = new byte[size];
        raf.seek(start);
        raf.readFully(b);
        for (int i = size - 22; i >= 0; i--) {
            if (i32(b, i) == 0x06054b50) return start + i;
        }
        return -1;
    }

    private static int i32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static long u32(byte[] b, int o) {
        return i32(b, o) & 0xffffffffL;
    }

    private static int readU16LE(RandomAccessFile r) throws IOException {
        int a = r.read();
        int b = r.read();
        return (a & 0xff) | ((b & 0xff) << 8);
    }

    private static long readU32LE(RandomAccessFile r) throws IOException {
        int a = r.read(), b = r.read(), c = r.read(), d = r.read();
        return ((a & 0xffL)) | ((b & 0xffL) << 8) | ((c & 0xffL) << 16) | ((d & 0xffL) << 24);
    }

    private static void writeU32LE(RandomAccessFile r, long v) throws IOException {
        r.write((int) (v & 0xff));
        r.write((int) ((v >> 8) & 0xff));
        r.write((int) ((v >> 16) & 0xff));
        r.write((int) ((v >> 24) & 0xff));
    }
}
