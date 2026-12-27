package cn.mhook.analyze;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 原生 ELF「检测点」扫描器（纯 Java，无 Android 依赖）。
 *
 * <p>用于分析加固/辅助类原生模块的自我保护与校验逻辑。做法：
 * <ol>
 *   <li>解析 ELF 节表（.text/.rodata/.plt/.rela.plt/.dynsym/.dynstr）；</li>
 *   <li>由 .rela.plt + .plt 还原 PLT 桩 → 导入符号名 的映射；</li>
 *   <li>在 .text 中扫描 {@code bl} 指令，定位对文件系统/进程/执行类导入函数的
 *       <b>调用点</b>（access/stat/fopen/opendir/readdir/system/ioctl/mknod ...）；</li>
 *   <li>对每个调用点回看 {@code adrp+add/ldr}，还原它引用的字符串常量；</li>
 *   <li>按已知特征表给出证据分级解读（强/中/弱）。</li>
 * </ol>
 *
 * <p>输出是"客观事实 + 分级解读"，不做无依据的强结论。
 */
public final class NativeGuardScanner {

    // ==================== 导入函数关注组 ====================

    /** 关注的文件系统/进程/执行类导入函数（符号名 → 归类）。 */
    private static final String[][] WATCH = {
            {"access", "文件存在性探测"},
            {"faccessat", "文件存在性探测"},
            {"stat", "文件属性探测"},
            {"lstat", "文件属性探测"},
            {"fstat", "文件属性探测"},
            {"fstatat", "文件属性探测"},
            {"__statx", "文件属性探测"},
            {"fopen", "文件读取"},
            {"fopen64", "文件读取"},
            {"open", "文件读取"},
            {"__open_2", "文件读取"},
            {"open64", "文件读取"},
            {"opendir", "目录遍历"},
            {"readdir", "目录遍历"},
            {"readdir64", "目录遍历"},
            {"scandir", "目录遍历"},
            {"readlink", "链接解析"},
            {"readlinkat", "链接解析"},
            {"realpath", "路径解析"},
            {"system", "命令执行"},
            {"popen", "命令执行"},
            {"execve", "命令执行"},
            {"execvp", "命令执行"},
            {"fork", "命令执行"},
            {"ioctl", "设备控制"},
            {"mknod", "设备节点创建"},
            {"mount", "挂载"},
            {"ptrace", "反调试"},
            {"__system_property_get", "系统属性"},
            {"kill", "进程控制"},
            {"unlink", "文件删除"},
            {"mkdir", "目录创建"},
    };

    /** 已知探测常量特征表：字符串 → {证据等级, 解读}。 */
    private static final String[][] PATTERNS = {
            {"/proc/%d/exe", "强", "扫描 /proc/*/exe，配合 \"(deleted)\" 过滤，用于发现内存 dump / 动态注入工具（反调试）"},
            {"(deleted)", "强", "与 /proc 扫描配套：识别已被删除但仍映射的可执行文件（frida-gadget / 脱壳器常用手法）"},
            {"/proc/%d/fd/%d", "强", "遍历其他进程 fd 并配合 mknod 重建设备节点，属驱动注入 / fd 窃取手法"},
            {"/dev/input/", "中", "枚举 /dev/input 输入设备（触摸注入 / 输入层 hook 前置探测）"},
            {"/dev", "中", "扫描 /dev 字符设备节点，用于定位自定义驱动（内核模块 / 触摸驱动）"},
            {"gpiochip", "弱", "排除项：扫描 /dev 时跳过内核 gpiochip 设备"},
            {"/proc", "中", "遍历 /proc 进程列表（反调试 / 目标进程定位）"},
            {"/data/adb/", "中", "访问 /data/adb（通常需要 root，属 root 环境特征）"},
            {"/data/local/tmp", "中", "访问 /data/local/tmp（临时执行目录）"},
            {"su -c", "强", "以 root 执行命令（提权特征）"},
            {"su", "弱", "可能为 root 检测或提权；需结合上下文确认"},
            {"magisk", "强", "Magisk 环境检测"},
            {"supersu", "强", "SuperSU root 检测"},
            {"kingroot", "强", "KingRoot root 检测"},
            {"xposed", "强", "Xposed 框架检测"},
            {"frida", "强", "Frida 检测"},
            {"substrate", "强", "Cydia Substrate 检测"},
            {"busybox", "中", "BusyBox 环境特征"},
            {"/system/xbin/su", "强", "root 二进制探测"},
            {"/system/bin/su", "强", "root 二进制探测"},
            {"/sbin/su", "强", "root 二进制探测"},
            {"/su/bin", "强", "Magisk su 路径探测"},
            {"ULT", "中", "外部资源目录（图标/配置）探测，非阻断性加载分支"},
            {"screencap", "中", "截屏调用（读屏类功能）"},
            {"screenrecord", "中", "录屏调用"},
            {"install_driver", "中", "驱动装载入口"},
            {"ro.build.version", "弱", "读取系统版本做兼容分支"},
            {"suspend", "弱", "可能为进程挂起/反调试"},
    };

