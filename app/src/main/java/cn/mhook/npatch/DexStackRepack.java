package cn.mhook.npatch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.Adler32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 模式 B（叠加脱壳 dex）：原包完全保留（壳 dex、壳 so/assets、清单、Application 全都不动），
 * 只把从壳里 dump 出来的真实 dex 按顺序追加为 classesN.dex。
 *
 * 为什么要修头：内存 dump 出来的 dex 常见 checksum/signature 不对，ART 会拒绝加载。
 *   signature = SHA-1(bytes[32..]) 写入 [12..32)
 *   checksum  = Adler32(bytes[12..]) 写入 [8..12)
 *
 * 为什么保留壳：壳负责解密、native 装载、资源重定向；删掉壳容易引入"装得上但跑不起来"。
 * 叠加只是"把真实代码也放进主 classpath"，谁的类先加载由壳决定，行为风险最低。
 */
public final class DexStackRepack {

    private DexStackRepack() {
    }

    public interface IProgress {
        void log(String s);
    }

    /** 收集目录下所有 dex（含子目录），按「classes.dex / classes2.dex / …」自然顺序排列。 */
    public static List<File> collect(File dir) {
        List<File> out = new ArrayList<>();
        collectInto(dir, out, 0);
        out.sort(Comparator.comparingInt(DexStackRepack::dexIndex)
                .thenComparing(f -> f.getName().toLowerCase()));
        return out;
    }

