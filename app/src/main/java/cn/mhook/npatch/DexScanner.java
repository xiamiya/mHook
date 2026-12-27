package cn.mhook.npatch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 纯 Java dex 解析：扫描 dex 找继承 android.app.Application（含间接继承）的类。 */
public class DexScanner {

    public static List<String> findApplicationClasses(List<File> dexFiles) throws IOException {
        List<String> result = new ArrayList<>();
        for (String[] p : findApplicationHierarchy(dexFiles)) result.add(p[0]);
        return result;
    }

    /** 从继承链候选里挑真实 Application：剔壳代理 → 取叶子（最深派生）→ 优先父类也是候选的（真 app 类）。
     *  appPackage 非空时，优先选「包名 = 应用包名」的候选（应用自己的 Application 在应用包内，
     *  而 SDK/穿山甲/快手等辅助 Application 在各自 SDK 包内，避免选错）。 */
    /** 宿主/系统/框架包（沙箱分析会混入 BlackBox/mHook 自身类，必须排除）。 */
    public static boolean isHostOrFramework(String cls) {
        if (cls == null) return true;
        String l = cls.toLowerCase();
        return l.startsWith("top.niunaijun.") || l.startsWith("cn.mhook.")
                || l.startsWith("com.saurik.") || l.startsWith("de.robv.")
                || l.startsWith("android.") || l.startsWith("androidx.")
                || l.startsWith("java.") || l.startsWith("javax.")
                || l.startsWith("kotlin.") || l.startsWith("kotlinx.")
                || l.startsWith("com.android.") || l.startsWith("dalvik.")
                || l.startsWith("libcore.") || l.startsWith("org.apache.");
    }

    /** 清单里的 Application 是否为已知壳代理类名。 */
    public static boolean isShellProxyName(String name) {
        if (name == null || name.isEmpty()) return true;
        String l = name.toLowerCase();
        return l.contains("wrapperproxy") || l.contains("proxyapplication") || l.contains("stubapp")
                || l.contains("stub") || l.contains("shell") || l.contains("jiagu")
                || l.contains("secneo") || l.contains("secshell") || l.contains("s.h.e.l.l")
                || l.contains("bangcle") || l.contains("ijiami") || l.contains("legu")
                // 网易易盾 NIS：com.netease.nis.wrapper.MyApplication 不含 stub/shell/proxy 关键词
                || l.contains("netease") || l.contains("nis.wrapper")
                || l.contains("proxy");
    }
    public static String pickRealApplication(List<String[]> apps, String shellApp, String appPackage) {
        if (apps == null || apps.isEmpty()) return null;
        String shellLower = shellApp == null ? "" : toClassName(shellApp).toLowerCase();
        List<String[]> candidates = new ArrayList<>();
        for (String[] p : apps) {
            String cls = toClassName(p[0]);
            String sup = p[1] == null ? "" : toClassName(p[1]);
            String low = cls.toLowerCase();
            String supLow = sup.toLowerCase();
            if (low.equals(shellLower) || supLow.equals(shellLower)) continue;
            if (low.contains("wrapperproxy") || low.contains("proxyapplication")
                    || low.contains("stub") || low.contains("shell")) continue;
            if (isHostOrFramework(cls)) continue;
            candidates.add(p);
        }
        if (candidates.isEmpty()) return null;
        java.util.Set<String> supSet = new java.util.HashSet<>();
        for (String[] p : candidates) {
            if (p[1] != null) supSet.add(toClassName(p[1]));
        }
        List<String[]> leaves = new ArrayList<>();
        for (String[] p : candidates) {
            if (!supSet.contains(toClassName(p[0]))) leaves.add(p);
        }
        if (leaves.isEmpty()) leaves = candidates;
        // 通用打分（不依赖具体包名/路径词）：
        //  1) 主 Application 通常定义在主 dex（classes.dex）——按 dex 序号强力加权；
        //  2) 主 Application 常直接/间接继承应用自己的 Application 基类（父类也在候选里）；
        //  3) 类名通常以 Application 结尾。
        // 虚拟空间/插件/SDK 的辅助 Application 一般位于靠后的 dex，因此会被 dex 序号压下去。
        String[] best = null;
        int bestScore = Integer.MIN_VALUE;
        for (String[] p : leaves) {
            String cls = toClassName(p[0]);
            String low = cls.toLowerCase();
            String sup = p[1] == null ? "" : toClassName(p[1]);
            int di = 9999;
            if (p.length > 2) {
                try { di = Integer.parseInt(p[2]); } catch (Throwable ignored) { }
            }
            int score = -(di == 9999 ? 500 : Math.min(di, 50) * 20);
            boolean supIsCandidate = false;
            for (String[] q : candidates) {
                if (toClassName(q[0]).equals(sup)) { supIsCandidate = true; break; }
            }
            if (supIsCandidate) score += 40;
            if (low.endsWith("application")) score += 40;
            else if (low.endsWith("app")) score += 10;
            // 主 Application 基本落在应用自己的包名下；静态还原/叠加后 dex 序号不可靠，
            // 这里给包名匹配强力加权（否则会选中 SDK 里的 TTApplication 之类）
            if (appPackage != null && !appPackage.isEmpty()
                    && low.startsWith(appPackage.toLowerCase() + ".")) {
                score += 1000;
            }
            if (score > bestScore) { bestScore = score; best = p; }
        }
        return toClassName(best[0]);
    }

