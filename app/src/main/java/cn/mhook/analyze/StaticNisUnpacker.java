package cn.mhook.analyze;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.zip.Adler32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import cn.mhook.npatch.DexScanner;

/**
 * 网易易盾 NIS 加固「零交互静态还原」核心（纯解析：不运行被加固代码、不需要 root）。
 *
 * 原理：
 *   1) 真 dex 只加密了第一页（4096 字节），其余是明文；
 *   2) map_list 是明文且含各段 size/offset —— 文件头可完整重建；
 *   3) string_ids 按字符串内容排序，而字符串数据区是明文 —— 前 N 项可由「全部字符串项排序」重建。
 *
 * 输出对齐沙箱脱壳：一个 zip（classes*.dex + real_app.txt + dump_log.txt）。
 */
public final class StaticNisUnpacker {

    public static final class Result {
        public final List<String> names = new ArrayList<>();
        public final List<byte[]> dexes = new ArrayList<>();
        public final List<String> modes = new ArrayList<>();
    }

    public static final class UnsupportedException extends Exception {
        public UnsupportedException(String m) {
            super(m);
        }
    }

    private static final int PAGE = 0x1000;
    private static final int HDR = 0x70;
    private static final int MAX_STRING_UNITS = 0x400000;

    private static final int[] KNOWN = {
            0x0000, 0x0001, 0x0002, 0x0003, 0x0004, 0x0005, 0x0006,
            0x1000, 0x1001, 0x1002, 0x1003,
            0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006
    };

    /** 必须 4 字节对齐的段（string_data / debug_info / annotation / encoded_array 是字节对齐）。 */
    private static final int[] ALIGN4 = {
            0x0000, 0x0001, 0x0002, 0x0003, 0x0004, 0x0005, 0x0006,
            0x1000, 0x1001, 0x1002, 0x1003, 0x2001, 0x2006
    };

    private StaticNisUnpacker() {
    }