    private static void collectInto(File dir, List<File> out, int depth) {
        if (dir == null || depth > 4) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) {
                collectInto(f, out, depth + 1);
            } else if (f.getName().toLowerCase().endsWith(".dex") && f.length() >= 0x70) {
                out.add(f);
            }
        }
    }

    /** classes.dex=1、classes2.dex=2…；无法识别的名字排到最后（按原始顺序）。 */
    private static int dexIndex(File f) {
        String n = f.getName().toLowerCase();
        if (!n.endsWith(".dex")) return Integer.MAX_VALUE;
        String mid = n.substring(0, n.length() - 4);
        if (mid.startsWith("classes")) mid = mid.substring("classes".length());
        else if (mid.startsWith("class")) mid = mid.substring("class".length());
        if (mid.isEmpty()) return 1;
        try {
            return Integer.parseInt(mid.replaceAll("[^0-9]", ""));
        } catch (Throwable t) {
            return Integer.MAX_VALUE - 1;
        }
    }

    /**
     * @param src    原始 APK（原样保留其全部条目）
     * @param dexDir 脱壳得到的 dex 目录（可含子目录）
     * @param out    输出 APK（未签名，交给 FuxInjector 再注入并重签）
     */
    public static File build(File src, File dexDir, File out, IProgress prog) throws Exception {
        List<File> added = collect(dexDir);
        if (added.isEmpty()) throw new Exception("没有可叠加的 dex");

        File parent = out.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        if (out.exists() && !out.delete()) throw new Exception("无法覆盖输出文件");

        int maxIdx = maxDexIndex(src);
        int idx = maxIdx;
        int addedCount = 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        // 原包已有的 dex 内容也算"已存在"：避免把壳 dex 再追加一遍
        try (ZipFile zip = new ZipFile(src)) {
            for (var en = zip.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.getName().matches("classes\\d*\\.dex") && e.getSize() > 0) {
                    try (InputStream in = zip.getInputStream(e)) {
                        seen.add(sha1(in));
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        try (ZipFile zip = new ZipFile(src);
             ZipOutputStream zout = new ZipOutputStream(new FileOutputStream(out))) {
            byte[] buf = new byte[65536];
            for (var en = zip.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                String lower = name.toLowerCase();
                if (lower.startsWith("meta-inf/")
                        && (lower.endsWith(".sf") || lower.endsWith(".rsa")
                        || lower.endsWith(".dsa") || lower.endsWith(".ec")
                        || lower.equals("meta-inf/manifest.mf"))) {
                    continue;
                }
                ZipEntry ne = new ZipEntry(name);
                if ("resources.arsc".equalsIgnoreCase(name) || e.getMethod() == ZipEntry.STORED) {
                    ne.setMethod(ZipEntry.STORED);
                    ne.setSize(e.getSize());
                    ne.setCompressedSize(e.getSize());
                    ne.setCrc(e.getCrc());
                } else {
                    ne.setMethod(ZipEntry.DEFLATED);
                }
                zout.putNextEntry(ne);
                try (InputStream in = zip.getInputStream(e)) {
                    int n;
                    while ((n = in.read(buf)) != -1) zout.write(buf, 0, n);
                }
                zout.closeEntry();
            }

            for (File dex : added) {
                byte[] data = readAll(dex);
                if (!isDex(data)) {
                    if (prog != null) prog.log("  跳过非 dex 文件: " + dex.getName());
                    continue;
                }
                String h = sha1(data);
                if (!seen.add(h)) {
                    if (prog != null) prog.log("  跳过重复 dex: " + dex.getName());
                    continue;
                }
                data = fixDexHeader(data);
                idx++;
                String name = "classes" + idx + ".dex";
                ZipEntry ne = new ZipEntry(name);
                ne.setMethod(ZipEntry.DEFLATED);
                zout.putNextEntry(ne);
                zout.write(data);
                zout.closeEntry();
                addedCount++;
                if (prog != null) {
                    prog.log("  叠加 " + name + " <- " + dex.getName()
                            + " (" + (data.length / 1024) + " KB)");
                }
            }
        }
        if (addedCount == 0) {
            out.delete();
            throw new Exception("dump 里没有有效的 dex");
        }
        if (prog != null) {
            prog.log("  叠加完成：原 " + maxIdx + " 个 dex + 新增 " + addedCount
                    + " 个 → " + out.getName() + " (" + (out.length() / 1024 / 1024) + " MB)");
        }
        return out;
    }

    /** 原包已占用的最大 classesN 编号（classes.dex 记为 1）。 */
    public static int maxDexIndex(File apk) throws Exception {
        int maxIdx = 0;
        try (ZipFile zip = new ZipFile(apk)) {
            for (var e = zip.entries(); e.hasMoreElements(); ) {
                String n = e.nextElement().getName();
                if (n.equals("classes.dex")) {
                    maxIdx = Math.max(maxIdx, 1);
                } else if (n.startsWith("classes") && n.endsWith(".dex")) {
                    String mid = n.substring("classes".length(), n.length() - ".dex".length());
                    if (mid.matches("\\d+")) maxIdx = Math.max(maxIdx, Integer.parseInt(mid));
                }
            }
        }
        return maxIdx;
    }

    public static boolean isDex(byte[] d) {
        return d != null && d.length >= 0x70
                && d[0] == 'd' && d[1] == 'e' && d[2] == 'x' && d[3] == '\n';
    }

    /** 修正 dex 头（signature + checksum）。非 dex 直接返回。 */
    public static byte[] fixDexHeader(byte[] data) {
        if (!isDex(data)) return data;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(data, 32, data.length - 32);
            byte[] sig = md.digest();
            System.arraycopy(sig, 0, data, 12, 20);

            Adler32 adler = new Adler32();
            adler.update(data, 12, data.length - 12);
            long sum = adler.getValue();
            data[8] = (byte) (sum & 0xFF);
            data[9] = (byte) ((sum >> 8) & 0xFF);
            data[10] = (byte) ((sum >> 16) & 0xFF);
            data[11] = (byte) ((sum >> 24) & 0xFF);
        } catch (Throwable ignored) {
        }
        return data;
    }

    private static byte[] readAll(File f) throws Exception {
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(1024, f.length()))) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    private static String sha1(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(data);
            StringBuilder sb = new StringBuilder(40);
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String sha1(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        StringBuilder sb = new StringBuilder(40);
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
