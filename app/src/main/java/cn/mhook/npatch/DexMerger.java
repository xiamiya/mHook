package cn.mhook.npatch;

import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.writer.io.FileDataStore;
import org.jf.dexlib2.writer.pool.DexPool;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DEX 检测 / 合并 / 修复。
 *
 * 脱壳（尤其 eBPF 按“执行过的方法”抓取）容易产出大量互相重叠的 dex（一次运行可能上百个）。
 * 这里：
 *   1) 检测：跳过非 dex / 损坏 dex；按类描述符去重（大 dex 优先，更可能保留完整实现）；
 *   2) 合并：用 dexlib2 DexPool 重建，类尽量塞进最少的 dex。
 *      注意 DEX 的 string/type/proto/field/method 池**各自**都有 64K 上限，只按方法数分卷不够，
 *      因此写出失败时会**二分重试**，保证既能分卷又不会整批失败；
 *   3) 修复：DexPool 重建即输出合法 header / checksum / signature。
 *
 * 全程流式处理（一次只留一个 dex 的字节 + 当前卷的类），内存受限，并有 5 秒一次的进度回调。
 */
public final class DexMerger {

    public interface Log {
        void log(String s);
    }

    private DexMerger() {
    }

    public static int merge(File dir, Log log) {
        if (dir == null || !dir.isDirectory()) return 0;
        File[] all = dir.listFiles();
        if (all == null || all.length == 0) return 0;

        final List<File> fs = new ArrayList<>();
        for (File f : all) {
            if (f.isFile() && f.getName().endsWith(".dex")) fs.add(f);
        }
        if (fs.isEmpty()) return 0;
        // 大 dex 优先：类去重“先到先得”时更可能保留完整实现
        Collections.sort(fs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.length(), a.length());
            }
        });

        final long t0 = System.currentTimeMillis();
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicInteger scanned = new AtomicInteger();
        final AtomicInteger writtenClasses = new AtomicInteger();
        final AtomicInteger volCount = new AtomicInteger();
        final AtomicInteger phase = new AtomicInteger(0); // 0=扫描合并 1=替换落盘
        say(log, "共 " + fs.size() + " 个 dex 待处理（流式合并，内存受限），开始检测去重 + 合并...");
        Thread ticker = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!done.get()) {
                    try {
                        Thread.sleep(5000);
                    } catch (Throwable ignored) {
                        return;
                    }
                    if (done.get()) return;
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    if (phase.get() == 0) {
                        say(log, "合并进行中：已 " + sec + "s（扫描 dex " + scanned.get() + "/" + fs.size()
                                + "，已写入 " + writtenClasses.get() + " 个类，已分 " + volCount.get() + " 卷）");
                    } else {
                        say(log, "合并进行中：已 " + sec + "s（正在替换并落盘 " + volCount.get() + " 卷）");
                    }
                }
            }
        });
        ticker.setDaemon(true);
        ticker.start();

        File tmp = new File(dir, "merged_tmp");
        final List<File> outs = new ArrayList<>();
        try {
            deleteRecursive(tmp);
            if (!tmp.mkdirs()) {
                say(log, "无法创建合并临时目录");
                return 0;
            }
            Set<String> seen = new HashSet<>();
            int badFiles = 0, dupClasses = 0, skippedClasses = 0;
            int pendingMethods = 0;
            List<ClassDef> pending = new ArrayList<>();

            for (File f : fs) {
                byte[] bytes;
                try {
                    bytes = readAll(f);
                } catch (Throwable t) {
                    badFiles++;
                    scanned.incrementAndGet();
                    continue;
                }
                if (bytes.length < 0x70 || bytes[0] != 'd' || bytes[1] != 'e' || bytes[2] != 'x') {
                    badFiles++;
                    scanned.incrementAndGet();
                    continue;
                }
                try {
                    DexBackedDexFile df = new DexBackedDexFile(Opcodes.getDefault(), bytes);
                    for (ClassDef cd : df.getClasses()) {
                        if (!seen.add(cd.getType())) {
                            dupClasses++;
                            continue;
                        }
                        pending.add(cd);
                        pendingMethods += Math.max(methodCount(cd), 1);
                    }
                    // 阈值只决定“何时尝试落盘”，真正的 64K(string/type/field/method) 上限由
                    // 写出失败时的二分重试兜底。实测放大阈值不会减少卷数（受 64K 引用池硬限），
                    // 只会更慢，所以维持 55000。
                    if (pendingMethods >= 55000) {
                        skippedClasses += flushVolume(tmp, pending, outs, volCount, writtenClasses, log);
                        pending = new ArrayList<>();
                        pendingMethods = 0;
                    }
                } catch (Throwable t) {
                    badFiles++;
                }
                scanned.incrementAndGet();
            }
            if (!pending.isEmpty()) {
                skippedClasses += flushVolume(tmp, pending, outs, volCount, writtenClasses, log);
                pending = new ArrayList<>();
            }
            say(log, "检测完成：扫描 " + scanned.get() + " 个 dex / 损坏 " + badFiles + " 个；类去重 "
                    + dupClasses + " 个，写入 " + writtenClasses.get() + " 个类，分 " + outs.size() + " 卷"
                    + (skippedClasses > 0 ? "，跳过写不出的类 " + skippedClasses + " 个" : ""));
            if (outs.isEmpty()) {
                deleteRecursive(tmp);
                say(log, "合并失败：没有产出");
                return 0;
            }

            // 替换：删掉原 dex，再把合并结果改名 classes.dex / classes2.dex ...
            phase.set(1);
            File[] before = dir.listFiles();
            int removed = 0;
            if (before != null) {
                for (File f2 : before) {
                    if (f2.isFile() && f2.getName().endsWith(".dex") && f2.delete()) removed++;
                }
            }
            int out = 0;
            for (File p : outs) {
                if (!p.isFile() || !p.getName().endsWith(".dex")) continue;
                File dst = new File(dir, out == 0 ? "classes.dex" : "classes" + (out + 1) + ".dex");
                if (dst.exists()) dst.delete();
                if (p.renameTo(dst)) out++;
            }
            deleteRecursive(tmp);
            long sec = (System.currentTimeMillis() - t0) / 1000;
            say(log, "合并修复完成：" + removed + " 个输入 dex -> " + out + " 个 dex（耗时 " + sec + "s，"
                    + writtenClasses.get() + " 个类）");
            return out;
        } catch (Throwable t) {
            android.util.Log.e("DexMerger", "merge failed", t);
            deleteRecursive(tmp);
            android.util.Log.e("mhook.internal", String.valueOf(t), t); say(log, "合并失败，任务已中止");
            return 0;
        } finally {
            done.set(true);
        }
    }

    /**
     * 写出一卷；若因 64K 索引上限写出失败，则二分重试，直到单类也写不出才放弃。
     *
     * @return 跳过的类数
     */
    private static int flushVolume(File tmp, List<ClassDef> cls, List<File> outs,
                                   AtomicInteger volCount, AtomicInteger writtenClasses, Log log) {
        if (cls == null || cls.isEmpty()) return 0;
        File out = new File(tmp, "part" + outs.size() + ".dex");
        try {
            DexPool pool = new DexPool(Opcodes.getDefault());
            for (ClassDef cd : cls) {
                pool.internClass(cd);
            }
            pool.writeTo(new FileDataStore(out));
            outs.add(out);
            volCount.incrementAndGet();
            writtenClasses.addAndGet(cls.size());
            say(log, "已写出第 " + outs.size() + " 卷：" + out.getName() + "（" + cls.size() + " 个类）");
            return 0;
        } catch (Throwable t) {
            if (cls.size() <= 1) {
                say(log, "跳过 1 个无法写出的类：" + cls.get(0).getType());
                return 1;
            }
            int mid = cls.size() / 2;
            int skipped = flushVolume(tmp, new ArrayList<>(cls.subList(0, mid)), outs, volCount, writtenClasses, log);
            skipped += flushVolume(tmp, new ArrayList<>(cls.subList(mid, cls.size())), outs, volCount, writtenClasses, log);
            return skipped;
        }
    }

    private static int methodCount(ClassDef cd) {
        int n = 0;
        try {
            for (org.jf.dexlib2.iface.Method ignored : cd.getMethods()) n++;
        } catch (Throwable t) {
            return n;
        }
        return n;
    }

    private static void say(Log log, String s) {
        android.util.Log.i("DexMerger", s);
        if (log != null) log.log(s);
    }

    private static byte[] readAll(File f) throws Exception {
        byte[] b = new byte[(int) f.length()];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
        }
        return b;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File c : fs) deleteRecursive(c);
        }
        f.delete();
    }
}
