package cn.mhook.mhook.xposed.dump;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * C：深度动态分析——按运行时 ArtMethod 的 CodeItem，把壳解密后的指令(insns)「原地」回填进骨架 dex。
 * <p>
 * 适用：抽取壳把 code_item 的 insns 留空（全 0/nop），真实指令在运行时才解密，
 * 且——关键——不回写到原 dex 映射区（此时 redump 拿不到）。本类从 ArtMethod.data_ 指向的
 * 运行期 CodeItem 读取 insns，写回 dex 中对应的 code_item。
 * <p>
 * 仅在「目标 insns 全 0 且运行期 insns_size ≤ 目标 insns_size」时回填，**不改 dex 布局**，安全；
 * 依赖 ART 内部结构，任何异常静默跳过。
 */
public class CodeItemBackfiller {
    private static final String TAG = "CodeItemBackfiller";
    private static final int HDR = 0x70;

    /** 对目录内所有 *.dex 做回填，返回被回填的方法数（含重写文件）。 */
    public static int backfillDir(File dir, ClassLoader cl) {
        if (dir == null || cl == null) return 0;
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        int total = 0;
        for (File f : fs) {
            try {
                if (!f.isFile() || !f.getName().endsWith(".dex")) continue;
                byte[] d = readAll(f);
                if (d == null || d.length < HDR) continue;
                if (!isDex(d)) continue;
                int n = backfill(d, cl);
                if (n > 0) {
                    writeAll(f, d);
                    total += n;
                    Log.i(TAG, f.getName() + " backfill insns=" + n);
                }
            } catch (Throwable ignored) {
            }
        }
        return total;
    }

    private static boolean isDex(byte[] b) {
        return b != null && b.length > 8 && b[0] == 0x64 && b[1] == 0x65 && b[2] == 0x78 && b[3] == 0x0A;
    }

    /** code_item 的 insns 是否全为 0（抽取壳骨架特征）；顺带校验 offset 与长度合法。 */
    private static boolean codeInsnsAllZero(byte[] dex, int codeOff) {
        if (codeOff <= 0 || codeOff + 16 > dex.length) return false;
        int insnsSize = le32(dex, codeOff + 12);
        if (insnsSize <= 0) return false;
        long insnsOff = (long) codeOff + 16L;
        if (insnsOff + (long) insnsSize * 2L > dex.length) return false;
        for (int k = 0; k < insnsSize; k++) {
            int off = (int) insnsOff + k * 2;
            if (dex[off] != 0 || dex[off + 1] != 0) return false;
        }
        return true;
    }

    /**
     * 解析 class_data 并收集「insns 全 0」的方法（class_data 里字段区必须先跳过，之前漏跳导致从未命中）。
     * 返回 {method_idx, code_off} 成对数组；没有候选返回 null。
     */
    private static int[] collectEmptyMethods(byte[] dex, int classDataOff) {
        if (classDataOff <= 0 || classDataOff >= dex.length) return null;
        int[] p = new int[]{classDataOff};
        int sf = uleb(dex, p);
        int inf = uleb(dex, p);
        int direct = uleb(dex, p);
        int virt = uleb(dex, p);
        if (direct < 0 || virt < 0 || direct > 65536 || virt > 65536) return null;
        for (int i = 0; i < sf + inf; i++) {
            uleb(dex, p);   // field_idx_diff
            uleb(dex, p);   // access_flags
            if (p[0] >= dex.length) return null;
        }
        int[] out = new int[(direct + virt) * 2];
        int n = 0;
        for (int list = 0; list < 2; list++) {
            int cnt = list == 0 ? direct : virt;
            int base = 0;
            for (int i = 0; i < cnt; i++) {
                base += uleb(dex, p);
                uleb(dex, p);                 // access_flags
                int co = uleb(dex, p);        // 本实现里存放的就是绝对 offset
                if (p[0] > dex.length) break;
                if (co > 0 && codeInsnsAllZero(dex, co)) {
                    out[n++] = base;
                    out[n++] = co;
                }
            }
        }
        if (n == 0) return null;
        int[] r = new int[n];
        System.arraycopy(out, 0, r, 0, n);
        return r;
    }