    /** 结果。 */
    public static final class Result {
        public String report = "";
        /** 检测点数量（FS/进程类导入函数的调用点总数）。 */
        public int probeCallCount;
        /** 命中的导入函数种类数。 */
        public int probeSymbolKinds;
        /** 命中的已知特征数。 */
        public int patternHits;
    }

    // ==================== ELF 结构 ====================

    private static final class Sym {
        String name;
        long value;
    }

    private static final class Sec {
        String name;
        int type;
        long addr, off, size, entsize, link;
        int info;
    }

    public static Result scan(File elf) {
        Result r = new Result();
        StringBuilder sb = new StringBuilder();
        try (RandomAccessFile raf = new RandomAccessFile(elf, "r")) {
            byte[] ident = new byte[64];
            raf.readFully(ident);
            if (!(ident[0] == 0x7F && ident[1] == 'E' && ident[2] == 'L' && ident[3] == 'F')) {
                sb.append("  （非 ELF，跳过检测点扫描）\n");
                r.report = sb.toString();
                return r;
            }
            boolean is64 = (ident[4] & 0xFF) == 2;
            boolean le = (ident[5] & 0xFF) == 1;
            if (!is64) {
                sb.append("  （当前仅支持 64 位 ELF 的检测点扫描）\n");
                r.report = sb.toString();
                return r;
            }
            long e_machine = rd(ident, 18, 2, le);
            if (e_machine != 0xB7 && e_machine != 0x3E) {  // AArch64 / x86_64
                sb.append("  （架构 0x").append(Long.toHexString(e_machine))
                        .append(" 暂不支持指令级扫描，仅做字符串特征匹配）\n");
                r.report = stringOnly(elf);
                return r;
            }
            if (e_machine == 0x3E) {
                sb.append("  （x86_64 指令解码未实现，仅做字符串特征匹配）\n");
                r.report = stringOnly(elf);
                return r;
            }

            long e_shoff = rd(ident, 40, 8, le);
            int e_shentsize = (int) rd(ident, 58, 2, le);
            int e_shnum = (int) rd(ident, 60, 2, le);
            if (e_shoff <= 0 || e_shnum <= 0) {
                sb.append("  （节表缺失/被裁剪，仅做字符串特征匹配）\n");
                r.report = stringOnly(elf);
                return r;
            }

            List<Sec> secs = readSections(raf, e_shoff, e_shentsize, e_shnum, le);
            Map<String, Sec> byName = new LinkedHashMap<>();
            for (Sec s : secs) if (s.name != null) byName.put(s.name, s);

            Sec text = byName.get(".text");
            Sec rodata = byName.get(".rodata");
            Sec plt = byName.get(".plt");
            Sec relaPlt = byName.get(".rela.plt");
            Sec dynsym = byName.get(".dynsym");
            Sec dynstr = byName.get(".dynstr");
            if (text == null || rodata == null) {
                sb.append("  （缺少 .text/.rodata 节，无法做指令级扫描）\n");
                r.report = sb.toString();
                return r;
            }

            // ---- 1) PLT 桩 → 符号名 ----
            Map<Long, String> pltMap = new LinkedHashMap<>();
            if (plt != null && relaPlt != null && dynsym != null && dynstr != null) {
                pltMap = buildPltMap(raf, plt, relaPlt, dynsym, dynstr, le);
            }

            // ---- 2) 扫描 .text 的 bl 指令 ----
            byte[] tcode = readAt(raf, text.off, (int) Math.min(text.size, 64L << 20));
            Map<String, List<Long>> calls = new LinkedHashMap<>();   // 符号名 → 调用点 VA
            Map<Long, String> callSiteSym = new LinkedHashMap<>();
            Set<String> watchNames = new LinkedHashSet<>();
            Map<String, String> watchGroup = new LinkedHashMap<>();
            for (String[] w : WATCH) { watchNames.add(w[0]); watchGroup.put(w[0], w[1]); }

            if (!pltMap.isEmpty()) {
                for (int i = 0; i + 4 <= tcode.length; i += 4) {
                    long ins = rd(tcode, i, 4, true);
                    if ((ins & 0xFC000000L) != 0x94000000L) continue;   // 仅 bl
                    long imm = ins & 0x03FFFFFFL;
                    if ((imm & 0x02000000L) != 0) imm -= 0x04000000L;   // 符号扩展
                    long pc = text.addr + i;
                    long tgt = pc + (imm << 2);
                    String sym = pltMap.get(tgt);
                    if (sym == null) continue;
                    if (!watchNames.contains(sym)) continue;
                    long va = pc;
                    calls.computeIfAbsent(sym, k -> new ArrayList<>()).add(va);
                    callSiteSym.put(va, sym);
                }
            }
            for (List<Long> v : calls.values()) r.probeCallCount += v.size();
            r.probeSymbolKinds = calls.size();

            // ---- 3) 调用点附近的字符串引用 ----
            Map<Long, List<String>> siteStrings = new LinkedHashMap<>();
            for (Long va : callSiteSym.keySet()) {
                siteStrings.put(va, stringsNear(raf, text, rodata, va, le));
            }

            // ---- 4) 全量字符串特征匹配 ----
            byte[] ro = readAt(raf, rodata.off, (int) Math.min(rodata.size, 64L << 20));
            List<long[]> patHits = new ArrayList<>();      // {stringVa} 与 PATTERNS 索引
            Map<Integer, Long> patFirst = new LinkedHashMap<>();
            for (int pi = 0; pi < PATTERNS.length; pi++) {
                byte[] needle = PATTERNS[pi][0].getBytes(StandardCharsets.UTF_8);
                int at = indexOf(ro, needle);
                if (at >= 0) { patFirst.put(pi, rodata.addr + at); r.patternHits++; }
            }

            // ---- 5) 输出 ----
            sb.append("  说明：以下为指令级还原的客观事实（调用点/引用字符串），解读按证据分级。\n");

            if (calls.isEmpty()) {
                sb.append("  未发现关注类导入函数的调用点（可能为静态链接或调用了未导入的封装）。\n");
            } else {
                sb.append("  ● 文件/进程/执行类导入函数调用点（").append(r.probeCallCount)
                        .append(" 处，覆盖 ").append(r.probeSymbolKinds).append(" 个符号）\n");
                // 按归类聚合
                Map<String, List<String>> byGroup = new LinkedHashMap<>();
                for (Map.Entry<String, List<Long>> e : calls.entrySet()) {
                    String sym = e.getKey();
                    String grp = watchGroup.getOrDefault(sym, "其它");
                    for (Long va : e.getValue()) {
                        List<String> ss = siteStrings.get(va);
                        StringBuilder line = new StringBuilder();
                        line.append("      - 0x").append(Long.toHexString(va))
                                .append("  ").append(sym);
                        // 找最有信息量的字符串：优先非空、非纯格式
                        String best = pickBest(ss);
                        if (best != null) line.append("  ← \"").append(oneLine(best)).append('"');
                        byGroup.computeIfAbsent(grp, k -> new ArrayList<>()).add(line.toString());
                    }
                }
                for (Map.Entry<String, List<String>> e : byGroup.entrySet()) {
                    sb.append("    [").append(e.getKey()).append("] ").append(e.getValue().size()).append(" 处\n");
                    for (String s : e.getValue()) sb.append(s).append('\n');
                }
            }

            // 已知特征
            if (r.patternHits > 0) {
                sb.append("  ● 已知探测/环境特征（").append(r.patternHits).append(" 项）\n");
                for (Map.Entry<Integer, Long> e : patFirst.entrySet()) {
                    String[] p = PATTERNS[e.getKey()];
                    sb.append("      [").append(p[1]).append("] \"").append(p[0])
                            .append("\" @0x").append(Long.toHexString(e.getValue()))
                            .append("\n            → ").append(p[2]).append('\n');
                }
            } else {
                sb.append("  ● 未命中已知探测/环境特征表\n");
            }

            // 沃土信息：驱动类白名单等短标识符
            List<String> cand = shortIdentCandidates(ro, rodata.addr);
            if (!cand.isEmpty()) {
                sb.append("  ● 可疑设备/驱动标识符（启发式，需人工确认）\n");
                sb.append("      ").append(String.join(", ", cand)).append('\n');
            }
            sb.append('\n');

        } catch (Throwable t) {
            sb.append("  ⚠ 检测点扫描异常：").append(t).append('\n');
        }
        r.report = sb.toString();
        return r;
    }

