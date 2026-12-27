package cn.mhook.lidump;

import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import cn.mhook.mhook.xposed.dump.CodeItemBackfiller;
import cn.mhook.mhook.xposed.dump.MethodActiveCaller;

/**
 * 原生脱壳任务调度（目标进程内运行）。
 * 由 StartDump.init() 在检测到 dump/lidump.json 时启动；后台线程执行，不阻塞主线程。
 */
public final class LidumpRunner {
    private static final String TAG = "mHookPro-Lidump";
    private static volatile boolean sStarted;
    private static volatile boolean sRunning;

    public static void startIfConfigured(final ClassLoader cl, final File dumpRoot) {
        if (dumpRoot == null || !dumpRoot.exists()) return;
        synchronized (LidumpRunner.class) {
            if (sStarted) return;
            sStarted = true;
        }
        new Thread(new Runnable() {
            @Override public void run() { loop(cl, dumpRoot); }
        }, "mhook-lidump").start();
    }

    private static void loop(ClassLoader cl, File dumpRoot) {
        File marker = new File(dumpRoot, LidumpConfig.MARKER_NAME);
        try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
        boolean first = true;
        while (true) {
            try {
                File cfgFile = new File(dumpRoot, LidumpConfig.FILE_NAME);
                boolean marked = marker.exists();
                if (cfgFile.exists() && (first || marked)) {
                    if (marked) marker.delete();
                    if (!sRunning) {
                        LidumpConfig cfg = LidumpConfig.read(cfgFile);
                        if (cfg != null && cfg.isNative()) runOnce(cfg, dumpRoot, cl);
                    }
                } else if (!cfgFile.exists() && marked) {
                    marker.delete();
                }
            } catch (Throwable t) {
                Log.w(TAG, "loop", t);
            }
            first = false;
            try { Thread.sleep(700); } catch (InterruptedException ignored) { return; }
        }
    }

