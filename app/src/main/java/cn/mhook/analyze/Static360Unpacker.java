package cn.mhook.analyze;

import org.tukaani.xz.LZMAInputStream;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Adler32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import cn.mhook.npatch.DexScanner;

/**
 * 360 加固「静态还原」核心（纯静态：只解析文件，不执行被加固代码）。
 *
 * 链路：APK(壳 classes.dex) -> qh 容器 -> raw_config -> make_key -> 每条 record
 *       -> RC4(改动版) -> LZMA1/原始 -> 异或 DEX 头 -> 修补 SHA1/Adler32 -> 真实 DEX
 *
 * 说明：本类只产出真实 DEX（不还原真实 SO），输出对齐沙箱脱壳（一个 zip，内含 classes*.dex）。
 */
public final class Static360Unpacker {

    public static final class Result {
        public final List<String> names = new ArrayList<>();
        public final List<byte[]> dexes = new ArrayList<>();
        public final List<String> modes = new ArrayList<>();
    }

    private Static360Unpacker() {
    }

    // 独立、可靠的 360 判定：APK 内出现 libjiagu / libjgdtc (lib/ 或 assets/) 即判为 360 加固。
    public static boolean is360Apk(String apkPath) {
        try (ZipFile zf = new ZipFile(apkPath)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                String b = n.substring(n.lastIndexOf('/') + 1).toLowerCase();
                if (b.contains("libjiagu") || b.contains("libjgdtc")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 只做 DEX 还原；输入 apk 路径，返回真实 DEX 列表。 */
    public static Result unpack(String apkPath) throws Exception {
        byte[] shell = readShellDex(apkPath);
        Result result = new Result();

        int mapOff = u32(shell, 0x34);
        int mapCount = u32(shell, mapOff);
        int logicalEnd = align4(mapOff + 4 + mapCount * 12);

        byte[] header = slice(shell, logicalEnd, 12);
        if (header[0] != 'q' || header[1] != 'h') {
            throw new UnsupportedException("壳 DEX 逻辑尾部没有 qh 容器（非当前支持的 360 版本）");
        }
        int metadataStart = logicalEnd + 12;
        byte[] tail = slice(shell, metadataStart, shell.length - metadataStart);

        // config 的异或掩码随版本变化：新版 0xC6（10 2b 二进制块），早期 0x52（pk 文本块）
        byte[] rawConfig = null;
        int markerEnd = -1;
        int configMask = 0;
        for (int m : CONFIG_MASKS) {
            byte[] dec = xorBytes(tail, m);
            int end = rawConfigEnd(dec);
            if (end <= 0) end = pkConfigEnd(dec);
            if (end > 0 && end <= tail.length) {
                markerEnd = end;
                configMask = m;
                rawConfig = slice(shell, metadataStart, end);
                break;
            }
        }
        if (rawConfig == null) {
            throw new UnsupportedException("未识别 360 config 格式（qh 载荷既非 0xC6/10 2b 也非 0x52/pk）");
        }

        int cursor = metadataStart + markerEnd;
        int blockCount = u32(shell, cursor);
        cursor += 4;
        if (blockCount <= 0 || blockCount > 256) {
            throw new IllegalStateException("DEX 记录数异常: " + blockCount);
        }

        // 先收集记录表，便于用首条记录探测密钥 seed
        int[] bodyOff = new int[blockCount];
        int[] recLen = new int[blockCount];
        int[] encLen = new int[blockCount];
        for (int i = 0; i < blockCount; i++) {
            recLen[i] = u32(shell, cursor);
            encLen[i] = u32(shell, cursor + 4);
            cursor += 8;
            bodyOff[i] = cursor;
            if (recLen[i] < 4 || encLen[i] > recLen[i] - 4) {
                throw new IllegalStateException("DEX 记录 " + (i + 1) + " 长度无效");
            }
            cursor += recLen[i] - 4;
        }

        byte[] probeBody = slice(shell, bodyOff[0], recLen[0] - 4);
        byte[] probeEnc = slice(probeBody, 0, encLen[0]);
        int probeHeadLen = Math.min(probeEnc.length, 16);

        // 360 各版本 makeKey 的 seed 不同（已知 222/171），用首条记录的信封头判定
        byte[] key = null;
        int mask = 0;
        int seed = 222;
        for (int s = 0; s < 256 && key == null; s++) {
            byte[] kf = makeKey(rawConfig, s, 0);
            byte[] k = slice(kf, 0, 16);
            int mk = kf[16] & 0xFF;
            for (int[] v : RC4_VARIANTS) {
                byte[] pre = rc4Prga(slice(probeEnc, 0, probeHeadLen), k, v[0], v[1], v[2], v[3]);
                if (isLzmaPrefix(pre, probeEnc.length) || isZstdPrefix(pre)) {
                    key = k;
                    mask = mk;
                    seed = s;
                    break;
                }
            }
        }
        if (key == null) {
            byte[] kf = makeKey(rawConfig, 222, 0);
            key = slice(kf, 0, 16);
            mask = kf[16] & 0xFF;
            seed = 222;
        }

        android.util.Log.e("s360", "logicalEnd=0x" + Integer.toHexString(logicalEnd)
                + " markerEnd=" + markerEnd + " configMask=0x" + Integer.toHexString(configMask)
                + " rawConfig.len=" + rawConfig.length + " rawConfig[:16]=" + hex(rawConfig, 16)
                + " key=" + hex(key, 16) + " seed=" + seed + " blockCount=" + blockCount);

        for (int index = 1; index <= blockCount; index++) {
            int recordLength = recLen[index - 1];
            int encryptedLength = encLen[index - 1];
            byte[] body = slice(shell, bodyOff[index - 1], recordLength - 4);
            byte[] enc = slice(body, 0, encryptedLength);
            byte[] recTail = slice(body, encryptedLength, body.length - encryptedLength);
            byte[] plain = null;
            String mode = null;
            // 两个变种：旧(i+=2,j+=s[i]+1,i0=3,j0=5) / 新(i+=1,j+=s[i],i0=j0=0)
            for (int[] v : RC4_VARIANTS) {
                byte[] envelope = rc4Prga(enc, key, v[0], v[1], v[2], v[3]);
                String tag = "RC4(" + v[0] + "," + v[1] + "," + v[2] + "," + v[3] + ")";
                try {
                    if (isLzmaEnvelope(envelope)) {
                        byte[] p = xorDexHeader(concat(decodeLzmaEnvelope(envelope), recTail), mask);
                        if (isValidDexHeader(p)) {
                            plain = p;
                            mode = tag + "+LZMA";
                            break;
                        }
                    } else if (envelope.length >= 4 && (envelope[0] & 0xFF) == 0x28 && (envelope[1] & 0xFF) == 0xB5
                            && (envelope[2] & 0xFF) == 0x2F && (envelope[3] & 0xFF) == 0xFD) {
                        byte[] p = xorDexHeader(concat(zstdDecompress(envelope), recTail), mask);
                        if (isValidDexHeader(p)) {
                            plain = p;
                            mode = tag + "+ZSTD";
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (plain == null) {
                // 原始（未压缩）分支：字符串段用对应变体的 RC4
                for (int[] v : RC4_VARIANTS) {
                    byte[] p = xorDexHeader(concat(enc, recTail), mask);
                    p = decryptStringSpan(p, key, v[0], v[1], v[2], v[3]);
                    if (isValidDexHeader(p)) {
                        plain = p;
                        mode = "raw+string-RC4(" + v[0] + "," + v[1] + "," + v[2] + "," + v[3] + ")";
                        break;
                    }
                }
            }
            if (plain == null) {
                throw new UnsupportedException("DEX 记录 " + index
                        + " 未能解出（configMask=0x" + Integer.toHexString(configMask)
                        + " seed=" + seed + "）：该 360 变种的载荷算法尚未适配");
            }
            android.util.Log.e("s360", "rec" + index + " recordLength=" + recordLength
                    + " encLen=" + encryptedLength + " tail=" + recTail.length + " mode=" + mode);
            plain = repairDex(plain);
            // 命名对齐沙箱脱壳：第 1 个叫 classes.dex，其余 classesN.dex
            result.names.add(index == 1 ? "classes.dex" : ("classes" + index + ".dex"));
            result.dexes.add(plain);
            result.modes.add(mode);
        }
        return result;
    }

    /** 该 360 变种的容器/载荷格式不在当前静态还原能力内。 */
    public static final class UnsupportedException extends IllegalStateException {
        public UnsupportedException(String message) {
            super(message);
        }
    }

    /**
     * 生成与沙箱脱壳一致的 zip：classes.dex/classesN.dex + real_app.txt + dump_log.txt。
     * real_app.txt 用 DexScanner 静态从真实 DEX 中挑出真实 Application 类名。
     */
    public static File buildSandboxZip(Context ctx, String apkPath, String pkg, StringBuilder log)
            throws Exception {
        Result r = unpack(apkPath);
        if (log != null) {
            for (int i = 0; i < r.dexes.size(); i++) {
                log.append("[沙箱] dump ").append(r.names.get(i))
                        .append(" (").append(r.dexes.get(i).length).append(") ").append(r.modes.get(i)).append('\n');
            }
        }

        // 静态挑真实 Application
        String realApp = "";
        File tmpDir = new File(ctx.getCacheDir(), "s360_" + System.currentTimeMillis());
        tmpDir.mkdirs();
        try {
            List<File> dexFiles = new ArrayList<>();
            for (int i = 0; i < r.dexes.size(); i++) {
                File f = new File(tmpDir, r.names.get(i));
                try (FileOutputStream fo = new FileOutputStream(f)) {
                    fo.write(r.dexes.get(i));
                }
                dexFiles.add(f);
            }
            try {
                List<String[]> apps = DexScanner.findApplicationHierarchy(dexFiles);
                if (log != null) {
                    log.append("[沙箱] Application 候选: ").append(apps.size()).append('\n');
                }
                realApp = DexScanner.pickRealApplication(apps, null, pkg);
            } catch (Throwable t) {
                if (log != null) log.append("[沙箱] real_app 解析失败: ").append(t).append('\n');
            }
        } finally {
            deleteRecursive(tmpDir);
        }
        if (realApp == null || realApp.isEmpty()) {
            // 无自定义 Application（如主题魔盒）：留空，脱修引擎会用系统默认 android.app.Application
            realApp = "";
        }
        if (log != null) log.append("[沙箱] real_app = ").append(realApp).append('\n');

        File zip = new File(ctx.getCacheDir(),
                "sandbox_dump_" + pkg + "_" + System.currentTimeMillis() + ".zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            for (int i = 0; i < r.dexes.size(); i++) {
                zos.putNextEntry(new ZipEntry(r.names.get(i)));
                zos.write(r.dexes.get(i));
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry("real_app.txt"));
            zos.write(realApp.getBytes("UTF-8"));
            zos.closeEntry();
            if (log != null) {
                zos.putNextEntry(new ZipEntry("dump_log.txt"));
                zos.write(log.toString().getBytes("UTF-8"));
                zos.closeEntry();
            }
        }
        return zip;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteRecursive(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** 打包成 zip（对齐沙箱脱壳：zip 内含 classes*.dex）。 */
    public static void writeZip(Result r, ZipOutputStream zos) throws Exception {
        for (int i = 0; i < r.dexes.size(); i++) {
            zos.putNextEntry(new ZipEntry(r.names.get(i)));
            zos.write(r.dexes.get(i));
            zos.closeEntry();
        }
    }

    // ------------------------------------------------------------------
    private static byte[] readShellDex(String apkPath) throws Exception {
        try (ZipFile zf = new ZipFile(apkPath)) {
            ZipEntry e = zf.getEntry("classes.dex");
            if (e == null) {
                throw new IllegalStateException("APK 根目录没有 classes.dex");
            }
            try (InputStream in = zf.getInputStream(e)) {
                return readAll(in);
            }
        }
    }

    // ===== qh 容器 =====
    // config 异或掩码：新版 0xC6（10 2b 二进制块），早期 0x52（pk 文本块）
    private static final int[] CONFIG_MASKS = {0xC6, 0x52};

    private static byte[] xorBytes(byte[] data, int mask) {
        byte[] out = new byte[data.length];
        for (int i = 0; i < data.length; i++) out[i] = (byte) (data[i] ^ mask);
        return out;
    }

    /** 早期 360 的 config：连续 "pk" + u16 + u32 keyLen + u32 valLen + key + val。 */
    private static int pkConfigEnd(byte[] decoded) {
        int pos = 0, blocks = 0;
        while (pos + 12 <= decoded.length) {
            if (!(decoded[pos] == 'p' && decoded[pos + 1] == 'k')) break;
            int keyLen = u32(decoded, pos + 4);
            int valLen = u32(decoded, pos + 8);
            if (keyLen < 0 || valLen < 0) break;
            long next = (long) pos + 12 + keyLen + valLen;
            if (next > decoded.length) break;
            pos = (int) next;
            blocks++;
        }
        return blocks > 0 ? pos : -1;
    }

    /** 用前 16 字节快速判断是否 LZMA 信封（packed_len 必须等于剩余长度）。 */
    private static boolean isLzmaPrefix(byte[] pre, int totalLen) {
        if (pre.length < 13 || (pre[0] & 0xFF) >= 225) return false;
        long outLen = u32(pre, 5) & 0xFFFFFFFFL;
        long packed = u32(pre, 9) & 0xFFFFFFFFL;
        return outLen >= 0x70 && outLen <= 64L * 1024 * 1024 && packed == (totalLen - 13L);
    }

    private static boolean isZstdPrefix(byte[] pre) {
        return pre.length >= 4 && (pre[0] & 0xFF) == 0x28 && (pre[1] & 0xFF) == 0xB5
                && (pre[2] & 0xFF) == 0x2F && (pre[3] & 0xFF) == 0xFD;
    }

    private static int valueLength(int encoded) {
        if (encoded >= 0x60 && encoded <= 0x6F) return encoded ^ 0x40;
        if (encoded >= 0x70 && encoded <= 0x7F) return encoded ^ 0x60;
        return encoded;
    }

    private static int rawConfigEnd(byte[] decoded) {
        int last = -1;
        int limit = Math.max(0, decoded.length - 11);
        for (int pos = 0; pos < limit; pos++) {
            if (!(decoded[pos] == 0x10 && decoded[pos + 1] == 0x2B
                    && decoded[pos + 2] == 0x00 && decoded[pos + 3] == 0x00)) {
                continue;
            }
            int keyLen = u32(decoded, pos + 4);
            int valLen = valueLength(u32(decoded, pos + 8));
            long end = (long) pos + 12 + keyLen + valLen;
            if (end <= decoded.length) {
                last = (int) end;
            }
        }
        return last;
    }

    private static byte[] makeKey(byte[] raw, int seed0, int flag) {
        byte[] output = new byte[16];
        int rolling = 2;
        for (int i = 0; i < raw.length; i++) {
            int value = raw[i] & 0xFF;
            output[i % 16] = (byte) value;
            rolling = (rolling * 31 + value) & 0xFF;
        }
        int seed = seed0;
        int accumulator = 2 * raw.length;
        for (int index = 0; index < raw.length; index++) {
            int value = raw[index] & 0xFF;
            int slot = index % 16;
            int old = output[slot] & 0xFF;
            int mix = ((value ^ index) ^ ((accumulator * 5) & 0xFF)) & 0xFF;
            int low = (old & 0x0F) ^ rolling;
            int high = ((old >> 4) & 0x0F) ^ rolling;
            output[slot] = (byte) (((rolling ^ seed) ^ (low | high)) & 0xFF);
            seed = (int) ((seed ^ (mix ^ (accumulator + rolling + raw.length + flag))) & 0xFFFFFFFFL);
            accumulator += 1;
        }
        // 返回 17 字节：前 16 为 key，末字节为 seed 低字节
        byte[] key = new byte[17];
        System.arraycopy(output, 0, key, 0, 16);
        key[16] = (byte) (seed & 0xFF);
        return key;
    }

    // ===== RC4（改动版：i+=2, j+=state[i]+1）=====
    private static int[] rc4Ksa(byte[] key) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) s[i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xFF)) & 0xFF;
            int t = s[i]; s[i] = s[j]; s[j] = t;
        }
        return s;
    }

    // ===== RC4 变体 =====
    // (di, add, i0, j0)：旧变种(i+=2, j+=s[i]+1, i0=3, j0=5) / 新变种(i+=1, j+=s[i], i0=0, j0=0)
    private static final int[][] RC4_VARIANTS = {{2, 1, 3, 5}, {1, 0, 0, 0}};

    private static byte[] rc4x(byte[] data, byte[] key) {
        return rc4Prga(data, key, 2, 1, 3, 5);
    }

    private static byte[] rc4Prga(byte[] data, byte[] key, int di, int add, int i0, int j0) {
        int[] s = rc4Ksa(key);
        byte[] out = new byte[data.length];
        int i = i0, j = j0;
        for (int n = 0; n < data.length; n++) {
            i = (i + di) & 0xFF;
            j = (j + s[i] + add) & 0xFF;
            int t = s[i]; s[i] = s[j]; s[j] = t;
            out[n] = (byte) ((data[n] & 0xFF) ^ s[(s[i] + s[j]) & 0xFF]);
        }
        return out;
    }

    private static byte[] rc4xWithState(byte[] data, int[] initial, int i, int j) {
        int[] s = initial.clone();
        byte[] out = new byte[data.length];
        for (int n = 0; n < data.length; n++) {
            i = (i + 2) & 0xFF;
            j = (j + s[i] + 1) & 0xFF;
            int t = s[i]; s[i] = s[j]; s[j] = t;
            out[n] = (byte) ((data[n] & 0xFF) ^ s[(s[i] + s[j]) & 0xFF]);
        }
        return out;
    }

    // ===== DEX 后处理 =====
    private static boolean isLzmaEnvelope(byte[] d) {
        if (d.length < 13) return false;
        long outputLen = u32(d, 5) & 0xFFFFFFFFL;
        long packedLen = u32(d, 9) & 0xFFFFFFFFL;
        return (d[0] & 0xFF) < 225 && outputLen >= 0x70 && outputLen <= (128L << 20)
                && packedLen == (d.length - 13);
    }

    private static boolean isValidDexHeader(byte[] d) {
        if (d == null || d.length < 0x70) return false;
        if (d[0] != 'd' || d[1] != 'e' || d[2] != 'x' || d[3] != '\n') return false;
        if (u32(d, 0x20) != d.length) return false;
        if (u32(d, 0x24) != 0x70) return false;
        return u32(d, 0x28) == 0x12345678;
    }

    private static byte[] decodeLzmaEnvelope(byte[] d) throws Exception {
        byte props = d[0];
        int dictSize = u32(d, 1);
        long outLen = u32(d, 5) & 0xFFFFFFFFL;
        byte[] payload = slice(d, 13, d.length - 13);
        try (InputStream in = new LZMAInputStream(new ByteArrayInputStream(payload), outLen, props, dictSize)) {
            return readAll(in);
        }
    }

    private static byte[] zstdDecompress(byte[] d) throws Exception {
        // 通过内嵌 Python(Chaquopy) 的 zstandard 解压（与 zstd 官方实现一致，适配各种帧）
        if (!com.chaquo.python.Python.isStarted()) {
            throw new IllegalStateException("内嵌 Python 未启动");
        }
        com.chaquo.python.PyObject mod = com.chaquo.python.Python.getInstance().getModule("mhook_deflate");
        byte[] out = mod.callAttr("zstd_decompress", d).toJava(byte[].class);
        if (out == null || out.length == 0) {
            throw new IllegalStateException("zstd 解压失败");
        }
        return out;
    }

    private static byte[] xorDexHeader(byte[] data, int mask) {
        byte[] out = data.clone();
        int n = Math.min(0x70, out.length);
        for (int i = 0; i < n; i++) out[i] ^= (byte) (mask & 0xFF);
        return out;
    }

    private static byte[] decryptStringSpan(byte[] dex, byte[] key, int di, int add, int i0, int j0) {
        int count = u32(dex, 0x38);
        int table = u32(dex, 0x3C);
        if (count < 2) return dex;
        int first = u32(dex, table);
        int last = u32(dex, table + 4 * (count - 1));
        if (last < first || first < 0 || last > dex.length) return dex;
        byte[] span = rc4Prga(slice(dex, first, last - first), key, di, add, i0, j0);
        return concat(concat(slice(dex, 0, first), span), slice(dex, last, dex.length - last));
    }

    private static byte[] repairDex(byte[] dex) throws Exception {
        byte[] out = dex.clone();
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        md.update(out, 32, out.length - 32);
        byte[] sha1 = md.digest();
        System.arraycopy(sha1, 0, out, 12, 20);
        Adler32 ad = new Adler32();
        ad.update(out, 12, out.length - 12);
        writeU32(out, 8, (int) ad.getValue());
        return out;
    }

    // ===== 小工具 =====
    private static int u32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static String hex(byte[] b, int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(n, b.length); i++) {
            s.append(String.format("%02x", b[i] & 0xFF));
        }
        return s.toString();
    }

    private static void writeU32(byte[] b, int o, int v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }

    private static int align4(int v) {
        return (v + 3) & ~3;
    }

    private static byte[] slice(byte[] b, int off, int len) {
        if (off < 0 || len < 0 || off + len > b.length) {
            throw new IllegalArgumentException("越界 off=" + off + " len=" + len + " total=" + b.length);
        }
        byte[] out = new byte[len];
        System.arraycopy(b, off, out, 0, len);
        return out;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) != -1; ) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