    // ==================== 辅助 ====================

    private static String stringOnly(File elf) {
        StringBuilder sb = new StringBuilder();
        try (RandomAccessFile raf = new RandomAccessFile(elf, "r")) {
            byte[] ro = readAt(raf, 0, (int) Math.min(elf.length(), 8L << 20));
            sb.append("  字符串特征匹配（前 8MB）：\n");
            int n = 0;
            for (String[] p : PATTERNS) {
                int at = indexOf(ro, p[0].getBytes(StandardCharsets.UTF_8));
                if (at >= 0) {
                    sb.append("      [").append(p[1]).append("] \"").append(p[0])
                            .append("\" @0x").append(Integer.toHexString(at))
                            .append("  → ").append(p[2]).append('\n');
                    n++;
                }
            }
            if (n == 0) sb.append("      （无命中）\n");
            sb.append('\n');
        } catch (Throwable t) {
            sb.append("  ⚠ 扫描异常：").append(t).append('\n');
        }
        return sb.toString();
    }

    private static List<Sec> readSections(RandomAccessFile raf, long shoff, int entsize,
                                          int shnum, boolean le) throws Exception {
        byte[] raw = readAt(raf, shoff, shnum * entsize);
        List<Sec> out = new ArrayList<>();
        for (int i = 0; i < shnum; i++) {
            int o = i * entsize;
            Sec s = new Sec();
            s.type = (int) rd(raw, o + 4, 4, le);
            s.addr = rd(raw, o + 16, 8, le);
            s.off = rd(raw, o + 24, 8, le);
            s.size = rd(raw, o + 32, 8, le);
            s.link = rd(raw, o + 40, 4, le);
            s.info = (int) rd(raw, o + 44, 4, le);
            s.entsize = rd(raw, o + 56, 8, le);
            out.add(s);
        }
        // 节名字符串表：优先用 e_shstrndx 指向的节，否则退化为最后一个 SHT_STRTAB
        Sec strTab = null;
        long shstrndx = -1;
        // 由调用方传入不可得，这里用「最后一个非空 STRTAB」启发式
        for (Sec s : out) if (s.type == 3 && s.size > 0) strTab = s;
        if (strTab != null) {
            byte[] names = readAt(raf, strTab.off, (int) Math.min(strTab.size, 1 << 20));
            for (int i = 0; i < shnum; i++) {
                int o = i * entsize;
                long nameOff = rd(raw, o, 4, le);
                out.get(i).name = cstr(names, (int) nameOff);
            }
        }
        return out;
    }

