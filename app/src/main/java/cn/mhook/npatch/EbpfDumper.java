package cn.mhook.npatch;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

import cn.mhook.msu.su;

/**
 * eBPF 深度脱壳（root 专属）。
 *
 * 原理：把 eBPF uprobe 挂到 libart 的解释器/Nterp/生命周期 上，在内核态被动抓取
 * 目标进程真正“执行过”的 DEX 与方法字节码，退出时回填被抽取的方法体。
 * 不注入目标进程、不 hook 目标代码，因此对壳的反调试/反 hook 基本隐形，
 * 适合抽取壳（梆梆/企业版乐固等）。
 *
 * 工具：chinleez/eBPFDexDumper-rs（GPL-3.0），已随应用打包为 assets/ebpf/eBPFDexDumper。
 */
public final class EbpfDumper {

    public interface Log {
        void log(String s);
    }

    /** 抓取倒计时回调（每秒一次），用于界面进度提示。 */
    public interface Tick {
        void onTick(int remainSec);
    }

    private static final String REMOTE = "/data/local/tmp/eBPFDexDumper";
    private static final String REMOTE_OUT = "/data/local/tmp/ebpf_out";
    private static final String SD_OUT = "/sdcard/Download/mhook_ebpf";

    private EbpfDumper() {
    }

    /** 仅支持 arm64（发布二进制为 aarch64）。 */
    public static boolean isSupported() {
        if (Build.SUPPORTED_ABIS == null) return false;
        for (String a : Build.SUPPORTED_ABIS) {
            if ("arm64-v8a".equals(a)) return true;
        }
        return false;
    }

    public static boolean hasRoot() {
        String out = su.getOutput("id");
        return out != null && out.contains("uid=0");
    }

    private static void say(Log log, String s) {
        if (log != null) log.log(s);
    }

    /** 释放 assets 里的二进制到私有目录。 */
    private static File localBinary(Context ctx, Log log) {
        File dir = new File(ctx.getFilesDir(), "ebpf");
        if (!dir.exists() && !dir.mkdirs()) {
            say(log, "无法创建目录 " + dir);
            return null;
        }
        File out = new File(dir, "eBPFDexDumper");
        if (out.isFile() && out.length() > 100000) {
            return out;
        }
        File tmp = new File(dir, "eBPFDexDumper.tmp");
        try (InputStream in = ctx.getAssets().open("ebpf/eBPFDexDumper");
             FileOutputStream os = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } catch (Throwable t) {
            cn.mhook.npatch.Err.log(t); say(log, "部署失败，任务已中止");
            try {
                tmp.delete();
            } catch (Throwable ignored) {
            }
            return null;
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) {
            tmp.delete();
            say(log, "重命名 eBPF 工具失败");
            return null;
        }
        return out;
    }

    /** 部署到 /data/local/tmp 并赋可执行权限。 */
    public static boolean deploy(Context ctx, Log log) {
        File local = localBinary(ctx, log);
        if (local == null) return false;
        if (!hasRoot()) {
            say(log, "需要 root 权限");
            return false;
        }
        su.getOutput("cp \"" + local.getAbsolutePath() + "\" " + REMOTE + " && chmod 755 " + REMOTE
                + " && chcon u:object_r:shell_exec:s0 " + REMOTE + " 2>/dev/null; true");
        String chk = su.getOutput("test -x " + REMOTE + " && echo MHOOK_OK || echo MHOOK_NO");
        if (chk == null || !chk.contains("MHOOK_OK")) {
            // 有些系统 su 读不到应用私有目录，改走 sdcard 中转
            say(log, "直接部署失败，尝试经 sdcard 中转...");
            File tmp = new File("/sdcard/Download/.mhook_ebpf_bin");
            if (copyFile(local, tmp)) {
                su.getOutput("cp \"" + tmp.getAbsolutePath() + "\" " + REMOTE + " && chmod 755 " + REMOTE);
                try {
                    tmp.delete();
                } catch (Throwable ignored) {
                }
                chk = su.getOutput("test -x " + REMOTE + " && echo MHOOK_OK || echo MHOOK_NO");
            }
        }
        boolean ok = chk != null && chk.contains("MHOOK_OK");
        say(log, ok ? "eBPF 工具已就绪：" + REMOTE : "eBPF 工具部署失败");
        return ok;
    }