    static int backfill(byte[] dex, ClassLoader cl) {
        if (dex == null || dex.length < HDR) return 0;
        int stringIdsOff = le32(dex, 0x3C);
        int typeIdsOff = le32(dex, 0x44);
        int methodIdsOff = le32(dex, 0x5C);
        int classDefsSize = le32(dex, 0x60);
        int classDefsOff = le32(dex, 0x64);
        if (stringIdsOff <= 0 || typeIdsOff <= 0 || methodIdsOff <= 0 || classDefsOff <= 0) return 0;

        int patched = 0;
        Map<Integer, Long> idxToCodeItem = new HashMap<>();
        for (int ci = 0; ci < classDefsSize; ci++) {
            int cd = classDefsOff + ci * 32;
            if (cd + 32 > dex.length) break;
            int classIdx = le32(dex, cd);
            int classDataOff = le32(dex, cd + 24);
            if (classDataOff <= 0) continue;
            // 先纯字节解析：只有存在 insns 全 0 方法的类才需要反射加载，否则直接跳过（整包已解密时 0 反射）
            int[] cands = collectEmptyMethods(dex, classDataOff);
            if (cands == null || cands.length == 0) continue;
            String desc = typeDesc(dex, classIdx, typeIdsOff, stringIdsOff);
            if (desc == null) continue;
            Class<?> c;
            try {
                c = Class.forName(descName(desc), false, cl);
            } catch (Throwable t) {
                continue;
            }
            idxToCodeItem.clear();
            collectRuntime(c, idxToCodeItem);
            if (idxToCodeItem.isEmpty()) continue;
            for (int k = 0; k + 1 < cands.length; k += 2) {
                patched += backfillMethod(dex, cands[k], cands[k + 1], idxToCodeItem);
            }
        }
        return patched;
    }

