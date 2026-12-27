package cn.mhook.analyze;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 「自解压脚本 / 内层二进制」静态分析器。
 *
 * <p>针对手机上的自解压 sh 脚本（外层负责解压加载、内层二进制负责核心逻辑）：
 * <pre>
 *   #!/system/bin/sh
 *   T="${TMPDIR:-/data/local/tmp}/gz$$"
 *   tail -n +5 &lt;"$0" | gzip -cd &gt; "$T" &amp;&amp; chmod 777 "$T" &amp;&amp; "$T" "$@"
 *   ...（第 5 行起为压缩载荷）...
 * </pre>
 * 解析脚本头 → 定位载荷行 → 按声明解压（gzip/zlib/deflate/zip）→ 识别并分析内层
 * （ELF 头/依赖/能力指纹/嵌套层），对无法内置解码的格式（xz/bzip2/zstd）做识别+报告。
 *
 * <p>纯 Java 实现，不依赖第三方库。
 */
public class SelfExtractScriptAnalyzer {

    public interface Log { void log(String s); }

    private static void log(Log l, String s) { if (l != null) l.log(s); }

    public static class Result {
        public String report;
        public File exportDir;
        /** 还原出的最内层载荷文件（可能为 null）。 */
        public File innerPayload;
    }

    private static final long MAX_OUTPUT = 600L * 1024 * 1024;   // 单个解压产物上限
    private static final int MAX_DEPTH = 6;                      // 嵌套解压层数上限
    private static final int SCAN_LIMIT = 48 * 1024 * 1024;      // 字符串指纹扫描上限

    // ---------------------------------------------------------------- 入口

    public static Result analyze(File input, File workDir, Log logger) throws Exception {
        Result r = new Result();
        StringBuilder rep = new StringBuilder();
        File exportDir = new File(workDir, "extracted");
        if (exportDir.exists()) deleteRecursive(exportDir);
        exportDir.mkdirs();
        r.exportDir = exportDir;

        rep.append("文件：").append(input.getName()).append('\n');
        rep.append("大小：").append(fmtSize(input.length())).append('\n');
        rep.append('\n');

        byte[] head = readHead(input, 4096);
        String kind = kindOf(head);

        if (isShellScript(head)) {
            // 外层：自解压脚本（加载器）
            rep.append("【外层】shell 脚本（自解压加载器）\n");
            analyzeScript(input, exportDir, rep, logger, 0, r);
        } else {
            // 直接就是二进制
            analyzeBinary(input, exportDir, rep, logger, 0, r, kind);
        }

        r.report = rep.toString();
        return r;
    }

    // ------------------------------------------------------- 脚本头解析

    private static void analyzeScript(File script, File exportDir, StringBuilder rep, Log logger,
                                      int depth, Result r) throws Exception {
        byte[] head = readHead(script, 8192);
        String text = new String(head, StandardCharsets.ISO_8859_1);
        // 逐行（保留 \n）
        String[] lines = text.split("\n", -1);
        String shebang = lines.length > 0 ? lines[0].trim() : "";
        rep.append("  shebang : ").append(shebang).append('\n');

        int tailLine = -1;
        String decomp = null;
        String outHint = null;
        for (String raw : lines) {
            String ln = raw.trim();
            if (ln.isEmpty() || ln.startsWith("#!")) continue;
            // 只扫脚本头（载荷是二进制，其 ISO-8859-1 解码行会污染状态）
            if (ln.length() > 400) continue;
            if (ln.contains("tail") && ln.contains("-n")) {
                int plus = ln.indexOf('+');
                if (plus < 0) plus = ln.indexOf('+', ln.indexOf("-n"));
                if (plus < 0) {
                    // tail -n N 形式（无 +）不适用于自解压，跳过
                    continue;
                }
                int i = plus + 1;
                int j = i;
                while (j < ln.length() && Character.isDigit(ln.charAt(j))) j++;
                if (j > i) tailLine = Integer.parseInt(ln.substring(i, j));
            }
            String d = detectDecompressor(ln);
            if (d != null && decomp == null) { decomp = d; outHint = ln; }
            if (tailLine > 0 && decomp != null) break;
        }
        if (tailLine <= 0) {
            rep.append("  未发现 `tail -n +N` 载荷定位语句，按普通脚本处理\n");
            return;
        }
        if (decomp == null) {
            rep.append("  载荷定位：tail -n +").append(tailLine).append("（未识别解压命令）\n");
            decomp = "unknown";
        } else {
            rep.append("  载荷定位：tail -n +").append(tailLine).append('\n');
            rep.append("  解压命令：").append(decomp).append('\n');
        }
        if (outHint != null && outHint.length() < 300) {
            rep.append("  装载语句：").append(outHint).append('\n');
        }

        long off = offsetOfLine(script, tailLine);
        if (off < 0) {
            rep.append("  ⚠ 载荷起始偏移计算失败（脚本行数不足）\n");
            return;
        }
        rep.append("  载荷偏移：0x").append(Long.toHexString(off)).append('\n');
        byte[] payloadHead = readAt(script, off, 8);
        rep.append("  载荷魔数：").append(hex(payloadHead)).append("  (").append(kindOf(payloadHead)).append(")\n\n");

        // 解压
        File out = new File(exportDir, "layer" + depth + "_payload.bin");
        boolean ok = decompressToFile(script, off, decomp, out, logger);
        if (!ok) {
            rep.append("  ⚠ 未能解出载荷（格式：").append(decomp).append("）\n");
            if ("xz".equals(decomp) || "bzip2".equals(decomp) || "zstd".equals(decomp) || "lzma".equals(decomp)) {
                rep.append("  （mHook 内置解码器不含 ").append(decomp)
                   .append("；可用外部工具解压，或用内置 gzip/deflate 范围）\n");
            }
            return;
        }
        rep.append("  已还原内层载荷：").append(out.getName())
           .append("（").append(fmtSize(out.length())).append("）\n\n");
        r.innerPayload = out;

        // 递归识别内层
        byte[] nh = readHead(out, 4096);
        String nk = kindOf(nh);
        rep.append("【内层】").append(nk).append('\n');
        analyzeBinary(out, exportDir, rep, logger, depth + 1, r, nk);
    }

