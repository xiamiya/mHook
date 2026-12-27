package cn.mhook.analyze;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 自解压 sh 打包器（Round-trip 回写）。
 *
 * <p>职责：读原始 sh 的「纯文本头部（加载器）」+ 新的内层二进制 → 按原结构重建 sh。
 * 不依赖 Android API（纯 Java），便于 PC 端回归验证。
 *
 * <pre>
 *   输出 sh = [头部字节(逐字节保留或替换)] + [内层载荷 gzip 压缩]
 * </pre>
 *
 * <p>关键不变量：脚本用 {@code tail -n +N "$0"} 取第 N 行起的内容当载荷。
 * 因此重建后头部必须仍以 '\n' 结尾，且 N 要等于「头部行数 + 1」——本类会自动校正 N。
 */
public class SelfExtractScriptPacker {

    /** 解析出的结构信息。 */
    public static class Info {
        /** 内层载荷在文件中的起始字节偏移；-1=未定位。 */
        public int payloadOffset = -1;
        /** tail 起始行号（1 基）；-1=未识别。 */
        public int tailLine = -1;
        /** 解压方式：gzip/xz/zstd/bzip2/lzma/zip/base64/raw。 */
        public String decompressor = null;
        /** 定位到 tail 的那一行原文。 */
        public String tailLineText = null;
        /** 头部纯文本（ISO-8859-1 视图，字节级保真）。 */
        public String headerText = null;
        /** 载荷魔数前 8 字节的十六进制。 */
        public String payloadMagic = null;
    }

    /** 打包结果。 */
    public static class Result {
        public boolean ok;
        public File outputFile;
        public String log;
    }

    // ==================== 解析 ====================

    /** 解析 sh 的自解压结构。 */
    public static Info inspect(File sh) throws IOException {
        Info info = new Info();
        byte[] head = readHead(sh, 1 << 16);
        String s = new String(head, StandardCharsets.ISO_8859_1);
        String[] lines = s.split("\n", -1);
        for (String raw : lines) {
            String ln = raw.trim();
            if (ln.length() > 400) continue;              // 二进制解码行会污染状态
            if (info.tailLine <= 0) {
                int t = parseTailLine(ln);
                if (t > 0) { info.tailLine = t; info.tailLineText = ln; }
            }
            if (info.decompressor == null) {
                String d = SelfExtractScriptAnalyzer.detectDecompressor(ln);
                if (d != null) info.decompressor = d;
            }
            if (info.tailLine > 0 && info.decompressor != null) break;
        }

        // 定位载荷偏移：优先按 tail 行号，其次按常见魔数
        if (info.tailLine > 1) {
            long off = SelfExtractScriptAnalyzer.offsetOfLine(sh, info.tailLine);
            if (off > 0 && off < sh.length()) info.payloadOffset = (int) off;
        }
        if (info.payloadOffset < 0) {
            int m = indexOfPayloadMagic(head);
            if (m > 0) info.payloadOffset = m;
        }
        if (info.payloadOffset > 0) {
            byte[] hb = readRange(sh, 0, info.payloadOffset);
            info.headerText = new String(hb, StandardCharsets.ISO_8859_1);
            byte[] mg = readRange(sh, info.payloadOffset, 8);
            info.payloadMagic = hexLower(mg);
        }
        if (info.decompressor == null) info.decompressor = "raw";
        return info;
    }

