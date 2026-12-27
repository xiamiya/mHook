package cn.mhook.npatch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Native 签名/完整性校验绕过：
 * 扫描 APK 内 lib/*.so 的 ELF 动态符号表，把「校验函数」patch 成 mov w0,#0; ret（始终返回"通过"）。
 * 目标符号：C++ 混淆命名的签名校验入口（如 _Z4sameP7_JNIEnv），这类函数返回 0=通过、非 0=失败。
 * 覆盖 static 校验中和/Java AntiTamperPatch 处理不到的 native 硬编码签名比较（如 libnative-lib.so 的 same()）。
 */
public class NativeCheckPatch {

    // aarch64 little-endian: mov w0,#0 (0x52800000) ; ret (0xd65f03c0)
    private static final byte[] PATCH = {(byte) 0x00, (byte) 0x00, (byte) 0x80, (byte) 0x52,
            (byte) 0xc0, (byte) 0x03, (byte) 0x5f, (byte) 0xd6};

    /** 目标符号名模式：含 JNIEnv 的签名/校验入口。 */
    private static final String[] SYM_MARKERS = {"same", "signcheck", "genuine", "isgenuine", "check"};

    /**
     * 处理 APK：对 lib/*.so 做 native 校验绕过 patch，重写 APK。
     * @return 被 patch 的 so 数量
     */
    public static int patchApk(File inApk, File outApk) throws IOException {
        int total = 0;
        try (ZipFile zip = new ZipFile(inApk);
             ZipOutputStream zout = new ZipOutputStream(new FileOutputStream(outApk))) {
            byte[] buf = new byte[65536];
            for (var e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry ze = e.nextElement();
                String name = ze.getName();
                String lower = name.toLowerCase();
                byte[] data = null;
                if (lower.startsWith("lib/") && lower.endsWith(".so")) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    try (InputStream is = zip.getInputStream(ze)) {
                        int n;
                        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                    }
                    try {
                        byte[] soBytes = bos.toByteArray();
                        int patched = patchSo(soBytes);
                        if (patched > 0) {
                            data = soBytes;
                            total += patched;
                        }
                    } catch (Throwable t) {
                        // patch 失败保留原始 so
                    }
                }
                ZipEntry ne = new ZipEntry(name);
                if (data != null) {
                    ne.setMethod(ZipEntry.DEFLATED);
                } else if (ze.getMethod() == ZipEntry.STORED) {
                    ne.setMethod(ZipEntry.STORED);
                    ne.setSize(ze.getSize());
                    ne.setCompressedSize(ze.getCompressedSize());
                    ne.setCrc(ze.getCrc());
                } else {
                    ne.setMethod(ZipEntry.DEFLATED);
                }
                zout.putNextEntry(ne);
                if (data != null) {
                    zout.write(data);
                } else {
                    try (InputStream is = zip.getInputStream(ze)) {
                        int n;
                        while ((n = is.read(buf)) != -1) zout.write(buf, 0, n);
                    }
                }
                zout.closeEntry();
            }
        }
        return total;
    }

    /** patch 单个 so 字节数组，返回 patch 的函数数；失败抛异常。 */
    static int patchSo(byte[] so) throws IOException {
        int count = 0;
        if (so.length < 64) return 0;
        // ELF64 头
        if (so[0] != 0x7f || so[1] != 'E' || so[2] != 'L' || so[3] != 'F') return 0;
        if (so[4] != 2) return 0; // 仅 64 位
        int e_shoff = le32(so, 0x28) | (le32(so, 0x2C) << 32);
        int e_shentsize = le16(so, 0x3A);
        int e_shnum = le16(so, 0x3C);
        int e_shstrndx = le16(so, 0x3E);
        if (e_shoff <= 0 || e_shentsize < 64 || e_shnum <= 0 || e_shstrndx >= e_shnum) return 0;

        int shstrOff = -1, shstrSize = 0;
        List<int[]> sections = new ArrayList<>(); // {sh_type, sh_offset, sh_size, sh_entsize, sh_link}
        for (int i = 0; i < e_shnum; i++) {
            int base = e_shoff + i * e_shentsize;
            if (base + 64 > so.length) break;
            int type = le32(so, base + 4);
            int off = le32(so, base + 24) | (le32(so, base + 28) << 32);
            int size = le32(so, base + 32) | (le32(so, base + 36) << 32);
            int entsize = le32(so, base + 56) | (le32(so, base + 60) << 32);
            int link = le32(so, base + 40);
            sections.add(new int[]{type, off, size, entsize, link});
            if (i == e_shstrndx) { shstrOff = off; shstrSize = size; }
        }
        if (shstrOff < 0) return 0;

        // 找 .dynsym / .dynstr（动态符号表，strip 后仍有）
        int dynsymIdx = -1, dynstrIdx = -1;
        for (int i = 0; i < sections.size(); i++) {
            int[] s = sections.get(i);
            if (s[0] == 11) { // SHT_DYNSYM
                // 读名字
                int nameOff = le32(so, e_shoff + i * e_shentsize);
                String nm = readCString(so, shstrOff + nameOff, shstrOff + shstrSize);
                if (".dynsym".equals(nm)) dynsymIdx = i;
            } else if (s[0] == 3) { // SHT_STRTAB
                int nameOff = le32(so, e_shoff + i * e_shentsize);
                String nm = readCString(so, shstrOff + nameOff, shstrOff + shstrSize);
                if (".dynstr".equals(nm)) dynstrIdx = i;
            }
        }
        if (dynsymIdx < 0 || dynstrIdx < 0) return 0;
        int[] ds = sections.get(dynsymIdx);
        int[] dstr = sections.get(dynstrIdx);
        int symOff = ds[1], symSize = ds[2], symEnt = ds[3];
        int strOff = dstr[1], strSize = dstr[2];
        if (symEnt < 24) symEnt = 24;
        int n = symSize / symEnt;
        for (int i = 0; i < n; i++) {
            int base = symOff + i * symEnt;
            if (base + 24 > so.length) break;
            int stName = le32(so, base);
            long stValue = le32(so, base + 8) | ((long) le32(so, base + 12) << 32);
            long stSize = le32(so, base + 16) | ((long) le32(so, base + 20) << 32);
            if (stName <= 0 || stName >= strSize) continue;
            if (stValue <= 0 || stValue + PATCH.length > so.length) continue;
            String name = readCString(so, strOff + stName, strOff + strSize);
            if (name == null || name.isEmpty()) continue;
            if (!looksLikeCheckFunc(name)) continue;
            // patch
            System.arraycopy(PATCH, 0, so, (int) stValue, PATCH.length);
            count++;
        }
        return count;
    }

    private static boolean looksLikeCheckFunc(String sym) {
        String l = sym.toLowerCase();
        // 要求含 JNIEnv（C++ itanium mangled: _Z4xxxP7_JNIEnv 或 demangled 含 JNIEnv）
        if (!l.contains("jni")) return false;
        for (String m : SYM_MARKERS) {
            if (l.contains(m)) return true;
        }
        return false;
    }

    private static String readCString(byte[] b, int off, int end) {
        if (off < 0 || off >= b.length) return null;
        int e = off;
        while (e < end && e < b.length && b[e] != 0) e++;
        if (e > end) e = end;
        if (e <= off) return "";
        return new String(b, off, e - off, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static int le16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static int le32(byte[] b, int o) {
        if (o + 4 > b.length) return 0;
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }
}