    /** 兼容旧签名。 */
    public static String pickRealApplication(List<String[]> apps, String shellApp) {
        return pickRealApplication(apps, shellApp, null);
    }

    private static String toClassName(String typeDescriptor) {
        if (typeDescriptor == null) return null;
        String s = typeDescriptor;
        if (s.startsWith("L") && s.endsWith(";")) {
            s = s.substring(1, s.length() - 1).replace('/', '.');
        }
        return s;
    }

    /** 返回 [类描述符, 直接父类描述符, dex 序号]，所有能沿继承链到达 android.app.Application 的类。
     *  dex 序号用于区分「主 dex 里的真正 Application」与「靠后 dex 里的虚拟空间/插件 Application」。 */
    public static List<String[]> findApplicationHierarchy(List<File> dexFiles) throws IOException {
        Map<String, String> supers = new HashMap<>();
        Map<String, Integer> dexIndex = new HashMap<>();
        int idx = 0;
        for (File f : dexFiles) {
            byte[] d = readFile(f);
            if (d.length < 0x70 || !(d[0] == 'd' && d[1] == 'e' && d[2] == 'x' && d[3] == '\n')) { idx++; continue; }
            try {
                int strSize = readU32(d, 0x38), strOff = readU32(d, 0x3C);
                int typeSize = readU32(d, 0x40), typeOff = readU32(d, 0x44);
                int clsSize = readU32(d, 0x60), clsOff = readU32(d, 0x64);
                for (int i = 0; i < clsSize; i++) {
                    int base = clsOff + i * 32;
                    String clsType = typeString(d, readU32(d, base), strSize, strOff, typeSize, typeOff);
                    String supType = typeString(d, readU32(d, base + 8), strSize, strOff, typeSize, typeOff);
                    if (clsType != null) {
                        supers.put(clsType, supType);
                        if (!dexIndex.containsKey(clsType)) dexIndex.put(clsType, idx);
                    }
                }
            } catch (Throwable ignored) {
            }
            idx++;
        }
        List<String[]> result = new ArrayList<>();
        for (Map.Entry<String, String> e : supers.entrySet()) {
            if (reachesApplication(e.getKey(), supers)) {
                Integer di = dexIndex.get(e.getKey());
                result.add(new String[]{e.getKey(), e.getValue(), String.valueOf(di == null ? 9999 : di)});
            }
        }
        return result;
    }

    private static boolean reachesApplication(String cls, Map<String, String> supers) {
        int depth = 0;
        String c = cls;
        while (c != null && depth++ < 10) {
            if ("Landroid/app/Application;".equals(c)) return true;
            c = supers.get(c);
        }
        return false;
    }

    private static String typeString(byte[] d, int typeIdx, int strSize, int strOff, int typeSize, int typeOff) {
        if (typeIdx >= typeSize) return null;
        int strIdx = readU32(d, typeOff + typeIdx * 4);
        if (strIdx >= strSize) return null;
        int off = readU32(d, strOff + strIdx * 4);
        int[] r = uleb(d, off);
        int p = r[1];
        int end = p;
        while (end < d.length && d[end] != 0) end++;
        return new String(d, p, end - p, java.nio.charset.StandardCharsets.UTF_8);
    }

    public static byte[] readFile(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private static int readU32(byte[] d, int o) {
        return (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8) | ((d[o + 2] & 0xFF) << 16) | ((d[o + 3] & 0xFF) << 24);
    }

    private static int[] uleb(byte[] d, int p) {
        int r = 0, s = 0;
        while (true) {
            int b = d[p] & 0xFF;
            p++;
            r |= (b & 0x7F) << s;
            if ((b & 0x80) == 0) break;
            s += 7;
        }
        return new int[]{r, p};
    }
}