    // -------------------------------------------------------- 载荷解压

    private static boolean decompressToFile(File src, long offset, String decomp, File out, Log logger) {
        String d = decomp == null ? "" : decomp.toLowerCase();
        try {
            FileInputStream fis = new FileInputStream(src);
            try { skipFully(fis, offset); } catch (Throwable t) { fis.close(); return false; }
            InputStream in = new BufferedInputStream(fis, 1 << 16);

            if (d.contains("gzip") || d.contains("gunzip")) {
                try (InputStream g = new GZIPInputStream(in)) { return copy(g, out); }
            }
            if (d.contains("zip")) {
                try (ZipInputStream z = new ZipInputStream(in)) {
                    ZipEntry e;
                    int idx = 0;
                    boolean any = false;
                    while ((e = z.getNextEntry()) != null) {
                        if (e.isDirectory()) continue;
                        File f = new File(out.getParentFile(), "layer_zip_" + (idx++) + "_" + sanitize(e.getName()));
                        if (copy(z, f)) any = true;
                    }
                    return any;
                }
            }
            if (d.contains("xz") || d.contains("bzip") || d.contains("zstd") || d.contains("lzma")) {
                // 无内置解码器：至少把原始载荷切片存出来
                try (InputStream s = in) { return copyLimited(s, out, MAX_OUTPUT); }
            }
            // 默认：先按 zlib 再按 raw deflate 试
            byte[] all = readAtStream(in, 256 * 1024 * 1024);
            byte[] r1 = inflate(all, false);
            if (r1 == null) r1 = inflate(all, true);
            if (r1 == null) r1 = inflateGzip(all);
            if (r1 == null) return false;
            try (FileOutputStream fos = new FileOutputStream(out)) { fos.write(r1); }
            return true;
        } catch (Throwable t) {
            log(logger, "解压失败：" + t);
            return false;
        }
    }