    /** 由 .rela.plt + .plt 还原 PLT 桩地址 → 导入符号名。 */
    private static Map<Long, String> buildPltMap(RandomAccessFile raf, Sec plt, Sec relaPlt,
                                                 Sec dynsym, Sec dynstr, boolean le) throws Exception {
        Map<Long, String> map = new LinkedHashMap<>();
        if (relaPlt.entsize <= 0) return map;
        int cnt = (int) (relaPlt.size / relaPlt.entsize);
        byte[] rela = readAt(raf, relaPlt.off, (int) Math.min(relaPlt.size, 8 << 20));
        byte[] dsym = readAt(raf, dynsym.off, (int) Math.min(dynsym.size, 8 << 20));
        byte[] dstr = readAt(raf, dynstr.off, (int) Math.min(dynstr.size, 4 << 20));
        int syEnt = dynsym.entsize > 0 ? (int) dynsym.entsize : 24;
        int rEnt = (int) relaPlt.entsize;
        for (int i = 0; i < cnt; i++) {
            int o = i * rEnt;
            long info = rd(rela, o + 8, 8, le);
            int symIdx = (int) (info >>> 32);
            long stub = plt.addr + 16L * (i + 1);
            String nm = null;
            int so = symIdx * syEnt;
            if (so + syEnt <= dsym.length) {
                long nameOff = rd(dsym, so, 4, le);
                nm = cstr(dstr, (int) nameOff);
            }
            if (nm != null && !nm.isEmpty()) map.put(stub, nm);
        }
        return map;
    }

