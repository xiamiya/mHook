package cn.mhook.lidump;

import java.io.File;
import java.io.RandomAccessFile;
import java.security.MessageDigest;

/** dex 头修复：file_size → signature(sha1) → checksum(adler32)，顺序固定 */
public final class DexFixer {

    public static boolean fix(File f) {
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            long len = raf.length();
            if (len < 0x70) return false;
            byte[] hdr = new byte[0x70];
            raf.seek(0);
            raf.readFully(hdr);
            if (hdr[0] != 'd' || hdr[1] != 'e' || hdr[2] != 'x') return false;

            putInt(hdr, 0x20, (int) len);
            raf.seek(0);
            raf.write(hdr);

            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.reset();
            byte[] buf = new byte[1 << 16];
            raf.seek(32);
            long remain = len - 32;
            while (remain > 0) {
                int r = raf.read(buf, 0, (int) Math.min(buf.length, remain));
                if (r <= 0) break;
                md.update(buf, 0, r);
                remain -= r;
            }
            byte[] sig = md.digest();
            raf.seek(0x0C);
            raf.write(sig);

            raf.seek(12);
            long a = 1, b = 0;
            remain = len - 12;
            while (remain > 0) {
                int r = raf.read(buf, 0, (int) Math.min(buf.length, remain));
                if (r <= 0) break;
                for (int i = 0; i < r; i++) {
                    a = (a + (buf[i] & 0xFF)) % 65521;
                    b = (b + a) % 65521;
                }
                remain -= r;
            }
            int adler = (int) ((b << 16) | a);
            raf.seek(0x08);
            raf.write(new byte[] {
                    (byte) adler, (byte) (adler >>> 8), (byte) (adler >>> 16), (byte) (adler >>> 24)
            });
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    private DexFixer() {}
}