    /** 解析形如 {@code tail -n +5} 的行号；无则返回 -1。 */
    public static int parseTailLine(String line) {
        String ln = line;
        int ti = ln.indexOf("tail");
        if (ti < 0) return -1;
        int ni = ln.indexOf("-n", ti);
        if (ni < 0) return -1;
        int pi = ln.indexOf('+', ni);
        if (pi < 0) return -1;
        int i = pi + 1;
        int j = i;
        while (j < ln.length() && Character.isDigit(ln.charAt(j))) j++;
        if (j <= i) return -1;
        try {
            int v = Integer.parseInt(ln.substring(i, j));
            return v > 0 ? v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    // ==================== 重建 ====================

    /**
     * 重建 sh 字节。
     *
     * @param origSh        原始 sh（提供头部模板与结构信息）
     * @param newHeaderText 新的头部文本；null=沿用原始头部字节
     * @param newPayload    新的内层二进制（未压缩）；null=沿用原始载荷原样写回
     * @param gzipLevel     gzip 级别（当解压方式=gzip 时生效）
     * @param log           日志（可为 null）
     * @return 重建后的完整字节
     */
    public static byte[] rebuild(File origSh, String newHeaderText, byte[] newPayload,
                                 int gzipLevel, StringBuilder log) throws IOException {
        Info info = inspect(origSh);
        if (info.payloadOffset <= 0) {
            throw new IOException("未能定位内层载荷（未识别 tail -n +N，也找不到常见压缩魔数）");
        }
        if (log != null) {
            log.append("载荷偏移: 0x").append(Integer.toHexString(info.payloadOffset))
               .append("  tail行: ").append(info.tailLine)
               .append("  解压: ").append(info.decompressor).append('\n');
        }

        byte[] header;
        if (newHeaderText != null) {
            header = newHeaderText.getBytes(StandardCharsets.UTF_8);
            if (header.length == 0 || header[header.length - 1] != '\n') {
                header = concat(header, new byte[]{'\n'});
            }
        } else {
            header = readRange(origSh, 0, info.payloadOffset);
        }
        // 校正 tail -n +N：N 必须等于 头部行数 + 1
        header = fixTailLine(header);

        byte[] payloadBlob;
        if (newPayload != null) {
            String d = info.decompressor;
            if ("gzip".equals(d) || "raw".equals(d)) {
                // raw 时若原载荷其实是 gzip，也能兜住（下面按实际魔数再判一次）
                if ("raw".equals(d) && payloadStartsGzip(origSh, info.payloadOffset)) {
                    payloadBlob = gzip(newPayload, gzipLevel);
                    if (log != null) log.append("检测到原载荷为 gzip，按 gzip 重新压缩\n");
                } else if ("gzip".equals(d)) {
                    payloadBlob = gzip(newPayload, gzipLevel);
                } else {
                    payloadBlob = newPayload;
                }
            } else {
                // xz/zstd/bzip2 等：无内置编码器 → 原样写入（提示用户）
                payloadBlob = newPayload;
                if (log != null) log.append("⚠ 解压方式 ").append(d)
                        .append(" 无内置编码器，已按原始字节写入（请自行确保格式匹配）\n");
            }
            if (log != null) log.append("内层: ").append(newPayload.length).append(" B → 写入 ")
               .append(payloadBlob.length).append(" B\n");
        } else {
            payloadBlob = readRange(origSh, info.payloadOffset,
                    (int) (origSh.length() - info.payloadOffset));
            if (log != null) log.append("沿用原内层载荷 ").append(payloadBlob.length).append(" B\n");
        }

        byte[] out = concat(header, payloadBlob);
        if (log != null) {
            log.append("重建完成: ").append(out.length).append(" B（头部 ").append(header.length)
               .append(" + 载荷 ").append(payloadBlob.length).append("）\n");
        }
        return out;
    }

    /** 把头部里的 {@code tail -n +K} 改成与「头部行数+1」一致。 */
    static byte[] fixTailLine(byte[] header) {
        String s = new String(header, StandardCharsets.ISO_8859_1);
        int nl = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') nl++;
        int correct = nl + 1;                       // 载荷所在行
        String fixed = s.replaceAll("(tail\\s+-n\\s+)\\+\\d+", "$1+" + correct);
        return fixed.getBytes(StandardCharsets.ISO_8859_1);
    }

    static boolean payloadStartsGzip(File f, int off) {
        try {
            byte[] b = readRange(f, off, 3);
            return b.length >= 3 && (b[0] & 0xFF) == 0x1f && (b[1] & 0xFF) == 0x8b && (b[2] & 0xFF) == 0x08;
        } catch (Throwable t) {
            return false;
        }
    }

    /** gzip 压缩（手写 gzip 封装，Android/PC 行为一致，级别可控）。 */
    public static byte[] gzip(byte[] input, int level) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, input.length / 3 + 64));
        // --- gzip 头 ---
        out.write(0x1f); out.write(0x8b); out.write(0x08);   // magic + CM=deflate
        out.write(0x00);                                     // FLG
        out.write(0); out.write(0); out.write(0); out.write(0); // MTIME
        out.write(level == 9 ? 2 : (level == 1 ? 4 : 0));    // XFL
        out.write(0xff);                                     // OS = unknown
        // --- deflate 数据 ---
        Deflater def = new Deflater(level, true);            // nowrap=true
        try {
            def.setInput(input);
            def.finish();
            byte[] buf = new byte[65536];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n > 0) out.write(buf, 0, n);
            }
        } finally {
            def.end();
        }
        // --- gzip 尾：CRC32 + ISIZE ---
        CRC32 crc = new CRC32();
        crc.update(input);
        writeLE32(out, crc.getValue());
        writeLE32(out, input.length & 0xFFFFFFFFL);
        return out.toByteArray();
    }

    private static void writeLE32(OutputStream out, long v) throws IOException {
        out.write((int) (v & 0xFF));
        out.write((int) ((v >> 8) & 0xFF));
        out.write((int) ((v >> 16) & 0xFF));
        out.write((int) ((v >> 24) & 0xFF));
    }

    // ==================== Android 侧便捷入口 ====================

    /**
     * 打包并写文件。
     *
     * @param outFile 目标文件（调用方决定目录，例如 Download/mhook_dump/packed_xxx.sh）
     */
    public static Result packToFile(File origSh, String newHeaderText, byte[] newPayload,
                                    File outFile, int gzipLevel) {
        Result r = new Result();
        StringBuilder log = new StringBuilder();
        try {
            byte[] data = rebuild(origSh, newHeaderText, newPayload, gzipLevel, log);
            File dir = outFile.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(data);
                fos.flush();
            }
            // 让 .sh 可直接执行（外部存储可能不支持，失败忽略）
            try {
                outFile.setExecutable(true, false);
            } catch (Throwable ignored) {
            }
            log.append("✅ 已输出: ").append(outFile.getAbsolutePath()).append('\n');
            r.outputFile = outFile;
            r.ok = true;
        } catch (Throwable t) {
            log.append("❌ 打包失败: ").append(t).append('\n');
            r.ok = false;
        }
        r.log = log.toString();
        return r;
    }

    // ==================== 小工具 ====================

    static byte[] readHead(File f, int n) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(n, 1 << 16));
            byte[] buf = new byte[8192];
            int got = 0, k;
            while (got < n && (k = in.read(buf, 0, Math.min(buf.length, n - got))) != -1) {
                bos.write(buf, 0, k);
                got += k;
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    public static byte[] readRange(File f, long off, int len) throws IOException {
        if (len <= 0) return new byte[0];
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            skipFully(in, off);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(len);
            byte[] buf = new byte[65536];
            int left = len, k;
            while (left > 0 && (k = in.read(buf, 0, Math.min(buf.length, left))) != -1) {
                bos.write(buf, 0, k);
                left -= k;
            }
            return bos.toByteArray();
        }
    }

    static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) { if (in.read() < 0) break; s = 1; }
            left -= s;
        }
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    static int indexOfPayloadMagic(byte[] data) {
        int[] offs = {0};
        for (int i = 0; i < data.length - 4; i++) {
            if ((data[i] & 0xFF) == 0x1f && (data[i + 1] & 0xFF) == 0x8b && (data[i + 2] & 0xFF) == 0x08) return i; // gzip
            if ((data[i] & 0xFF) == 0xfd && data[i + 1] == '7' && data[i + 2] == 'z' && data[i + 3] == 'X') return i; // xz
            if (data[i] == 'B' && data[i + 1] == 'Z' && data[i + 2] == 'h') return i; // bzip2
            if ((data[i] & 0xFF) == 0x28 && (data[i + 1] & 0xFF) == 0xb5 && (data[i + 2] & 0xFF) == 0x2f && (data[i + 3] & 0xFF) == 0xfd) return i; // zstd
            if (data[i] == 'P' && data[i + 1] == 'K' && data[i + 2] == 3 && data[i + 3] == 4) return i; // zip
        }
        return -1;
    }

    static String hexLower(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    /** 快速判断：文件是否像自解压 sh。 */
    public static boolean looksLikeSelfExtract(File f) {
        try {
            byte[] head = readHead(f, 4096);
            if (head.length < 4 || head[0] != '#' || head[1] != '!') return false;
            String s = new String(head, StandardCharsets.ISO_8859_1);
            return s.contains("tail") || s.contains("gzip") || indexOfPayloadMagic(head) > 0;
        } catch (Throwable t) {
            return false;
        }
    }
}
