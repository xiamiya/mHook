package cn.mhook.sodump;

import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import cn.mhook.sodump.core.DexDumper;
import cn.mhook.sodump.core.PersistentSu;
import cn.mhook.sodump.core.RootShell;
import cn.mhook.sodump.core.SoDumper;

/**
 * root 内存脱壳编排：找 pid → 冻结进程 → dump so / dex → 解冻 → 打包到 Download/mhook_dump。
 */
public final class SoDumpRunner {

    private static final Pattern PKG = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$");

    public static final class Config {
        public String pkg;
        public boolean so = true;
        public boolean dex = true;
        public boolean repair = true;
    }

    public static final class Outcome {
        public File zip;
        public File dir;
        public int soCount;
        public int dexCount;
        public int pid;
    }

    private SoDumpRunner() {
    }

    public static Outcome run(Config cfg) throws Exception {
        if (cfg == null || cfg.pkg == null || !PKG.matcher(cfg.pkg).matches()) {
            throw new IllegalArgumentException("包名不合法");
        }
        if (!cfg.so && !cfg.dex) {
            throw new IllegalArgumentException("至少开启一个模式");
        }
        Outcome out = new Outcome();
        PersistentSu su = new PersistentSu();
        int pid = -1;
        boolean stopped = false;
        try {
            if (!su.available()) {
                throw new IllegalStateException("未获得 root 权限，请先授权");
            }
            SoDumpHook.log("查找进程 " + cfg.pkg);
            pid = pickPid(cfg.pkg, su);
            if (pid <= 0) {
                throw new IllegalStateException("应用未运行，请先启动目标应用");
            }
            out.pid = pid;
            SoDumpHook.log("已锁定进程 pid=" + pid);

            File root = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "mhook_dump");
            if (!root.exists() && !root.mkdirs()) {
                throw new IllegalStateException("无法创建输出目录");
            }
            String tag = cfg.pkg + "_" + new SimpleDateFormat("MMdd_HHmmss", Locale.US)
                    .format(new Date());
            File work = new File(root, "sodump_" + tag);
            if (!work.exists() && !work.mkdirs()) {
                throw new IllegalStateException("无法创建输出目录");
            }
            out.dir = work;

            // 冻结目标，保证内存快照一致；异常时务必解冻
            su.exec("kill -STOP " + pid, 5000L);
            stopped = true;
            SoDumpHook.log("已暂停目标进程，开始导出");

            SoDumper.setEnabled(cfg.so);
            DexDumper.setEnabled(cfg.dex);
            DexDumper.setRepair(cfg.repair && cfg.dex);

            if (cfg.so) {
                SoDumpHook.log("模式：dump SO");
                SoDumper.DumpResult r = SoDumper.dump(cfg.pkg, pid, work, su);
                out.soCount = r.saved;
                SoDumpHook.log("SO 完成：导出 " + r.saved + " 个");
            }
            if (cfg.dex) {
                SoDumpHook.log("模式：脱 Dex" + (cfg.repair ? "（修复头）" : ""));
                DexDumper.DumpResult r = DexDumper.dump(cfg.pkg, pid, work, su);
                out.dexCount = r.saved;
                SoDumpHook.log("Dex 完成：导出 " + r.saved + " 个");
            }

            writeSummary(work, cfg, out);
            SoDumpHook.log("打包输出…");
            out.zip = zip(work, new File(root, tag + "_sodump.zip"));
            SoDumpHook.log("已生成 " + out.zip.getName());
            return out;
        } finally {
            if (stopped && pid > 0) {
                su.exec("kill -CONT " + pid, 5000L);
            }
            su.close();
        }
    }

    /** 多进程应用可能有多个 pid，取占用内存最大的那个（通常才是宿主进程）。 */
    private static int pickPid(String pkg, RootShell su) {
        RootShell.Result r = su.exec("pidof " + pkg + " 2>/dev/null", 10000L);
        List<Integer> pids = new ArrayList<>();
        for (String t : r.out.trim().split("\\s+")) {
            try {
                int v = Integer.parseInt(t);
                if (v > 0) {
                    pids.add(v);
                }
            } catch (Throwable ignored) {
            }
        }
        if (pids.isEmpty()) {
            return -1;
        }
        int best = pids.get(0);
        long bestRss = -1;
        for (int p : pids) {
            long rss = rss(su, p);
            if (rss > bestRss) {
                bestRss = rss;
                best = p;
            }
        }
        return best;
    }

    private static long rss(RootShell su, int pid) {
        RootShell.Result r = su.exec("cat /proc/" + pid + "/status 2>/dev/null | grep VmRSS", 5000L);
        String s = r.out.trim().replaceAll("[^0-9]", "");
        try {
            return s.isEmpty() ? 0 : Long.parseLong(s);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void writeSummary(File dir, Config cfg, Outcome out) {
        try (FileWriter w = new FileWriter(new File(dir, "summary.txt"))) {
            w.write("package: " + cfg.pkg + "\n");
            w.write("pid: " + out.pid + "\n");
            w.write("so_exported: " + out.soCount + "\n");
            w.write("dex_exported: " + out.dexCount + "\n");
            w.write("modes: so=" + cfg.so + " dex=" + cfg.dex + " repair=" + cfg.repair + "\n");
            w.write("time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date()) + "\n");
        } catch (Throwable ignored) {
        }
    }

    private static File zip(File dir, File zipFile) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            zipDir(dir, dir, zos);
        }
        return zipFile;
    }

    private static void zipDir(File base, File cur, ZipOutputStream zos) throws Exception {
        File[] children = cur.listFiles();
        if (children == null) {
            return;
        }
        for (File f : children) {
            if (f.isDirectory()) {
                zipDir(base, f, zos);
                continue;
            }
            String name = base.toURI().relativize(f.toURI()).getPath();
            zos.putNextEntry(new ZipEntry(name));
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    zos.write(buf, 0, n);
                }
            }
            zos.closeEntry();
        }
    }
}