    /** 识别：APK 内出现 libnesec（lib/ 或 assets/）即判为网易易盾 NIS。 */
    public static boolean isNisApk(String apkPath) {
        try (ZipFile zf = new ZipFile(apkPath)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName().toLowerCase();
                if (n.contains("libnesec") || n.endsWith("assets/libnesec")) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static Result unpack(String apkPath) throws Exception {
        byte[] payload = readPayload(apkPath);
        Result r = new Result();
        int idx = 0;
        for (int[] c : candidates(payload)) {
            byte[] dex = buildDex(payload, c[0], c[1], c[2]);
            if (dex == null || !sane(dex)) continue;
            r.names.add(dexName(idx++));
            r.dexes.add(dex);
            r.modes.add("NIS 静态重建");
        }
        if (r.dexes.isEmpty()) throw new UnsupportedException("未找到可重建的 NIS dex");
        return r;
    }

    /** 生成与沙箱脱壳一致的 zip：classes.dex/classesN.dex + real_app.txt + dump_log.txt。 */
    public static File buildSandboxZip(Context ctx, String apkPath, String pkg, StringBuilder log)
            throws Exception {
        byte[] payload = readPayload(apkPath);
        if (log != null) log.append("[静态] NIS 载荷 ").append(payload.length).append(" 字节\n");

        List<int[]> cands = candidates(payload);
        if (log != null) log.append("[静态] 候选 dex 起点 ").append(cands.size()).append(" 个\n");

        File tmpDir = new File(ctx.getCacheDir(), "snis_" + System.currentTimeMillis());
        tmpDir.mkdirs();
        List<File> dexFiles = new ArrayList<>();
        File zip = new File(ctx.getCacheDir(),
                "sandbox_dump_" + pkg + "_" + System.currentTimeMillis() + ".zip");
        int count = 0;
        try {
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
                for (int[] c : cands) {
                    byte[] dex = buildDex(payload, c[0], c[1], c[2]);
                    if (dex == null || !sane(dex)) continue;
                    String name = dexName(count);
                    File tf = new File(tmpDir, name);
                    try (FileOutputStream fo = new FileOutputStream(tf)) {
                        fo.write(dex);
                    }
                    dexFiles.add(tf);
                    zos.putNextEntry(new ZipEntry(name));
                    zos.write(dex);
                    zos.closeEntry();
                    if (log != null) {
                        log.append("[沙箱] dump ").append(name)
                                .append(" (").append(dex.length).append(") NIS 静态重建\n");
                    }
                    count++;
                }
                if (count == 0) {
                    throw new UnsupportedException("NIS 静态还原未产出任何 dex（可能不是整页加密变体）");
                }

                String realApp = "";
                try {
                    List<String[]> apps = DexScanner.findApplicationHierarchy(dexFiles);
                    if (log != null) log.append("[沙箱] Application 候选: ").append(apps.size()).append('\n');
                    // 先按包名挑（静态还原的 dex 顺序被打乱，靠 dex 序号打分会选中 SDK 的 Application）
                    realApp = pickByPackage(apps, pkg);
                    if (realApp == null || realApp.isEmpty()) {
                        realApp = DexScanner.pickRealApplication(apps, null, pkg);
                    }
                } catch (Throwable t) {
                    if (log != null) log.append("[沙箱] real_app 解析失败: ").append(t).append('\n');
                }
                if (realApp == null) realApp = "";
                if (log != null) log.append("[沙箱] real_app = ").append(realApp).append('\n');

                zos.putNextEntry(new ZipEntry("real_app.txt"));
                zos.write(realApp.getBytes("UTF-8"));
                zos.closeEntry();
                if (log != null) {
                    zos.putNextEntry(new ZipEntry("dump_log.txt"));
                    zos.write(log.toString().getBytes("UTF-8"));
                    zos.closeEntry();
                }
            }
        } finally {
            deleteRecursive(tmpDir);
        }
        return zip;
    }

    // ------------------------------------------------------------------
    // 候选定位
    // ------------------------------------------------------------------

    /** 返回 [base, size, mapPos] 列表（按 base 升序，dex 在载荷里首尾相接）。 */
    private static List<int[]> candidates(byte[] p) {
        List<int[]> raw = new ArrayList<>();
        int n = p.length;
        for (int m = 0; m + 16 < n; m += 4) {
            int cnt = u32(p, m);
            if (cnt < 4 || cnt > 64) continue;
            long need = (long) m + 4 + (long) cnt * 12;
            if (need > n) continue;

            boolean ok = true;
            int mapSelf = -1;
            int prevOff = -1;
            for (int i = 0; i < cnt; i++) {
                int q = m + 4 + i * 12;
                int t = u16(p, q);
                int unused = u16(p, q + 2);
                int off = u32(p, q + 8);
                if (unused != 0 || !known(t)) {
                    ok = false;
                    break;
                }
                if (i == 0 && t != 0x0000) {
                    ok = false;
                    break;
                }
                if (prevOff >= 0 && off < prevOff) {
                    ok = false;
                    break;
                }
                prevOff = off;
                if (t == 0x1000) mapSelf = off;
            }
            if (!ok || mapSelf < 0 || mapSelf >= m) continue;
            raw.add(new int[]{m - mapSelf, m});
        }
        raw.sort(Comparator.comparingInt(a -> a[0]));

        List<int[]> out = new ArrayList<>();
        int last = -1;
        for (int i = 0; i < raw.size(); i++) {
            int base = raw.get(i)[0];
            if (base == last) continue;
            last = base;
            int next = (i + 1 < raw.size()) ? raw.get(i + 1)[0] : p.length;
            int size = next - base;
            if (size <= PAGE) continue;
            out.add(new int[]{base, size, raw.get(i)[1]});
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 重建单个 dex
    // ------------------------------------------------------------------

    private static byte[] buildDex(byte[] payload, int base, int size, int mapPos) {
        try {
            if (base < 0 || size <= PAGE || (long) base + size > payload.length) return null;
            // mapPos 是载荷内的绝对偏移，dex 是切片，这里换成切片内偏移
            int mp = mapPos - base;
            if (mp < HDR || mp + 4 >= size) return null;
            byte[] dex = new byte[size];
            System.arraycopy(payload, base, dex, 0, size);

            int cnt = u32(dex, mp);
            if (cnt < 4 || cnt > 64) return null;
            int[] types = new int[cnt];
            int[] sizes = new int[cnt];
            int[] offs = new int[cnt];
            for (int i = 0; i < cnt; i++) {
                int q = mp + 4 + i * 12;
                types[i] = u16(dex, q);
                sizes[i] = u32(dex, q + 4);
                offs[i] = u32(dex, q + 8);
            }

            int sidsN = secSize(types, sizes, 0x0001), sidsOff = secOff(types, offs, 0x0001);
            int sdataN = secSize(types, sizes, 0x2002), sdataOff = secOff(types, offs, 0x2002);
            int cdsN = secSize(types, sizes, 0x0006), cdsOff = secOff(types, offs, 0x0006);
            if (sidsN <= 0 || sdataOff <= 0 || sdataN <= 0) return null;

            // 1) 重建落在加密页里的 string_ids 前缀
            int nEnc = Math.max(0, (PAGE - sidsOff) / 4);
            if (nEnc > 0) {
                int[] sorted = sortedStringOffsets(dex, size, sdataOff, sdataN);
                if (sorted == null) return null;
                for (int i = 0; i < Math.min(nEnc, sidsN); i++) {
                    putU32(dex, sidsOff + i * 4, sorted[i]);
                }
            }

            // 2) 重建文件头
            byte[] hdr = new byte[HDR];
            hdr[0] = 'd';
            hdr[1] = 'e';
            hdr[2] = 'x';
            hdr[3] = '\n';
            hdr[4] = '0';
            hdr[5] = '3';
            hdr[6] = '7';
            hdr[7] = 0;
            putU32(hdr, 0x20, size);
            putU32(hdr, 0x24, HDR);
            putU32(hdr, 0x28, 0x12345678);
            putU32(hdr, 0x34, secOff(types, offs, 0x1000));
            putSection(hdr, types, sizes, offs, 0x0001, 0x38, 0x3C);
            putSection(hdr, types, sizes, offs, 0x0002, 0x40, 0x44);
            putSection(hdr, types, sizes, offs, 0x0003, 0x48, 0x4C);
            putSection(hdr, types, sizes, offs, 0x0004, 0x50, 0x54);
            putSection(hdr, types, sizes, offs, 0x0005, 0x58, 0x5C);
            putSection(hdr, types, sizes, offs, 0x0006, 0x60, 0x64);
            int dataOff = cdsOff > 0 ? align4(cdsOff + cdsN * 32) : HDR;
            putU32(hdr, 0x6C, dataOff);
            putU32(hdr, 0x68, size - dataOff);
            System.arraycopy(hdr, 0, dex, 0, HDR);

            // 3) 先签后校验
            byte[] sha = MessageDigest.getInstance("SHA-1").digest(slice(dex, 32, size - 32));
            System.arraycopy(sha, 0, dex, 12, 20);
            Adler32 ad = new Adler32();
            ad.update(dex, 12, size - 12);
            putU32(dex, 8, (int) ad.getValue());
            return dex;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 枚举字符串数据项，按 UTF-16 码元序排序后返回偏移数组；失败返回 null。 */
    private static int[] sortedStringOffsets(byte[] dex, int size, int sdataOff, int sdataN) {
        int[] offs = new int[sdataN];
        byte[][] keys = new byte[sdataN][];
        int pos = sdataOff;
        int n = 0;
        while (pos < size - 1 && n < sdataN) {
            int[] u = uleb(dex, pos, size);
            if (u == null) return null;
            int units = u[0];
            int q = u[1];
            if (units < 0 || units > MAX_STRING_UNITS) return null;
            int start = q;
            int got = 0;
            while (got < units && q < size) {
                int c = dex[q] & 0xFF;
                q += (c < 0x80) ? 1 : ((c & 0xE0) == 0xC0 ? 2 : ((c & 0xF0) == 0xE0 ? 3 : 1));
                got++;
            }
            if (q >= size || dex[q] != 0) return null;
            offs[n] = pos;
            keys[n] = mutf8Key(dex, start, q);
            n++;
            pos = q + 1;
        }
        if (n != sdataN) return null;

        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> compareKeys(keys[a], keys[b]));
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = offs[idx[i]];
        return out;
    }

    /** MUTF-8 -> UTF-16 码元大端字节串（c0 80 = U+0000），用于按码元序比较。 */
    private static byte[] mutf8Key(byte[] d, int start, int end) {
        byte[] out = new byte[(end - start) * 2 + 2];
        int o = 0;
        int i = start;
        while (i < end) {
            int c = d[i] & 0xFF;
            int unit;
            if (c < 0x80) {
                unit = c;
                i += 1;
            } else if ((c & 0xE0) == 0xC0) {
                unit = ((c & 0x1F) << 6) | (d[i + 1] & 0x3F);
                i += 2;
            } else if ((c & 0xF0) == 0xE0) {
                unit = ((c & 0x0F) << 12) | ((d[i + 1] & 0x3F) << 6) | (d[i + 2] & 0x3F);
                i += 3;
            } else {
                unit = c;
                i += 1;
            }
            out[o++] = (byte) ((unit >> 8) & 0xFF);
            out[o++] = (byte) (unit & 0xFF);
        }
        return Arrays.copyOf(out, o);
    }

    private static int compareKeys(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF, y = b[i] & 0xFF;
            if (x != y) return x - y;
        }
        return a.length - b.length;
    }

    /** 轻量结构自校验：段边界/对齐、class_data 落点。 */
    private static boolean sane(byte[] dex) {
        try {
            int size = dex.length;
            if (u32(dex, 0x20) != size) return false;
            int mapOff = u32(dex, 0x34);
            if (mapOff < HDR || mapOff >= size - 4) return false;
            int cnt = u32(dex, mapOff);
            if (cnt < 4 || cnt > 64 || mapOff + 4 + cnt * 12 > size) return false;
            int dataOff = u32(dex, 0x6C);
            for (int i = 0; i < cnt; i++) {
                int q = mapOff + 4 + i * 12;
                int t = u16(dex, q);
                int off = u32(dex, q + 8);
                if (!known(t) || off < 0 || off > size) return false;
                if (align4Required(t) && (off & 3) != 0) return false;
            }
            int cdsN = u32(dex, 0x60), cdsOff = u32(dex, 0x64);
            if (cdsN <= 0 || cdsOff <= 0 || (long) cdsOff + (long) cdsN * 32 > size) return false;
            int step = Math.max(1, cdsN / 64);
            for (int i = 0; i < cdsN; i += step) {
                int cdOff = u32(dex, cdsOff + i * 32 + 24);
                if (cdOff != 0 && (cdOff < dataOff || cdOff >= size)) return false;
            }
            int sidsN = u32(dex, 0x38), sidsOff = u32(dex, 0x3C);
            if (sidsN <= 0 || (long) sidsOff + (long) sidsN * 4 > size) return false;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static byte[] readPayload(String apkPath) throws Exception {
        try (ZipFile zf = new ZipFile(apkPath)) {
            ZipEntry best = null;
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".dex")) continue;
                if (best == null || e.getName().compareTo(best.getName()) < 0) best = e;
            }
            if (best == null) throw new UnsupportedException("APK 内没有 dex");
            long sz = best.getSize();
            if (sz <= 0 || sz > 600L * 1024 * 1024) throw new UnsupportedException("dex 尺寸异常: " + sz);
            byte[] buf = new byte[(int) sz];
            try (InputStream in = zf.getInputStream(best)) {
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                if (off != buf.length) throw new UnsupportedException("dex 读取不完整");
            }
            return buf;
        }
    }

    private static String dexName(int i) {
        return i == 0 ? "classes.dex" : "classes" + (i + 1) + ".dex";
    }

    /**
     * 按「类名属于该 App 包名」挑 Application（优先叶子类）。
     * 静态还原出的 dex 顺序与原始 classes.dex 不同，不能靠 dex 序号判断。
     */
    private static String pickByPackage(List<String[]> apps, String pkg) {
        if (apps == null || apps.isEmpty() || pkg == null || pkg.isEmpty()) return null;
        String prefix = pkg.toLowerCase() + ".";
        List<String> inPkg = new ArrayList<>();
        java.util.Set<String> supers = new java.util.HashSet<>();
        for (String[] p : apps) {
            if (p == null || p.length == 0 || p[0] == null) continue;
            String cls = normalizeClass(p[0]);
            String low = cls.toLowerCase();
            if (!low.startsWith(prefix) || !low.endsWith("application")) continue;
            inPkg.add(cls);
            if (p.length > 1 && p[1] != null) supers.add(normalizeClass(p[1]));
        }
        if (inPkg.isEmpty()) return null;
        String best = null;
        for (String c : inPkg) {
            if (supers.contains(c)) continue;      // 父基类，跳过
            if (best == null || c.length() < best.length()) best = c;
        }
        return best != null ? best : inPkg.get(0);
    }

    private static String normalizeClass(String s) {
        String r = s;
        if (r.startsWith("L")) r = r.substring(1);
        if (r.endsWith(";")) r = r.substring(0, r.length() - 1);
        return r.replace('/', '.');
    }

    private static int secSize(int[] types, int[] sizes, int t) {
        for (int i = 0; i < types.length; i++) if (types[i] == t) return sizes[i];
        return 0;
    }

    private static int secOff(int[] types, int[] offs, int t) {
        for (int i = 0; i < types.length; i++) if (types[i] == t) return offs[i];
        return 0;
    }

    private static void putSection(byte[] hdr, int[] types, int[] sizes, int[] offs,
                                   int t, int sizeField, int offField) {
        for (int i = 0; i < types.length; i++) {
            if (types[i] == t) {
                putU32(hdr, sizeField, sizes[i]);
                putU32(hdr, offField, offs[i]);
                return;
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteRecursive(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static boolean known(int t) {
        for (int k : KNOWN) if (k == t) return true;
        return false;
    }

    private static boolean align4Required(int t) {
        for (int k : ALIGN4) if (k == t) return true;
        return false;
    }

    private static int align4(int v) {
        return (v + 3) & ~3;
    }

    private static int[] uleb(byte[] d, int o, int limit) {
        int r = 0, s = 0;
        while (true) {
            if (o >= limit) return null;
            int x = d[o++] & 0xFF;
            r |= (x & 0x7F) << s;
            if ((x & 0x80) == 0) return new int[]{r, o};
            s += 7;
            if (s > 28) return null;
        }
    }

    private static int u16(byte[] d, int o) {
        return (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8);
    }

    private static int u32(byte[] d, int o) {
        return (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8)
                | ((d[o + 2] & 0xFF) << 16) | ((d[o + 3] & 0xFF) << 24);
    }

    private static void putU32(byte[] d, int o, int v) {
        d[o] = (byte) v;
        d[o + 1] = (byte) (v >>> 8);
        d[o + 2] = (byte) (v >>> 16);
        d[o + 3] = (byte) (v >>> 24);
    }

    private static byte[] slice(byte[] d, int off, int len) {
        byte[] r = new byte[len];
        System.arraycopy(d, off, r, 0, len);
        return r;
    }
}