    private static void runOnce(LidumpConfig cfg, File dumpRoot, ClassLoader cl) {
        sRunning = true;
        File li = new File(dumpRoot, cfg.outSubDir);
        if (!li.exists()) li.mkdirs();
        chmod(li, 0777);
        long started = System.currentTimeMillis();
        JSONObject res = new JSONObject();
        try {
            res.put("state", "running");
            res.put("mode", cfg.mode);
            res.put("preset", cfg.preset);
            res.put("startedAt", started);
            res.put("standardDex", countDex(dumpRoot));
            res.put("nativeDex", 0);
            res.put("soCount", 0);
            res.put("memCount", 0);
            res.put("filledMethods", 0);
            res.put("message", "开始分析");
            res.put("error", "");
            writeResult(li, res);
            log(li, "=== lidump start mode=" + cfg.mode + " preset=" + cfg.preset
                    + " level=" + cfg.activeLevel + " modes=" + cfg.modes
                    + " sdk=" + Build.VERSION.SDK_INT + " abi=" + (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?"));
            if (!NativeDumper.available()) {
                fail(li, res, "liblidump 加载失败（ABI 支持：" + NativeDumper.loadError() + "）");
                return;
            }

            File dexDir = new File(li, "dex");
            File snapDir = new File(li, "_snapshot");
            File soDir = new File(li, "so");
            File memDir = new File(li, "mem");
            deleteDir(dexDir);
            deleteDir(snapDir);
            deleteDir(soDir);
            deleteDir(memDir);
            dexDir.mkdirs();
            chmod(dexDir, 0777);

            int dexCount;
            int filled = 0;
            if (cfg.isActive()) {
                snapDir.mkdirs();
                chmod(snapDir, 0777);
                long t0 = System.currentTimeMillis();
                int raw0 = NativeDumper.dumpAllDex(snapDir.getAbsolutePath(), 0x70, cfg.dedupe ? 1 : 0);
                int mod0 = filterModuleDex(snapDir);
                int n0 = countDex(snapDir);
                log(li, "预扫描 dex " + n0 + " 个（原始 " + raw0 + "，剔除模块 dex " + mod0
                        + "，供类名提取，用时 " + (System.currentTimeMillis() - t0) + "ms）");
                Map<String, Long> before = snapshotMtimes(snapDir);

                // 入口类预热
                String[] entries = PackerPresets.entryClasses("auto".equals(cfg.preset) ? "auto" : cfg.preset);
                int hit = 0;
                for (String n : entries) {
                    try {
                        Class.forName(n, true, cl);
                        hit++;
                        log(li, "入口类预热命中: " + n);
                    } catch (Throwable ignored) {
                    }
                }
                log(li, "入口类预热完成 hit=" + hit + "/" + entries.length + " preset=" + cfg.preset);

                long tc0 = System.currentTimeMillis();
                Set<String> names = ClassCollector.collect(cl, snapDir.getAbsolutePath());
                log(li, "类名候选 " + names.size() + " 个（收集用时 " + (System.currentTimeMillis() - tc0) + "ms）");
                long budgetMs = cfg.activeBudgetMs;
                long ta0 = System.currentTimeMillis();
                if ("conservative".equals(cfg.activeLevel)) {
                    List<String> descs = new ArrayList<>(names.size());
                    for (String name : names) {
                        if (name != null && !name.isEmpty()) descs.add("L" + name.replace('.', '/') + ";");
                    }
                    // 保守模式只做 <clinit> + 无参构造器（不调任意方法），且跳过第三方 SDK 前缀
                    long idx = MethodActiveCaller.runSafe(cl, descs, (int) budgetMs, 0);
                    log(li, "保守主动调用完成 idx=" + idx + "/" + descs.size() + "（clinit+无参构造） budget=" + budgetMs + "ms");
                    filled = CodeItemBackfiller.backfillDir(snapDir, cl);
                } else {
                    int invoked = invokeAggressive(cl, names, budgetMs, li);
                    log(li, "激进主动调用完成 invoked=" + invoked + " budget=" + budgetMs + "ms");
                    filled = CodeItemBackfiller.backfillDir(snapDir, cl);
                }
                log(li, "主动调用完成 用时 " + (System.currentTimeMillis() - ta0) + "ms，code_item 回填方法数 " + filled);

                // 回填改动过的快照 dex 也纳入产物（部分抽取壳运行时解密结果存在 ArtMethod，而不是内存镜像）
                copyChanged(snapDir, dexDir, before);

                long t1 = System.currentTimeMillis();
                int raw1 = NativeDumper.dumpAllDex(dexDir.getAbsolutePath(), 0x70, cfg.dedupe ? 1 : 0);
                int mod1 = filterModuleDex(dexDir);
                dexCount = countDex(dexDir);
                log(li, "二次扫描 dex " + dexCount + " 个（原始 " + raw1 + "，剔除模块 dex " + mod1
                        + "，用时 " + (System.currentTimeMillis() - t1) + "ms）");
            } else {
                long t0 = System.currentTimeMillis();
                int raw = NativeDumper.dumpAllDex(dexDir.getAbsolutePath(), 0x70, cfg.dedupe ? 1 : 0);
                int mod = filterModuleDex(dexDir);
                dexCount = countDex(dexDir);
                log(li, "原生扫描 dex " + dexCount + " 个（原始 " + raw + "，剔除模块 dex " + mod
                        + "，用时 " + (System.currentTimeMillis() - t0) + "ms）");
            }

            int fixed = 0;
            if (cfg.fix) {
                File[] fs = dexDir.listFiles();
                if (fs != null) {
                    for (File f : fs) {
                        if (f.isFile() && f.getName().endsWith(".dex") && DexFixer.fix(f)) fixed++;
                    }
                }
                log(li, "dex 修复 " + fixed + "/" + dexCount);
            }

            int soCount = 0, memCount = 0;
            boolean injectOk = false;
            String toolMsg = "";
            File mapsOut = new File(li, "maps.txt");
            if (cfg.hasMode(LidumpConfig.MODE_MAPS)) {
                int r = NativeDumper.dumpMaps(li.getAbsolutePath());
                log(li, "Dump Maps -> " + (r == 0 ? "ok " + mapsOut.getAbsolutePath() : "fail " + r));
            }
            if (cfg.hasMode(LidumpConfig.MODE_SO)) {
                soDir.mkdirs();
                chmod(soDir, 0777);
                soCount = dumpSo(cfg, soDir, li);
                log(li, "Dump So 完成 " + soCount + " 个");
            }
            if (cfg.hasMode(LidumpConfig.MODE_MEMORY)) {
                memDir.mkdirs();
                chmod(memDir, 0777);
                memCount = dumpMemory(cfg, memDir, li);
                log(li, "Dump Memory 完成 " + memCount + " 段");
            }
            if (cfg.hasMode(LidumpConfig.MODE_INJECT) && cfg.injectPath != null && !cfg.injectPath.isEmpty()) {
                String err = NativeDumper.injectSo(cfg.injectPath);
                injectOk = err == null;
                toolMsg = injectOk ? "；Inject So 成功" : "；Inject So 失败: " + err;
                log(li, injectOk ? "Inject So 成功: " + cfg.injectPath : "Inject So 失败: " + err);
            }

            long finished = System.currentTimeMillis();
            res.put("state", "done");
            res.put("finishedAt", finished);
            res.put("nativeDex", dexCount);
            res.put("soCount", soCount);
            res.put("memCount", memCount);
            res.put("filledMethods", filled);
            res.put("message", "完成" + toolMsg + "（" + (finished - started) + "ms）");
            res.put("error", "");
            writeResult(li, res);
            log(li, "=== lidump done dex=" + dexCount + " filled=" + filled + " so=" + soCount
                    + " mem=" + memCount + (injectOk ? " inject=ok" : ""));
        } catch (Throwable t) {
            try {
                fail(li, res, String.valueOf(t));
            } catch (Throwable ignored) {
            }
            log(li, "lidump failed: " + Log.getStackTraceString(t));
        } finally {
            sRunning = false;
        }
    }

    // ---- 模块 dex 识别：与模块 APK 的类集合比对 ----
    // 模块自身 dex 被 LSPosed 载入目标进程后会被原生扫描一起拖出（实测 3 个 dex、约 27MB、24,614 类）。
    // 不能按类名前缀过滤：小翼管家等目标应用自己也带 BRVAH/QMUI 等库，会误删目标 dex。
    // 可靠做法：读取模块 APK 的全部 classes*.dex 类描述符集合，一个被扫出的 dex 若所有类都在该集合内
    // （允许 2% 偏差），即判定为模块 dex 删除。

    private static volatile Set<String> sModuleClasses;
    private static volatile boolean sModuleClassesTried;

    private static Set<String> moduleClasses() {
        if (sModuleClassesTried) return sModuleClasses;
        synchronized (LidumpRunner.class) {
            if (sModuleClassesTried) return sModuleClasses;
            sModuleClassesTried = true;
            Set<String> set = new java.util.HashSet<>();
            try {
                String apk = moduleApkPath();
                if (apk != null) {
                    try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(apk)) {
                        java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                        while (en.hasMoreElements()) {
                            java.util.zip.ZipEntry e = en.nextElement();
                            String n = e.getName();
                            if (!e.isDirectory() && n.startsWith("classes") && n.endsWith(".dex")) {
                                byte[] d = readZipEntry(zf, e);
                                if (d != null) collectDexClassNames(d, set);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            sModuleClasses = set.isEmpty() ? null : set;
            return sModuleClasses;
        }
    }

    private static String moduleApkPath() {
        // 先复用 NativeDumper 的多来源解析（PackageManager → 模块 classloader 的 module= → CodeSource）。
        // 仅走 getSystemContext().getPackageManager() 时，在瑞幸等包可见性受限的目标进程里会返回 null，
        // 导致模块类集合为空、过滤失效（原生扫描多出 3 个模块 dex / 14,948 个类）。
        try {
            String p = NativeDumper.moduleApkPath();
            if (p != null && !p.isEmpty()) return p;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method cur = at.getDeclaredMethod("currentActivityThread");
            cur.setAccessible(true);
            Object th = cur.invoke(null);
            if (th != null) {
                Method gsc = th.getClass().getDeclaredMethod("getSystemContext");
                gsc.setAccessible(true);
                android.content.Context sys = (android.content.Context) gsc.invoke(th);
                if (sys != null) {
                    android.content.pm.ApplicationInfo ai = sys.getPackageManager()
                            .getApplicationInfo("xm.mhook.pro", 0);
                    if (ai != null && ai.sourceDir != null && !ai.sourceDir.isEmpty()) {
                        return ai.sourceDir;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 删除目录内属于模块的 dex，返回删除个数。 */
    private static int filterModuleDex(File dir) {
        if (dir == null) return 0;
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        Set<String> mod = moduleClasses();
        if (mod == null) return 0;
        int removed = 0;
        for (File f : fs) {
            if (!f.isFile() || !f.getName().endsWith(".dex")) continue;
            try {
                byte[] d = readFile(f);
                if (d != null && (isModuleDex(d, mod) || isFrameworkDex(d)) && f.delete()) removed++;
            } catch (Throwable ignored) {
            }
        }
        return removed;
    }

    /** LSPosed/Xposed 注入到目标进程的 API dex（如 177 类的混淆 XposedBridge dex、xposed/dummy 2 类、Empty 1 类），非目标代码。 */
    private static boolean isFrameworkDex(byte[] dex) {
        if (dex == null || dex.length < 0x70) return false;
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x') return false;
        int n = le32(dex, 0x60);
        if (n <= 0 || n > 4000) return false;
        // 小桩：xposed/dummy/* 或 Empty
        if (n <= 4) {
            boolean allStub = true;
            int strIdsOff = le32(dex, 0x3C);
            int typeIdsOff = le32(dex, 0x44);
            int off = le32(dex, 0x64);
            for (int i = 0; i < n; i++) {
                String desc = dexClassDesc(dex, off + i * 32, strIdsOff, typeIdsOff);
                if (desc == null || !(desc.startsWith("Lxposed/") || desc.equals("LEmpty;"))) {
                    allStub = false;
                    break;
                }
            }
            if (allStub) return true;
        }
        // LSPosed API dex（类名可能被混淆，但字符串池里保留 org.lsposed.lspd / XposedBridge）
        if (new String(dex, java.nio.charset.StandardCharsets.ISO_8859_1).contains("org.lsposed.lspd")
                && new String(dex, java.nio.charset.StandardCharsets.ISO_8859_1).contains("XposedBridge")) {
            return true;
        }
        return false;
    }

    private static boolean isModuleDex(byte[] dex, Set<String> mod) {
        if (dex == null || dex.length < 0x70) return false;
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x') return false;
        int strIdsOff = le32(dex, 0x3C);
        int typeIdsOff = le32(dex, 0x44);
        int n = le32(dex, 0x60);
        int off = le32(dex, 0x64);
        if (strIdsOff <= 0 || typeIdsOff <= 0 || n <= 0 || off <= 0) return false;
        int allowedMiss = n / 50;      // 允许 2% 偏差（运行时 dex 字节可能被 ART 轻改，类集合不变）
        int hit = 0;
        int miss = 0;
        for (int i = 0; i < n; i++) {
            int cd = off + i * 32;
            if (cd < 0 || cd + 32 > dex.length) break;
            String desc = dexClassDesc(dex, cd, strIdsOff, typeIdsOff);
            if (desc != null && mod.contains(desc)) {
                hit++;
            } else {
                miss++;
                if (miss > allowedMiss) return false;   // 目标 dex：遇到非模块类即判定
            }
        }
        return hit > 0;
    }

    private static void collectDexClassNames(byte[] dex, Set<String> out) {
        if (dex == null || dex.length < 0x70) return;
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x') return;
        int strIdsOff = le32(dex, 0x3C);
        int typeIdsOff = le32(dex, 0x44);
        int n = le32(dex, 0x60);
        int off = le32(dex, 0x64);
        if (strIdsOff <= 0 || typeIdsOff <= 0 || n <= 0 || off <= 0) return;
        for (int i = 0; i < n; i++) {
            int cd = off + i * 32;
            if (cd < 0 || cd + 32 > dex.length) break;
            String desc = dexClassDesc(dex, cd, strIdsOff, typeIdsOff);
            if (desc != null) out.add(desc);
        }
    }

    private static String dexClassDesc(byte[] dex, int cd, int strIdsOff, int typeIdsOff) {
        try {
            int classIdx = le32(dex, cd);
            int tpos = typeIdsOff + classIdx * 4;
            if (tpos < 0 || tpos + 4 > dex.length) return null;
            int typeIdx = le32(dex, tpos);
            int spos = strIdsOff + typeIdx * 4;
            if (spos < 0 || spos + 4 > dex.length) return null;
            int dataOff = le32(dex, spos);
            if (dataOff <= 0 || dataOff >= dex.length) return null;
            int[] p = new int[]{dataOff};
            uleb(dex, p);               // utf16_size
            int s = p[0];
            int e = s;
            while (e < dex.length && dex[e] != 0) e++;
            if (e <= s) return null;
            return new String(dex, s, e - s, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readZipEntry(java.util.zip.ZipFile zf, java.util.zip.ZipEntry e) {
        try (java.io.InputStream in = zf.getInputStream(e)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readFile(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            long len = f.length();
            if (len <= 0 || len > (64L << 20)) return null;
            byte[] b = new byte[(int) len];
            int off = 0, r;
            while (off < b.length && (r = in.read(b, off, b.length - off)) > 0) off += r;
            return off == b.length ? b : java.util.Arrays.copyOf(b, off);
        } catch (Throwable t) {
            return null;
        }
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

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static void fail(File li, JSONObject res, String error) {
        try {
            res.put("state", "failed");
            res.put("finishedAt", System.currentTimeMillis());
            res.put("message", "分析失败");
            res.put("error", error == null ? "未知错误" : error);
            writeResult(li, res);
        } catch (Throwable ignored) {
        }
    }

    private static void writeResult(File li, JSONObject res) {
        try {
            if (!li.exists()) li.mkdirs();
            File f = new File(li, "result.json");
            try (FileOutputStream fo = new FileOutputStream(f, false)) {
                fo.write(res.toString().getBytes(StandardCharsets.UTF_8));
            }
            chmod(f, 0666);
            chmod(li, 0777);
        } catch (Throwable ignored) {
        }
    }

    private static void log(File li, String line) {
        try {
            if (!li.exists()) li.mkdirs();
            File f = new File(li, "lidump_log.txt");
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            try (FileOutputStream fo = new FileOutputStream(f, true)) {
                fo.write(("[" + ts + "] " + line + "\n").getBytes(StandardCharsets.UTF_8));
            }
            chmod(f, 0666);
        } catch (Throwable ignored) {
        }
    }

    private static void chmod(File f, int mode) {
        try {
            android.system.Os.chmod(f.getAbsolutePath(), mode);
        } catch (Throwable ignored) {
        }
    }

    private static int countDex(File dir) {
        if (dir == null) return 0;
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (f.isFile() && f.getName().endsWith(".dex")) n++;
        }
        return n;
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isDirectory()) deleteDir(f);
                else f.delete();
            }
        }
        dir.delete();
    }

    private static Map<String, Long> snapshotMtimes(File dir) {
        Map<String, Long> m = new LinkedHashMap<>();
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && f.getName().endsWith(".dex")) m.put(f.getName(), f.lastModified());
            }
        }
        return m;
    }

    private static void copyChanged(File snap, File dst, Map<String, Long> before) {
        File[] fs = snap.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (!f.isFile() || !f.getName().endsWith(".dex")) continue;
            Long old = before.get(f.getName());
            if (old != null && f.lastModified() > old) {
                try {
                    File out = new File(dst, "filled_" + f.getName());
                    try (FileInputStream in = new FileInputStream(f);
                         FileOutputStream fo = new FileOutputStream(out)) {
                        byte[] buf = new byte[65536];
                        int r;
                        while ((r = in.read(buf)) > 0) fo.write(buf, 0, r);
                    }
                    chmod(out, 0666);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static int dumpSo(LidumpConfig cfg, File soDir, File li) throws IOException {
        String list = NativeDumper.listModules("\n", cfg.soFilter == null ? "" : cfg.soFilter);
        if (list == null || list.isEmpty()) return 0;
        int ok = 0;
        StringBuilder index = new StringBuilder();
        for (String path : list.split("\n")) {
            if (path.isEmpty()) continue;
            boolean sys = path.contains("/system/") || path.contains("/vendor/") || path.contains("/apex/");
            if (cfg.soSizeMode == 1 && sys) continue;
            String base = path.substring(path.lastIndexOf('/') + 1);
            long sz = NativeDumper.dumpModule(path, soDir.getAbsolutePath());
            if (sz > 0) {
                ok++;
                File f = new File(soDir, base);
                chmod(f, 0666);
                index.append(base).append('\t').append(sz).append('\t').append(path).append('\n');
            }
        }
        try (FileOutputStream fo = new FileOutputStream(new File(soDir, "so_index.txt"))) {
            fo.write(index.toString().getBytes(StandardCharsets.UTF_8));
        }
        chmod(new File(soDir, "so_index.txt"), 0666);
        return ok;
    }

    private static int dumpMemory(LidumpConfig cfg, File memDir, File li) throws IOException {
        String mode = cfg.memoryMode == null ? "all" : cfg.memoryMode;
        if ("this".equals(mode)) {
            if (cfg.memAddr == 0 || cfg.memLen <= 0 || cfg.memLen > (256L << 20)) return 0;
            File f = new File(memDir, String.format("mem_%012x_%d.bin", cfg.memAddr, cfg.memLen));
            int r = NativeDumper.dumpMemory(f.getAbsolutePath(), cfg.memAddr, cfg.memLen);
            chmod(f, 0666);
            return r == 0 ? 1 : 0;
        }
        if ("keyword".equals(mode) && cfg.memKeyword != null && !cfg.memKeyword.isEmpty()) {
            int cnt = 0;
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/self/maps"))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.contains(cfg.memKeyword)) continue;
                    String[] p = line.trim().split("\\s+", 6);
                    if (p.length < 5 || !p[1].startsWith("r")) continue;
                    String[] rg = p[0].split("-");
                    if (rg.length != 2) continue;
                    long s, e;
                    try {
                        s = Long.parseLong(rg[0], 16);
                        e = Long.parseLong(rg[1], 16);
                    } catch (Throwable t) { continue; }
                    long len = e - s;
                    if (len <= 0 || len > (64L << 20)) continue;
                    File f = new File(memDir, String.format("mem_%012x_%d.bin", s, len));
                    if (NativeDumper.dumpMemory(f.getAbsolutePath(), s, len) == 0) {
                        cnt++;
                        chmod(f, 0666);
                    }
                    if (cnt >= 128) break;
                }
            }
            return cnt;
        }
        int n = NativeDumper.dumpAllMemory(memDir.getAbsolutePath(), 4096);
        File[] fs = memDir.listFiles();
        if (fs != null) for (File f : fs) chmod(f, 0666);
        return n;
    }

    /* ---------------- 激进模式（用户显式开启；风险自担，有预算限制） ---------------- */
    private static int invokeAggressive(ClassLoader cl, Set<String> names, long budgetMs, File li) {
        long deadline = System.currentTimeMillis() + Math.max(3000, budgetMs);
        Object unsafe = null;
        int invoked = 0, classes = 0;
        try {
            Class<?> uc = Class.forName("sun.misc.Unsafe");
            Field f = uc.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            unsafe = f.get(null);
        } catch (Throwable ignored) {
        }
        for (String name : names) {
            if (System.currentTimeMillis() > deadline) {
                log(li, "激进调用到达时间上限，提前结束");
                break;
            }
            if (name == null || PackerPresets.skipClass(name) || cn.mhook.mhook.xposed.dump.MethodActiveCaller.skipName(name)) continue;
            try {
                Class<?> c = Class.forName(name, true, cl);
                classes++;
                Object inst = null;
                try {
                    if (unsafe != null && !Modifier.isAbstract(c.getModifiers()) && !c.isInterface()) {
                        Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
                        inst = alloc.invoke(unsafe, c);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    for (Method m : c.getDeclaredMethods()) {
                        if (System.currentTimeMillis() > deadline) break;
                        int mod = m.getModifiers();
                        if (m.isSynthetic() || m.isBridge() || Modifier.isAbstract(mod) || Modifier.isNative(mod)) continue;
                        boolean stat = Modifier.isStatic(mod);
                        if (!stat && inst == null) continue;
                        try {
                            m.setAccessible(true);
                            m.invoke(stat ? null : inst, defaultArgs(m.getParameterTypes()));
                            invoked++;
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            } catch (Throwable ignored) {
            }
        }
        log(li, "激进调用类=" + classes + " 方法调用=" + invoked);
        return invoked;
    }

    private static Object[] defaultArgs(Class<?>[] types) {
        Object[] a = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t == int.class) a[i] = 0;
            else if (t == short.class) a[i] = (short) 0;
            else if (t == byte.class) a[i] = (byte) 0;
            else if (t == char.class) a[i] = (char) 0;
            else if (t == long.class) a[i] = 0L;
            else if (t == float.class) a[i] = 0f;
            else if (t == double.class) a[i] = 0d;
            else if (t == boolean.class) a[i] = false;
            else if (t == String.class) a[i] = "";
            else if (t.isArray()) a[i] = java.lang.reflect.Array.newInstance(t.getComponentType(), 0);
            else a[i] = null;
        }
        return a;
    }

    private LidumpRunner() {}
}