    /**
     * 回看调用点前若干条指令，还原 adrp+add / adrp+ldr 引用的字符串。
     *
     * @param text  .text 内容
     * @param va    调用点虚拟地址
     */
    private static List<String> stringsNear(RandomAccessFile raf, Sec text, Sec rodata,
                                            long va, boolean le) {
        List<String> out = new ArrayList<>();
        try {
            long start = Math.max(text.addr, va - 0x60);      // 回看约 24 条
            int off = (int) (start - text.addr);
            byte[] buf = readAt(raf, text.off + off, (int) (va - start));
            Map<Integer, Long> adrpReg = new LinkedHashMap<>();
            for (int i = 0; i + 4 <= buf.length; i += 4) {
                long ins = rd(buf, i, 4, true);
                long pc = start + i;
                // ADRP
                if ((ins & 0x9F000000L) == 0x90000000L) {
                    int rd = (int) (ins & 0x1F);
                    long immlo = (ins >>> 29) & 0x3;
                    long immhi = (ins >>> 5) & 0x7FFFF;
                    long imm = (immhi << 2) | immlo;
                    if ((imm & (1L << 20)) != 0) imm -= (1L << 21);
                    long page = (pc & ~0xFFFL) + (imm << 12);
                    adrpReg.put(rd, page);
                    continue;
                }
                int rn = (int) ((ins >>> 5) & 0x1F);
                Long page = adrpReg.get(rn);
                if (page == null) continue;
                // ADD (imm64) #imm12
                long opAdd = ins & 0xFF800000L;
                if (opAdd == 0x91000000L || opAdd == 0x91400000L) {
                    long imm12 = (ins >>> 10) & 0xFFF;
                    if (opAdd == 0x91400000L) imm12 <<= 12;
                    String s = readStringAt(raf, page + imm12, rodata);
                    if (s != null) out.add(s);
                    continue;
                }
                // LDR (imm64, unsigned offset)
                if ((ins & 0xFFC00000L) == 0xF9400000L) {
                    long imm12 = (ins >>> 10) & 0xFFF;
                    long p = page + (imm12 * 8);
                    if (p >= rodata.addr && p < rodata.addr + rodata.size) {
                        byte[] ptr = readAt(raf, rodata.off + (p - rodata.addr), 8);
                        long target = rd(ptr, 0, 8, true);
                        String s = readStringAt(raf, target, rodata);
                        if (s != null) out.add(s);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String readStringAt(RandomAccessFile raf, long va, Sec rodata) {
        try {
            if (va < rodata.addr || va >= rodata.addr + rodata.size) return null;
            long off = rodata.off + (va - rodata.addr);
            byte[] head = readAt(raf, off, 200);
            int end = 0;
            while (end < head.length && head[end] != 0) end++;
            if (end < 3) return null;
            String s = new String(head, 0, end, StandardCharsets.UTF_8);
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < 0x20 || c == 0x7F) return null;
            }
            return s;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从候选里挑信息量最大的字符串。 */
    private static String pickBest(List<String> ss) {
        if (ss == null || ss.isEmpty()) return null;
        String best = null;
        int bestScore = -1;
        for (String s : ss) {
            int score = 0;
            if (s.startsWith("/")) score += 6;
            if (s.contains("%")) score += 1;
            if (s.startsWith("%")) score -= 3;
            if (s.length() > 3 && s.length() < 80) score += 3;
            if (s.matches("^[A-Za-z0-9_./%\\-]+$")) score += 1;
            if (score > bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    /** 短标识符启发式：疑似设备/驱动名（小写+数字，长度 3~12）。 */
    private static List<String> shortIdentCandidates(byte[] ro, long base) {
        List<String> out = new ArrayList<>();
        String[] deny = {"null", "true", "false", "void", "char", "int", "long", "float",
                "const", "std", "end", "size", "data", "text", "node", "main", "init"};
        Set<String> seen = new LinkedHashSet<>();
        int i = 0;
        while (i < ro.length && out.size() < 24) {
            if (ro[i] < 0x21 || ro[i] > 0x7E) { i++; continue; }
            int j = i;
            while (j < ro.length && ro[j] >= 0x21 && ro[j] <= 0x7E) j++;
            int len = j - i;
            if (len >= 5 && len <= 12) {
                String s = new String(ro, i, len, StandardCharsets.ISO_8859_1);
                boolean ok = s.matches("[A-Za-z][A-Za-z0-9]{4,11}");
                boolean lowerish = s.equals(s.toLowerCase()) || s.matches("[a-z]+[A-Z].*");
                if (ok && lowerish && !s.contains(".") && !containsAny(s, deny) && !seen.contains(s)) {
                    // 排除常见英文/符号噪声：要求同分区内与 /dev 邻近（简单用出现次数>=1）
                    seen.add(s);
                    out.add(s);
                }
            }
            i = j + 1;
        }
        return out;
    }

    private static boolean containsAny(String s, String[] arr) {
        String l = s.toLowerCase();
        for (String a : arr) if (l.contains(a)) return true;
        return false;
    }

    private static String oneLine(String s) {
        String t = s.replace("\r", "").replace("\n", "\\n");
        return t.length() > 90 ? t.substring(0, 90) + "…" : t;
    }

    // ==================== 通用 ====================

    private static long rd(byte[] b, int off, int len, boolean le) {
        long v = 0;
        if (le) {
            for (int i = len - 1; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFFL);
        } else {
            for (int i = 0; i < len; i++) v = (v << 8) | (b[off + i] & 0xFFL);
        }
        return v;
    }

    private static byte[] readAt(RandomAccessFile raf, long off, int len) throws Exception {
        byte[] b = new byte[Math.max(0, len)];
        raf.seek(off);
        int got = 0;
        while (got < b.length) {
            int n = raf.read(b, got, b.length - got);
            if (n <= 0) break;
            got += n;
        }
        if (got < b.length) {
            byte[] c = new byte[got];
            System.arraycopy(b, 0, c, 0, got);
            return c;
        }
        return b;
    }

    private static String cstr(byte[] b, int off) {
        if (off < 0 || off >= b.length) return null;
        int end = off;
        while (end < b.length && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        if (needle.length == 0 || hay.length < needle.length) return -1;
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