    private static byte[] inflate(byte[] data, boolean nowrap) {
        try {
            Inflater inf = new Inflater(nowrap);
            inf.setInput(data);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(1024, data.length * 2));
            byte[] buf = new byte[1 << 16];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0) { if (inf.needsInput() || inf.needsDictionary()) break; }
                bos.write(buf, 0, n);
                if (bos.size() > MAX_OUTPUT) break;
            }
            inf.end();
            return bos.size() > 0 ? bos.toByteArray() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] inflateGzip(byte[] data) {
        try (GZIPInputStream g = new GZIPInputStream(new java.io.ByteArrayInputStream(data))) {
            return readAtStream(g, MAX_OUTPUT);
        } catch (Throwable t) {
            return null;
        }
    }

    // ----------------------------------------------------- 二进制分析

    private static void analyzeBinary(File f, File exportDir, StringBuilder rep, Log logger,
                                      int depth, Result r, String kind) throws Exception {
        byte[] head = readHead(f, 64);
        if (isElf(head)) {
            analyzeElf(f, rep, logger);
        } else if (isShellScript(head)) {
            rep.append("  （内层仍是脚本，继续解析）\n");
            analyzeScript(f, exportDir, rep, logger, depth, r);
            return;
        } else if (isZip(head)) {
            rep.append("  ZIP 容器：\n");
            listZip(f, rep);
        } else if (isCompressed(head)) {
            if (depth >= MAX_DEPTH) { rep.append("  ⚠ 嵌套层数超限，停止\n"); return; }
            File out = new File(exportDir, "layer" + depth + "_decompressed.bin");
            if (decompressToFile(f, 0, kind.toLowerCase(), out, logger)) {
                rep.append("  解出嵌套载荷：").append(out.getName())
                   .append("（").append(fmtSize(out.length())).append("）\n");
                r.innerPayload = out;
                byte[] nh = readHead(out, 64);
                analyzeBinary(out, exportDir, rep, logger, depth + 1, r, kindOf(nh));
            } else {
                rep.append("  ⚠ 嵌套解压失败\n");
            }
        } else if (isDex(head)) {
            analyzeDex(f, rep);
        } else {
            rep.append("  未识别的二进制格式（魔数 ").append(hex(head)).append("）\n");
        }
    }

    /** 解析 ELF（64/32 位、LE/BE）：头、解释器、依赖、节大小、能力指纹、内嵌载荷。 */
    private static void analyzeElf(File f, StringBuilder rep, Log logger) {
        try {
            byte[] id = readHead(f, 64);
            int ei_class = id[4] & 0xFF;   // 1=32 2=64
            int ei_data = id[5] & 0xFF;    // 1=LE 2=BE
            boolean is64 = ei_class == 2;
            boolean le = ei_data == 1;

            long e_type = rd(id, 16, 2, le);
            long e_machine = rd(id, 18, 2, le);
            long e_entry = is64 ? rd(id, 24, 8, le) : rd(id, 24, 4, le);
            long e_phoff = is64 ? rd(id, 32, 8, le) : rd(id, 28, 4, le);
            long e_shoff = is64 ? rd(id, 40, 8, le) : rd(id, 32, 4, le);
            int e_phentsize = (int) rd(id, is64 ? 54 : 42, 2, le);
            int e_phnum = (int) rd(id, is64 ? 56 : 44, 2, le);
            int e_shentsize = (int) rd(id, is64 ? 58 : 46, 2, le);
            int e_shnum = (int) rd(id, is64 ? 60 : 48, 2, le);
            int e_shstrndx = (int) rd(id, is64 ? 62 : 50, 2, le);

            rep.append("  架构   : ").append(is64 ? "64 位" : "32 位")
               .append(" / ").append(le ? "小端" : "大端")
               .append(" / ").append(machine(e_machine)).append('\n');
            rep.append("  类型   : ").append(elfType(e_type))
               .append("  入口 0x").append(Long.toHexString(e_entry)).append('\n');

            // 程序头：找 PT_INTERP / PT_LOAD（文件大小占比）
            long interpOff = -1, interpSz = 0;
            long loadTotal = 0, maxVaddr = 0;
            List<String> neededAll = new ArrayList<>();
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                byte[] ph = new byte[Math.max(1, e_phnum) * Math.max(e_phentsize, 1)];
                raf.seek(e_phoff);
                raf.readFully(ph);
                for (int i = 0; i < e_phnum; i++) {
                    int o = i * e_phentsize;
                    long p_type = rd(ph, o, 4, le);
                    long p_flags = rd(ph, o + 4, 4, le);
                    long p_off = is64 ? rd(ph, o + 8, 8, le) : rd(ph, o + 4, 4, le);
                    long p_vaddr = is64 ? rd(ph, o + 16, 8, le) : rd(ph, o + 8, 4, le);
                    long p_filesz = is64 ? rd(ph, o + 32, 8, le) : rd(ph, o + 16, 4, le);
                    if (p_type == 3) {   // PT_INTERP
                        interpOff = p_off; interpSz = p_filesz;
                    } else if (p_type == 1) {  // PT_LOAD
                        loadTotal += p_filesz;
                        maxVaddr = Math.max(maxVaddr, p_vaddr + p_filesz);
                    }
                }
                if (interpOff > 0 && interpSz > 0 && interpSz < 512) {
                    byte[] b = new byte[(int) interpSz];
                    raf.seek(interpOff);
                    raf.readFully(b);
                    String s = new String(b, StandardCharsets.ISO_8859_1).split("\u0000")[0];
                    rep.append("  解释器 : ").append(s).append('\n');
                }
                // 节表
                long rodataSz = 0, textSz = 0, bssSz = 0;
                List<String> sections = new ArrayList<>();
                if (e_shoff > 0 && e_shnum > 0 && e_shentsize > 0) {
                    byte[] sh = new byte[e_shnum * e_shentsize];
                    raf.seek(e_shoff);
                    raf.readFully(sh);
                    long strOff = 0, strSz = 0;
                    // 先拿 shstrtab
                    if (e_shstrndx < e_shnum) {
                        int o = e_shstrndx * e_shentsize;
                        strOff = is64 ? rd(sh, o + 24, 8, le) : rd(sh, o + 16, 4, le);
                        strSz = is64 ? rd(sh, o + 32, 8, le) : rd(sh, o + 20, 4, le);
                    }
                    byte[] names = new byte[(int) Math.min(strSz, 1 << 20)];
                    if (strOff > 0 && names.length > 0) {
                        raf.seek(strOff);
                        raf.readFully(names);
                    }
                    for (int i = 0; i < e_shnum; i++) {
                        int o = i * e_shentsize;
                        long nameIdx = rd(sh, o, 4, le);
                        long sh_size = is64 ? rd(sh, o + 32, 8, le) : rd(sh, o + 20, 4, le);
                        String nm = cstr(names, (int) nameIdx);
                        if (nm.equals(".rodata")) rodataSz = sh_size;
                        else if (nm.equals(".text")) textSz = sh_size;
                        else if (nm.equals(".bss")) bssSz = sh_size;
                        if (sh_size > 1024 * 1024 && !nm.isEmpty()) sections.add(nm + "=" + fmtSize(sh_size));
                    }
                }
                rep.append("  节大小 : .text=").append(fmtSize(textSz))
                   .append("   .rodata=").append(fmtSize(rodataSz))
                   .append("   .bss=").append(fmtSize(bssSz)).append('\n');
                if (rodataSz > 4 * textSz && rodataSz > 4 * 1024 * 1024) {
                    rep.append("  ⚠ .rodata 远大于 .text：数据/资源占主体，可能内嵌资源或二级载荷\n");
                }
                // DT_NEEDED：从节 .dynamic + .dynstr 读
                List<String> needed = readNeeded(raf, e_shoff, e_shnum, e_shentsize, is64, le);
                neededAll.addAll(needed);
                if (!needed.isEmpty()) {
                    rep.append("  依赖   : ").append(join(needed, ", ")).append('\n');
                }
            } finally {
                raf.close();
            }

            // 能力指纹（字符串扫描）
            List<String> caps = capabilityScan(f, logger);
            rep.append("  能力指纹：\n");
            if (caps.isEmpty()) rep.append("    （未命中已知特征）\n");
            for (String c : caps) rep.append("    - ").append(c).append('\n');

            // 完整性 / 篡改校验线索
            List<String> integ = integrityScan(f, neededAll, logger);
            rep.append("  完整性校验：\n");
            if (integ.isEmpty()) {
                rep.append("    （未发现明显校验线索）\n");
            } else {
                for (String s : integ) rep.append("    ").append(s).append('\n');
            }

            // 检测点（自我保护/校验/环境检测）指令级扫描
            try {
                NativeGuardScanner.Result g = NativeGuardScanner.scan(f);
                if (g.report != null && !g.report.trim().isEmpty()) {
                    rep.append("  检测点扫描：\n").append(g.report);
                }
            } catch (Throwable t) {
                rep.append("  检测点扫描异常：").append(t).append('\n');
            }

            // 内嵌载荷扫描
            List<String> embedded = embeddedScan(f, logger);
            if (!embedded.isEmpty()) {
                rep.append("  内嵌载荷：\n");
                for (String e : embedded) rep.append("    - ").append(e).append('\n');
            }
            rep.append('\n');
        } catch (Throwable t) {
            rep.append("  ⚠ ELF 解析异常：").append(t).append('\n');
        }
    }

    private static List<String> readNeeded(RandomAccessFile raf, long shoff, int shnum, int shentsize,
                                           boolean is64, boolean le) {
        List<String> out = new ArrayList<>();
        try {
            if (shoff <= 0 || shnum <= 0) return out;
            byte[] sh = new byte[shnum * shentsize];
            raf.seek(shoff);
            raf.readFully(sh);
            long dynOff = -1, dynSz = 0, strOff = -1, strSz = 0;
            for (int i = 0; i < shnum; i++) {
                int o = i * shentsize;
                long nmIdx = rd(sh, o, 4, le);
                // 用节内容里的名字不可靠（无 shstrtab）——改用节类型判断：6=.dynamic 3=.dynstr
                long type = rd(sh, o + 4, 4, le);
                long off = is64 ? rd(sh, o + 24, 8, le) : rd(sh, o + 16, 4, le);
                long sz = is64 ? rd(sh, o + 32, 8, le) : rd(sh, o + 20, 4, le);
                if (type == 6 && dynOff < 0) { dynOff = off; dynSz = sz; }
                if (type == 3 && strOff < 0) { strOff = off; strSz = sz; }
            }
            if (dynOff < 0 || strOff < 0 || dynSz <= 0) return out;
            byte[] dyn = new byte[(int) Math.min(dynSz, 1 << 20)];
            raf.seek(dynOff);
            raf.readFully(dyn);
            byte[] str = new byte[(int) Math.min(strSz, 1 << 20)];
            raf.seek(strOff);
            raf.readFully(str);
            for (int o = 0; o + 16 <= dyn.length; o += 16) {
                long tag = rd(dyn, o, 8, le);
                long val = rd(dyn, o + 8, 8, le);
                if (tag == 0) break;
                if (tag == 1) { // DT_NEEDED
                    String s = cstr(str, (int) val);
                    if (!s.isEmpty() && !out.contains(s)) out.add(s);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 能力指纹：按字符串特征归类（原生自绘 UI / 读屏 / 网络 / 动态加载 / JNI 等）。 */
    private static List<String> capabilityScan(File f, Log logger) {
        final Object[][] RULES = {
                {"原生 GLES 自绘 UI（悬浮/叠加绘制）", new String[]{"eglCreateContext", "glCreateProgram", "glDrawElements", "eglSwapBuffers", "glShaderSource"}},
                {"读屏/截屏（SurfaceComposer）", new String[]{"SurfaceComposerClient", "getPhysicalDisplayToken", "getInternalDisplayToken", "screencap", "SurfaceFlinger"}},
                {"网络通信", new String[]{"gethostbyname", "getaddrinfo", "sendto", "recvfrom", "connect", "socket"}},
                {"动态加载/执行", new String[]{"dlopen", "dlsym", "execvp", "popen", "system(", "fork("}},
                {"JNI / Android 运行时", new String[]{"JNI_OnLoad", "JNIEnv", "libart.so", "dalvik"}},
                {"反调试/注入痕迹", new String[]{"ptrace", "frida", "gum-js", "xposed", "substrate", "libdobby", "inline hook"}},
                {"无障碍/输入注入", new String[]{"AccessibilityService", "input tap", "dispatchTouchEvent", "injectInputEvent"}},
        };
        List<String> hits = new ArrayList<>();
        byte[] data = readChunkSmart(f, SCAN_LIMIT);
        if (data == null) return hits;
        for (Object[] rule : RULES) {
            String name = (String) rule[0];
            String[] keys = (String[]) rule[1];
            List<String> found = new ArrayList<>();
            for (String k : keys) {
                if (indexOf(data, k.getBytes(StandardCharsets.ISO_8859_1)) >= 0) found.add(k);
            }
            if (!found.isEmpty()) hits.add(name + "（" + join(found, ", ") + "）");
        }
        // 关键路径 / 链接
        String[] marks = {"https://", "http://", "/data/adb/", "/sdcard/", "t.me/", "telegram"};
        List<String> mfound = new ArrayList<>();
        for (String m : marks) if (indexOf(data, m.getBytes(StandardCharsets.ISO_8859_1)) >= 0) mfound.add(m);
        if (!mfound.isEmpty()) hits.add("外联/路径特征（" + join(mfound, ", ") + "）");
        return hits;
    }

    /**
     * 完整性 / 篡改校验线索扫描。
     *
     * <p>用于回答“改了内层会不会被校验拦住”：从库依赖、摘要 API、算法常量表、
     * 自读路径、失败提示串、内嵌自哈希六个维度给出证据与结论。
     */
    private static List<String> integrityScan(File f, List<String> needed, Log logger) {
        List<String> out = new ArrayList<>();
        byte[] data = readChunkSmart(f, SCAN_LIMIT);
        if (data == null) return out;

        // A. 密码学库依赖
        List<String> libs = new ArrayList<>();
        for (String n : needed) {
            String l = n.toLowerCase();
            if (l.contains("crypto") || l.contains("ssl") || l.contains("mbed")
                    || l.contains("sodium") || l.contains("gcrypt")) libs.add(n);
        }
        if (!libs.isEmpty()) out.add("依赖密码学库：" + join(libs, ", ") + "（可能做摘要/签名校验）");

        // B. 摘要 / 签名 / 比较 API 符号
        String[] apis = {
                "EVP_DigestInit", "EVP_DigestUpdate", "EVP_DigestFinal", "EVP_DigestVerify",
                "EVP_VerifyInit", "EVP_PKEY_verify", "RSA_verify", "ECDSA_verify",
                "MD5_Init", "MD5_Update", "MD5_Final",
                "SHA1_Init", "SHA1_Update", "SHA256_Init", "SHA256_Update", "SHA512_Init",
                "mbedtls_md5", "mbedtls_sha256", "mbedtls_md", "sodium_crypto_hash",
                "crypto_hash_sha256", "adler32", "crc32",
        };
        List<String> hitApis = new ArrayList<>();
        for (String a : apis) {
            if (indexOf(data, a.getBytes(StandardCharsets.ISO_8859_1)) >= 0) hitApis.add(a);
        }
        if (!hitApis.isEmpty()) out.add("摘要/签名 API 符号：" + join(hitApis, ", "));

        // C. 算法常量表指纹
        List<String> tbl = new ArrayList<>();
        if (containsHex(data, "0123456789abcdeffedcba9876543210")) tbl.add("MD5/SHA-1 初始化常量(0x67452301…)");
        if (containsHex(data, "78a46ad756b7c7e8db702024eecfbdc1")) tbl.add("MD5 sine 常量表");
        if (containsHex(data, "428a2f9871374491b5c0fbce9b5dba5")) tbl.add("SHA-256 K 常量表");
        if (containsHex(data, "2083b8ed") || containsHex(data, "edb88320")) tbl.add("CRC32 多项式(0xEDB88320)");
        if (!tbl.isEmpty()) out.add("算法常量表：" + join(tbl, ", "));

        // D. 自读路径（自校验通常读自己的文件/内存）
        List<String> ph = new ArrayList<>();
        String[] paths = {"/proc/self/exe", "/proc/self/maps", "/proc/self/cmdline",
                "/proc/self/stat", "/proc/self/fd", "AT_EXECFN", "/data/local/tmp/"};
        for (String p : paths) {
            if (indexOf(data, p.getBytes(StandardCharsets.ISO_8859_1)) >= 0) ph.add(p);
        }
        if (!ph.isEmpty()) out.add("自读路径：" + join(ph, ", ") + "（可能读取自身做校验）");

        // E. 校验失败提示串（弱信号：很多通用库也含 corrupt/signature）
        List<String> weak = new ArrayList<>();
        List<String> mh = new ArrayList<>();
        String[] msgs = {"tamper", "integrity", "checksum", "verify fail", "signature",
                "corrupt", "modified", "校验", "篡改", "完整性", "签名", "非法", "被修改"};
        for (String m : msgs) {
            if (indexOf(data, m.getBytes(StandardCharsets.UTF_8)) >= 0) mh.add(m);
        }
        if (!mh.isEmpty()) weak.add("校验相关字符串（弱）：" + join(mh, ", "));

        // F. 内嵌自哈希（最强证据：文件里存着它自己的摘要）
        out.addAll(selfHashHit(f, data));

        List<String> res = new ArrayList<>(out);
        res.addAll(weak);
        if (!out.isEmpty()) {
            res.add("→ 存在校验线索：改动内层后若运行失败，优先确认校验覆盖范围；"
                    + "覆盖整文件需同步修正内嵌期望值，签名类只能 patch 校验分支。");
        } else if (!weak.isEmpty()) {
            res.add("→ 未发现明确的完整性校验实现（仅命中通用字符串）。如需确认，用差分法实测："
                    + "只改 1 个不关键字节运行，报错则说明存在校验。");
        }
        return res;
    }

    /** 计算自身摘要，看文件内是否内嵌了同一值（原始字节 / hex 字符串）。 */
    private static List<String> selfHashHit(File f, byte[] data) {
        List<String> out = new ArrayList<>();
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            CRC32 crc = new CRC32();
            byte[] buf = new byte[1 << 16];
            try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    md5.update(buf, 0, n);
                    sha1.update(buf, 0, n);
                    sha256.update(buf, 0, n);
                    crc.update(buf, 0, n);
                }
            }
            checkDigest(data, "MD5", md5.digest(), out);
            checkDigest(data, "SHA-1", sha1.digest(), out);
            checkDigest(data, "SHA-256", sha256.digest(), out);

            long c = crc.getValue();
            byte[] le = {(byte) (c & 0xFF), (byte) ((c >> 8) & 0xFF),
                    (byte) ((c >> 16) & 0xFF), (byte) ((c >> 24) & 0xFF)};
            byte[] be = {(byte) ((c >> 24) & 0xFF), (byte) ((c >> 16) & 0xFF),
                    (byte) ((c >> 8) & 0xFF), (byte) (c & 0xFF)};
            int pl = indexOf(data, le), pb = indexOf(data, be);
            if (pl >= 0) out.add("CRC32(自身) 小端内嵌 @0x" + Integer.toHexString(pl) + "（弱线索，4 字节易巧合）");
            else if (pb >= 0) out.add("CRC32(自身) 大端内嵌 @0x" + Integer.toHexString(pb) + "（弱线索）");
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void checkDigest(byte[] data, String name, byte[] d, List<String> out) {
        int p = indexOf(data, d);
        if (p >= 0) {
            out.add("⚠ " + name + "(自身) 摘要以原始字节内嵌 @0x" + Integer.toHexString(p)
                    + " → 强烈提示自校验");
            return;
        }
        String hex = toHex(d);
        if (indexOf(data, hex.getBytes(StandardCharsets.ISO_8859_1)) >= 0) {
            out.add("⚠ " + name + "(自身) 摘要以小写 hex 字符串内嵌 → 提示自校验");
            return;
        }
        if (indexOf(data, hex.toUpperCase().getBytes(StandardCharsets.ISO_8859_1)) >= 0) {
            out.add("⚠ " + name + "(自身) 摘要以大写 hex 字符串内嵌 → 提示自校验");
        }
    }

    private static boolean containsHex(byte[] data, String hex) {
        byte[] b = hexToBytes(hex);
        return b.length > 0 && indexOf(data, b) >= 0;
    }

    private static byte[] hexToBytes(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) {
            try {
                b[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
            } catch (Throwable t) {
                return new byte[0];
            }
        }
        return b;
    }

    /** 字节数组转小写 hex。 */
    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    private static List<String> embeddedScan(File f, Log logger) {
        List<String> out = new ArrayList<>();
        byte[] data = readChunkSmart(f, SCAN_LIMIT);
        if (data == null) return out;
        out.addAll(findAll(data, new byte[]{0x1f, (byte) 0x8b, 0x08}, "gzip"));
        out.addAll(findAll(data, new byte[]{0x50, 0x4b, 0x03, 0x04}, "zip"));
        out.addAll(findAll(data, new byte[]{(byte) 0xfd, '7', 'z', 'X', 'Z', 0}, "xz"));
        out.addAll(findAll(data, new byte[]{'B', 'Z', 'h'}, "bzip2"));
        out.addAll(findAll(data, new byte[]{0x28, (byte) 0xb5, 0x2f, (byte) 0xfd}, "zstd"));
        out.addAll(findAll(data, "dex\n".getBytes(StandardCharsets.ISO_8859_1), "dex"));
        for (String s : findAll(data, new byte[]{0x7f, 'E', 'L', 'F'}, "ELF")) {
            if (!s.contains("@0x0")) out.add(s);   // 跳过文件自身的 ELF 头
        }
        // 只保留前若干个，避免刷屏
        if (out.size() > 12) {
            List<String> cut = new ArrayList<>(out.subList(0, 12));
            cut.add("…（共 " + out.size() + " 处，已省略）");
            return cut;
        }
        return out;
    }

    // ------------------------------------------------------- 小工具

    private static List<String> findAll(byte[] data, byte[] magic, String name) {
        List<String> out = new ArrayList<>();
        int from = 0, count = 0;
        while (count < 6) {
            int i = indexOf(data, magic, from);
            if (i < 0) break;
            out.add(name + " @0x" + Integer.toHexString(i));
            from = i + 1;
            count++;
        }
        return out;
    }

    private static int indexOf(byte[] hay, byte[] nee) { return indexOf(hay, nee, 0); }

    private static int indexOf(byte[] hay, byte[] nee, int from) {
        if (nee.length == 0 || hay.length < nee.length) return -1;
        outer:
        for (int i = Math.max(0, from); i <= hay.length - nee.length; i++) {
            for (int j = 0; j < nee.length; j++) if (hay[i + j] != nee[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** 有界读取：小文件整读；大文件读头尾两段（覆盖 rodata 与资源区）。 */
    private static byte[] readChunkSmart(File f, int limit) {
        try {
            long len = f.length();
            if (len <= limit) return readAll(f, (int) len);
            int part = limit / 2;
            byte[] a = readAt(f, 0, part);
            byte[] b = readAt(f, Math.max(0, len - part), part);
            byte[] r = new byte[a.length + b.length];
            System.arraycopy(a, 0, r, 0, a.length);
            System.arraycopy(b, 0, r, a.length, b.length);
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    public static String detectDecompressor(String line) {
        String l = line.toLowerCase();
        if (l.contains("gzip") || l.contains("gunzip")) return "gzip";
        if (l.contains("zstd")) return "zstd";
        if (l.contains("bzip2") || l.contains("bunzip")) return "bzip2";
        if (l.contains("xz -d") || l.contains("unxz") || l.contains(" xz ")) return "xz";
        if (l.contains("lzma")) return "lzma";
        if (l.contains("unzip") || l.contains("zip -")) return "zip";
        if (l.contains("base64")) return "base64";
        if (l.contains("openssl") && l.contains("enc")) return "openssl";
        return null;
    }

    /** 返回第 lineNo 行（1 基）的起始字节偏移。 */
    public static long offsetOfLine(File f, int lineNo) {
        if (lineNo <= 1) return 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 1 << 16)) {
            long pos = 0;
            int line = 1;
            int b;
            while ((b = in.read()) != -1) {
                pos++;
                if (b == '\n') {
                    line++;
                    if (line == lineNo) return pos;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static void skipFully(InputStream in, long n) throws java.io.IOException {
        long left = n;
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) { if (in.read() < 0) break; s = 1; }
            left -= s;
        }
    }

    private static boolean copy(InputStream in, File out) {
        try (OutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            int n;
            long total = 0;
            while ((n = in.read(buf)) != -1) {
                fos.write(buf, 0, n);
                total += n;
                if (total > MAX_OUTPUT) break;
            }
            return total > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean copyLimited(InputStream in, File out, long limit) {
        try (OutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            int n;
            long total = 0;
            while ((n = in.read(buf)) != -1) {
                fos.write(buf, 0, n);
                total += n;
                if (total > limit) break;
            }
            return total > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static byte[] readAtStream(InputStream in, long limit) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
            byte[] buf = new byte[1 << 16];
            int n;
            long total = 0;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                total += n;
                if (total > limit) break;
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void listZip(File f, StringBuilder rep) {
        try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(new FileInputStream(f)))) {
            ZipEntry e;
            int n = 0;
            while ((e = z.getNextEntry()) != null && n < 40) {
                rep.append("    ").append(e.getName())
                   .append(e.isDirectory() ? "/" : ("  " + fmtSize(e.getSize()))).append('\n');
                n++;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void analyzeDex(File f, StringBuilder rep) {
        try {
            byte[] h = readHead(f, 0x70);
            long fileSize = rd(h, 0x20, 4, true);
            long classCount = rd(h, 0x60, 4, true);
            rep.append("  DEX 版本 ").append((char) h[4]).append((char) h[5]).append((char) h[6])
               .append("  类数 ").append(classCount)
               .append("  文件 ").append(fmtSize(fileSize)).append('\n');
        } catch (Throwable ignored) {
        }
    }

    private static boolean isElf(byte[] h) { return h.length >= 4 && h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F'; }
    private static boolean isZip(byte[] h) { return h.length >= 4 && h[0] == 'P' && h[1] == 'K'; }
    private static boolean isDex(byte[] h) { return h.length >= 4 && h[0] == 'd' && h[1] == 'e' && h[2] == 'x' && h[3] == '\n'; }
    private static boolean isCompressed(byte[] h) {
        if (h.length >= 2 && (h[0] & 0xFF) == 0x1f && (h[1] & 0xFF) == 0x8b) return true;      // gzip
        if (h.length >= 3 && h[0] == 'B' && h[1] == 'Z' && h[2] == 'h') return true;          // bzip2
        if (h.length >= 6 && (h[0] & 0xFF) == 0xfd && h[1] == '7' && h[2] == 'z') return true; // xz
        if (h.length >= 4 && (h[0] & 0xFF) == 0x28 && (h[1] & 0xFF) == 0xb5) return true;     // zstd
        return false;
    }

    private static boolean isShellScript(byte[] h) {
        if (h.length < 2) return false;
        if (h[0] == '#' && h[1] == '!') return true;
        String s = new String(h, StandardCharsets.ISO_8859_1);
        return s.contains("#!/system/bin/sh") || s.contains("#!/bin/sh") || s.contains("#!/bin/bash");
    }

    private static String kindOf(byte[] h) {
        if (h == null || h.length == 0) return "空";
        if (isElf(h)) return "ELF 可执行文件";
        if (isShellScript(h)) return "shell 脚本";
        if (isDex(h)) return "DEX";
        if (h.length >= 2 && (h[0] & 0xFF) == 0x1f && (h[1] & 0xFF) == 0x8b) return "gzip 压缩流";
        if (isZip(h)) return "ZIP 容器";
        if (h.length >= 3 && h[0] == 'B' && h[1] == 'Z' && h[2] == 'h') return "bzip2 压缩流";
        if (h.length >= 6 && (h[0] & 0xFF) == 0xfd && h[1] == '7') return "xz 压缩流";
        if (h.length >= 4 && (h[0] & 0xFF) == 0x28 && (h[1] & 0xFF) == 0xb5) return "zstd 压缩流";
        if (h.length >= 4 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') return "PNG 图片";
        if (h.length >= 3 && (h[0] & 0xFF) == 0xff && (h[1] & 0xFF) == 0xd8) return "JPEG 图片";
        return "未知";
    }

    private static byte[] readHead(File f, int n) {
        return readAt(f, 0, n);
    }

    private static byte[] readAt(File f, long off, int n) {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(off);
            byte[] b = new byte[n];
            int r = raf.read(b);
            if (r < 0) return new byte[0];
            if (r < n) { byte[] c = new byte[r]; System.arraycopy(b, 0, c, 0, r); return c; }
            return b;
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static byte[] readAll(File f, int n) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[n];
            int off = 0, r;
            while (off < n && (r = in.read(b, off, n - off)) > 0) off += r;
            if (off < n) { byte[] c = new byte[off]; System.arraycopy(b, 0, c, 0, off); return c; }
            return b;
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static long rd(byte[] b, int off, int size, boolean le) {
        long v = 0;
        if (le) {
            for (int i = size - 1; i >= 0; i--) v = (v << 8) | ((off + i < b.length ? b[off + i] : 0) & 0xFFL);
        } else {
            for (int i = 0; i < size; i++) v = (v << 8) | ((off + i < b.length ? b[off + i] : 0) & 0xFFL);
        }
        return v;
    }

    private static String cstr(byte[] b, int off) {
        if (off < 0 || off >= b.length) return "";
        int e = off;
        while (e < b.length && b[e] != 0) e++;
        return new String(b, off, e - off, StandardCharsets.ISO_8859_1);
    }

    private static String machine(long m) {
        switch ((int) m) {
            case 0x03: return "x86";
            case 0x28: return "ARM";
            case 0x3e: return "x86_64";
            case 0xb7: return "AArch64（ARM64）";
            case 0x08: return "MIPS";
            case 0xf3: return "RISC-V";
            default: return "machine=0x" + Long.toHexString(m);
        }
    }

    private static String elfType(long t) {
        switch ((int) t) {
            case 1: return "REL（可重定位）";
            case 2: return "EXEC（可执行）";
            case 3: return "DYN（PIE/共享库）";
            case 4: return "CORE";
            default: return "type=" + t;
        }
    }

    private static String sanitize(String s) {
        if (s == null) return "entry";
        s = s.replace('\\', '_').replace('/', '_');
        return s.length() > 80 ? s.substring(s.length() - 80) : s;
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(b.length, 8);
        for (int i = 0; i < n; i++) {
            sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b[i] & 0xF, 16));
            if (i < n - 1) sb.append(' ');
        }
        return sb.toString();
    }

    public static String fmtSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.1f MB", n / 1024.0 / 1024.0);
        return String.format(java.util.Locale.US, "%.2f GB", n / 1024.0 / 1024.0 / 1024.0);
    }

    private static void deleteRecursive(File f) {
        File[] ch = f.listFiles();
        if (ch != null) for (File x : ch) deleteRecursive(x);
        f.delete();
    }
}
