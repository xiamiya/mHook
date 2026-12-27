package cn.mhook.activity;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.configuration.ClientConfiguration;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.entity.pm.InstallResult;

/**
 * 免root沙箱分析核心（复用 SandboxDumpActivity 的机制）：
 * 选APK → 装入沙箱静默运行 → 虚拟进程内自动 dump dex → 打包 zip 返回本地文件。
 */
public class SandboxDumpCore {

    public interface Progress {
        void log(String line);
    }

    private static volatile String sDumpLog = "";

    /** 执行沙箱分析，返回打包好的 zip（在 cache 目录）。失败抛异常。 */
    public static File dump(Context ctx, Uri apkUri, String pkg, Progress progress) throws Exception {
        // 模拟器/冷启动适配：确保 BlackBox 已初始化（部分环境 mHookApplication 的初始化未生效）
        try {
            if (BlackBoxCore.getContext() == null) {
                final Context appCtx = ctx.getApplicationContext();
                BlackBoxCore.get().doAttachBaseContext(appCtx, new ClientConfiguration() {
                    @Override
                    public String getHostPackageName() {
                        return appCtx.getPackageName();
                    }
                });
                BlackBoxCore.get().doCreate();
                progress.log("BlackBox 沙箱已初始化");
            }
        } catch (Throwable t) {
            progress.log(cn.mhook.npatch.Err.brief(t));
        }
        File apkFile = new File(ctx.getCacheDir(), "sb_" + System.currentTimeMillis() + ".apk");
        InputStream is = ctx.getContentResolver().openInputStream(apkUri);
        FileOutputStream fos = new FileOutputStream(apkFile);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        } finally {
            try { is.close(); } catch (Throwable ignored) { }
            try { fos.close(); } catch (Throwable ignored) { }
        }
        try {
            progress.log("正在安装 APK 到沙箱...");
            // BlackBox 系统服务可能尚未连接（冷启动后异步绑定），重试等待就绪
            InstallResult result = null;
            Throwable lastErr = null;
            for (int i = 0; i < 20; i++) {
                try {
                    result = BlackBoxCore.get().installPackageAsUser(apkFile, 0);
                    lastErr = null;
                    break;
                } catch (Throwable t) {
                    lastErr = t;
                    try {
                        Thread.sleep(1000);
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (lastErr != null) {
                throw new Exception("沙箱服务未就绪：" + lastErr);
            }
            if (result == null || !result.success || result.packageName == null) {
                String msg = result != null && result.msg != null ? result.msg : "安装失败";
                if (result != null && result.packageName != null) {
                    uninstall(result.packageName);
                }
                throw new Exception("沙箱安装失败：" + msg);
            }
            String currentPkg = result.packageName;
            progress.log("安装成功：" + currentPkg + "，正在静默启动...");
            // 静默启动：仅 initProcess，不拉起任何界面（与可正常脱壳的旧版一致）
            try {
                BlackBoxCore.getBActivityManager().initProcess(currentPkg, currentPkg, 0);
            } catch (Throwable ignored) {
            }
            final File outDir = new File(ctx.getFilesDir(), "sandbox_dump" + File.separator + currentPkg);
            progress.log("等待 dex 加载并动态分析（最长 120s）...");
            int dexCount = pollDump(outDir, progress);
            progress.log("动态分析完成，共 " + dexCount + " 个 dex，正在打包...");
            try {
                progress.log("动态分析器日志：\n" + safeTail(outDir));
            } catch (Throwable ignored) {
            }
            File zip = exportZipToCache(ctx, currentPkg, outDir);
            // 导出 zip 后原目录就没用了：立刻删掉，否则每个脱过的应用都会在 files/ 里留几十 MB
            try {
                deleteRecursive(outDir);
            } catch (Throwable ignored) {
            }
            try { BlackBoxCore.get().stopPackage(currentPkg, 0); } catch (Throwable ignored) { }
            uninstall(currentPkg);
            return zip;
        } finally {
            try { apkFile.delete(); } catch (Throwable ignored) { }
        }
    }

    private static void uninstall(String pkg) {
        try {
            BlackBoxCore.get().uninstallPackageAsUser(pkg, 0);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) {
                for (File c : fs) deleteRecursive(c);
            }
        }
        f.delete();
    }

    /** 轮询 dump 目录，dex 数量稳定 15s（且至少 25s）后返回；最多 90s。 */
    private static int pollDump(File outDir, Progress progress) {
        long start = System.currentTimeMillis();
        long timeout = 120 * 1000L;
        int lastCount = -1;
        long stableSince = start;
        boolean loggedTail = false;
        while (true) {
            try {
                int count = countDex(outDir);
                if (count != lastCount) {
                    lastCount = count;
                    stableSince = System.currentTimeMillis();
                    progress.log("已发现 " + count + " 个 dex（等待稳定）");
                } else {
                    long now = System.currentTimeMillis();
                    // 0 dex：透出动态分析器日志，便于判断动态分析器是否启动/是否读内存失败
                    if (!loggedTail && count == 0 && now - start > 12 * 1000L) {
                        loggedTail = true;
                        String tail = tailLog(outDir, 24);
                        if (tail != null && tail.length() > 0) {
                            progress.log("动态分析器日志：\n" + tail);
                        } else {
                            progress.log("动态分析器日志：无 → 虚拟进程内动态分析器未写入日志，应用可能未在沙箱成功启动（壳检测到虚拟环境/闪退）");
                        }
                    }
                    if (now - start > 45000L && lastCount > 0 && now - stableSince > 20000L) {
                        return lastCount;
                    }
                }
                if (System.currentTimeMillis() - start > timeout) {
                    return lastCount;
                }
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(1000);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String safeTail(File outDir) {
        try {
            String t = tailLog(outDir, 30);
            return (t == null || t.length() == 0)
                    ? "(无：虚拟进程内动态分析器未写日志，应用可能未在沙箱启动)"
                    : t;
        } catch (Throwable e) {
            return "(读取失败)";
        }
    }
    private static String tailLog(File outDir, int maxLines) {
        try {
            String all = readLogs(outDir);
            if (all == null || all.length() == 0) return null;
            String[] lines = all.split("\n");
            StringBuilder sb = new StringBuilder();
            int from = Math.max(0, lines.length - maxLines);
            for (int i = from; i < lines.length; i++) sb.append(lines[i]).append('\n');
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static int countDex(File dir) {
        File[] files = dir != null ? dir.listFiles() : null;
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (f.getName().endsWith(".dex")) n++;
        }
        return n;
    }

    /** 把 dump 目录的 dex 打包成 zip 到 cache，返回 zip 文件。 */
    private static File exportZipToCache(Context ctx, String pkg, File outDir) throws Exception {
        File[] files = outDir != null ? outDir.listFiles() : null;
        if (files == null || files.length == 0) {
                android.util.Log.e("mhook.internal", "no dex: " + safeTail(outDir));
                throw new Exception("没有脱到 dex");
            }
        List<File> dexes = new ArrayList<>();
        for (File f : files) {
            if (f.getName().endsWith(".dex")) dexes.add(f);
        }
        if (dexes.isEmpty()) {
                android.util.Log.e("mhook.internal", "no dex: " + safeTail(outDir));
                throw new Exception("没有脱到 dex");
            }
        sDumpLog = readLogs(outDir);
        File zip = new File(ctx.getCacheDir(), "sandbox_dump_" + pkg + "_" +
                new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()) + ".zip");
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip));
        try {
            byte[] buf = new byte[8192];
            for (File f : dexes) {
                ZipEntry entry = new ZipEntry(f.getName());
                zos.putNextEntry(entry);
                FileInputStream in = new FileInputStream(f);
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) zos.write(buf, 0, n);
                } finally {
                    in.close();
                }
                zos.closeEntry();
            }
            File lf = new File(outDir, "dump_log.txt");
            if (lf.exists()) {
                ZipEntry entry = new ZipEntry(lf.getName());
                zos.putNextEntry(entry);
                FileInputStream in = new FileInputStream(lf);
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) zos.write(buf, 0, n);
                } finally {
                    in.close();
                }
                zos.closeEntry();
            }
        } finally {
            zos.close();
        }
        return zip;
    }

    private static String readLogs(File outDir) {
        StringBuilder sb = new StringBuilder();
        try {
            File lf = new File(outDir, "dump_log.txt");
            if (lf.exists()) {
                FileInputStream in = new FileInputStream(lf);
                try {
                    byte[] b = new byte[(int) Math.min(lf.length(), 65536)];
                    int n = in.read(b);
                    if (n > 0) sb.append(new String(b, 0, n, "UTF-8"));
                } finally {
                    in.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    public static String getDumpLog() {
        return sDumpLog;
    }
}