    public static int dump(Context ctx, String pkg, File outDir, int seconds, Log log) {
        return dump(ctx, pkg, outDir, seconds, log, null);
    }

    /**
     * 运行 eBPF 脱壳：前台启动应用 -> 挂探针被动抓取 seconds 秒 -> 回填修复 -> 拷回 outDir。
     *
     * @return 拷贝到 outDir 的 dex 数量
     */
    public static int dump(Context ctx, String pkg, File outDir, int seconds, Log log, Tick tick) {
        if (pkg == null || pkg.isEmpty()) {
            say(log, "未知包名，无法 eBPF 脱壳");
            return 0;
        }
        if (!deploy(ctx, log)) return 0;

        say(log, "前台启动应用：" + pkg);
        su.getOutput("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1");
        try {
            Thread.sleep(3000);
        } catch (Throwable ignored) {
        }

        say(log, "eBPF 探针挂载中，抓取 " + seconds + "s（请保持应用在前台，多切换页面）...");
        final long endAt = System.currentTimeMillis() + seconds * 1000L;
        final java.util.concurrent.atomic.AtomicBoolean stop =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        if (tick != null) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (!stop.get()) {
                        int remain = (int) Math.max(0, (endAt - System.currentTimeMillis()) / 1000);
                        try {
                            tick.onTick(remain);
                        } catch (Throwable ignored) {
                        }
                        try {
                            Thread.sleep(1000);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }
        String cmd = "rm -rf " + REMOTE_OUT + "; timeout " + seconds + " " + REMOTE
                + " dump -n " + pkg + " -o " + REMOTE_OUT + " --auto-fix";
        String out = su.getOutput(cmd);
        stop.set(true);
        say(log, "抓取结束，正在回填/修复 dex...");
        if (out != null && !out.isEmpty()) {
            String[] lines = out.split("\n");
            int from = Math.max(0, lines.length - 12);
            for (int i = from; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (!ln.isEmpty()) say(log, "  " + ln);
            }
        }

        // 拷回 sdcard（优先 repair 目录修复后的 dex，再补上原始 dump）
        String cp = "rm -rf " + SD_OUT + "/" + pkg + "; mkdir -p " + SD_OUT + "/" + pkg
                + "; cp -f " + REMOTE_OUT + "/" + pkg + "/repair/*.dex " + SD_OUT + "/" + pkg + "/ 2>/dev/null"
                + "; cp -f " + REMOTE_OUT + "/" + pkg + "/*.dex " + SD_OUT + "/" + pkg + "/ 2>/dev/null"
                + "; ls " + SD_OUT + "/" + pkg + " 2>/dev/null | wc -l";
        String devCount = su.getOutput(cp);

        if (outDir.exists()) deleteRecursive(outDir);
        outDir.mkdirs();
        int n = copyDex(new File(SD_OUT, pkg), outDir);
        if (n > 0) {
            // 中转目录/工具输出用完即清，避免 Download 里留垃圾
            su.getOutput("rm -rf " + SD_OUT + " " + REMOTE_OUT + " 2>/dev/null; true");
        }
        // 结束目标进程，避免残留后台运行
        su.getOutput("am force-stop " + pkg + " 2>/dev/null; true");
        say(log, "eBPF 脱壳结束：拷回 " + n + " 个 dex"
                + (devCount != null ? "（设备端 " + devCount.trim() + " 个文件）" : ""));
        return n;
    }

    private static boolean copyFile(File in, File out) {
        try (InputStream is = new FileInputStream(in);
             FileOutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int copyDex(File from, File to) {
        File[] fs = from == null ? null : from.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (!f.isFile() || !f.getName().endsWith(".dex")) continue;
            if (copyFile(f, new File(to, f.getName()))) n++;
        }
        return n;
    }

    private static void deleteRecursive(File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File c : fs) deleteRecursive(c);
        }
        f.delete();
    }
}