    private static int backfillMethod(byte[] dex, int methodIdx, int codeOff, Map<Integer, Long> map) {
        try {
            if (codeOff <= 0 || codeOff + 16 > dex.length) return 0;
            int dexInsnsSize = le32(dex, codeOff + 12);
            if (dexInsnsSize <= 0) return 0;
            int insnsOff = codeOff + 16;
            // 目标 insns 必须全 0（未被回填的骨架）
            for (int k = 0; k < dexInsnsSize; k++) {
                int off = insnsOff + k * 2;
                if (off + 2 > dex.length) return 0;
                if (dex[off] != 0 || dex[off + 1] != 0) return 0;
            }
            Long ptrObj = map.get(methodIdx);
            if (ptrObj == null || ptrObj == 0L) return 0;
            long ptr = ptrObj;
            if (!isReadable(ptr, 16)) return 0;
            int rInsnsSize = readInt(ptr + 12);
            if (rInsnsSize <= 0 || rInsnsSize > dexInsnsSize) return 0;
            if (!isReadable(ptr + 16, rInsnsSize * 2)) return 0;
            for (int k = 0; k < rInsnsSize; k++) {
                int off = insnsOff + k * 2;
                if (off + 2 > dex.length) break;
                int v = readInt(ptr + 16 + k * 2) & 0xFFFF;
                dex[off] = (byte) (v & 0xFF);
                dex[off + 1] = (byte) ((v >> 8) & 0xFF);
            }
            return 1;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---- 运行时 ArtMethod → CodeItem ----

    private static void collectRuntime(Class<?> c, Map<Integer, Long> map) {
        try {
            for (Method m : c.getDeclaredMethods()) put(map, m);
        } catch (Throwable ignored) {
        }
        try {
            for (Constructor<?> k : c.getDeclaredConstructors()) put(map, k);
        } catch (Throwable ignored) {
        }
    }

    private static Field sArtMethodField;

    private static void put(Map<Integer, Long> map, Object member) {
        try {
            if (sArtMethodField == null) {
                Class<?> k = member.getClass();
                while (k != null && sArtMethodField == null) {
                    try {
                        Field f = k.getDeclaredField("artMethod");
                        if (f.getType() == long.class) sArtMethodField = f;
                    } catch (Throwable ignored) {
                    }
                    k = k.getSuperclass();
                }
                if (sArtMethodField == null) return;
                sArtMethodField.setAccessible(true);
            }
            long am = fix(sArtMethodField.getLong(member));
            if (am == 0) return;
            if (!isReadable(am, 24)) return;
            int dexMethodIndex = readInt(am + 8);   // ArtMethod.dex_method_index_
            long data = readPtr(am + 16);           // PtrSizedFields.data_ → CodeItem*
            if (dexMethodIndex < 0 || data == 0) return;
            map.put(dexMethodIndex, data);
        } catch (Throwable ignored) {
        }
    }

    // ---- dex 辅助 ----

    private static String typeDesc(byte[] dex, int typeIdx, int typeIdsOff, int stringIdsOff) {
        try {
            int p = typeIdsOff + typeIdx * 4;
            if (p + 4 > dex.length) return null;
            int descriptorIdx = le32(dex, p);
            int sp = stringIdsOff + descriptorIdx * 4;
            if (sp + 4 > dex.length) return null;
            int dataOff = le32(dex, sp);
            int q = dataOff;
            int utf16 = uleb(dex, new int[]{q});
            int[] pp = new int[]{q};
            int len = uleb(dex, pp);
            q = pp[0];
            String s = new String(dex, q, len, "UTF-8");
            while (s.endsWith("\u0000")) s = s.substring(0, s.length() - 1);
            return s;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String descName(String desc) {
        if (desc == null || desc.length() < 3 || !desc.startsWith("L") || !desc.endsWith(";")) return desc;
        return desc.substring(1, desc.length() - 1).replace('/', '.');
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static int uleb(byte[] b, int[] p) {
        int result = 0, shift = 0, pos = p[0];
        while (pos < b.length) {
            int x = b[pos++] & 0xFF;
            result |= (x & 0x7F) << shift;
            shift += 7;
            if ((x & 0x80) == 0) break;
        }
        p[0] = pos;
        return result;
    }

    private static void skipUleb(byte[] b, int[] p) {
        uleb(b, p);
    }

    private static byte[] readAll(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeAll(File f, byte[] data) {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(data);
        } catch (Throwable ignored) {
        }
    }

    // ---- 内存读取（Unsafe + maps 可读区间校验，避免 SIGSEGV） ----

    private static Object sUnsafe;
    private static Method sGetInt;
    private static Method sGetLong;
    private static volatile long[][] sReadable;
    private static volatile long sMapsAt;

    /** 去 TBI 高位标签：Android 11+ arm64 堆指针高字节为标签，读内存前须抹掉。 */
    private static long fix(long a) {
        return a & 0x00FFFFFFFFFFFFL;
    }
    private static boolean initUnsafe() {
        if (sUnsafe != null) return true;
        try {
            Class<?> cls = Class.forName("sun.misc.Unsafe");
            Field field = cls.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            sUnsafe = field.get(null);
            sGetInt = cls.getMethod("getInt", long.class);
            sGetLong = cls.getMethod("getLong", long.class);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int readInt(long addr) {
        try {
            if (!initUnsafe()) return 0;
            return (Integer) sGetInt.invoke(sUnsafe, fix(addr));
        } catch (Throwable t) {
            return 0;
        }
    }

    private static long readPtr(long addr) {
        try {
            if (!initUnsafe()) return 0;
            return fix((Long) sGetLong.invoke(sUnsafe, fix(addr)));
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void loadMaps() {
        java.util.List<long[]> list = new java.util.ArrayList<>();
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/maps"), 32 * 1024);
            String line;
            while ((line = r.readLine()) != null) {
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                String range = line.substring(0, sp);
                int dash = range.indexOf('-');
                if (dash <= 0) continue;
                String perm = line.length() > sp + 1 ? line.substring(sp + 1, Math.min(sp + 5, line.length())) : "";
                if (perm.isEmpty() || perm.charAt(0) != 'r') continue;
                try {
                    long a = Long.parseLong(range.substring(0, dash), 16);
                    long b = Long.parseLong(range.substring(dash + 1), 16);
                    list.add(new long[]{a, b});
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (r != null) r.close();
            } catch (Throwable ignored) {
            }
        }
        sReadable = list.toArray(new long[0][]);
        sMapsAt = System.currentTimeMillis();
    }

    private static boolean isReadable(long addr, int len) {
        if (addr <= 0 || len < 0) return false;
        long[][] m = sReadable;
        if (m == null || System.currentTimeMillis() - sMapsAt > 5000) {
            loadMaps();
            m = sReadable;
        }
        if (m == null) return false;
        long end = addr + len;
        for (long[] rg : m) {
            if (addr >= rg[0] && end <= rg[1]) return true;
        }
        return false;
    }
}
