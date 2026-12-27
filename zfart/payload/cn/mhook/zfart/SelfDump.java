package cn.mhook.zfart;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.io.BufferedReader;
import java.io.FileReader;
import java.io.PrintWriter;

/**
 * 在 App 进程内部自我 dump。
 *
 * 设计要点（都是踩坑后定下来的）：
 *  - 只挑「匿名大块 / 本应用目录 / *.dex」的可读映射，避免把系统库全抓下来；
 *  - 单块上限 24MB、每轮总预算 100MB，防止一次性大分配被 LMK 干掉；
 *  - 1MB 分块读取并即时落盘，不整块 malloc；
 *  - 首轮延后 3 秒，避免和类初始化抢内存。
 */
public final class SelfDump {

    private static final long MIN_SIZE = 4L * 1024 * 1024;
    private static final long MAX_SIZE = 20L * 1024 * 1024;
    private static final long PASS_BUDGET = 60L * 1024 * 1024;
    private static final int CHUNK = 64 * 1024;

    private SelfDump() {
    }

    public static void startLooper(final android.content.Context ctx) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(3000);          // 首轮延后，避开类加载高峰
                } catch (Throwable ignore) {
                }
                for (int pass = 0; pass < 12; pass++) {
                    try {
                        File dir = new File(ctx.getFilesDir(), "zdump_p" + pass);
                        dump(dir);
                        Boot.L("pass " + pass + " 完成");
                    } catch (Throwable t) {
                        Boot.L("pass " + pass + " 失败 " + t);
                    }
                    try {
                        Thread.sleep(3000);
                    } catch (Throwable ignore) {
                    }
                }
            }
        }, "zfart-dump").start();
    }

    public static void dump(File outDir) {
        outDir.mkdirs();
        PrintWriter index = null;
        RandomAccessFile mem = null;
        int saved = 0;
        long total = 0;
        try {
            index = new PrintWriter(new FileOutputStream(new File(outDir, "index.txt"), false), true);
            BufferedReader r = new BufferedReader(new FileReader("/proc/self/maps"));
            mem = new RandomAccessFile("/proc/self/mem", "r");
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\\s+");
                if (p.length < 5) continue;
                String[] se = p[0].split("-");
                long start;
                long end;
                try {
                    start = Long.parseLong(se[0], 16);
                    end = Long.parseLong(se[1], 16);
                } catch (Throwable ignore) {
                    continue;
                }
                String perms = p[1];
                String path = p.length >= 6 ? p[5] : "";
                long size = end - start;
                if (!perms.startsWith("r")) continue;
                if (size < MIN_SIZE || size > MAX_SIZE) continue;
                boolean interesting = path.isEmpty()
                        || path.contains(Boot.pkgName)
                        || path.contains("/data/app/")
                        || path.toLowerCase().endsWith(".dex")
                        || path.contains("stub.dex");
                if (!interesting) continue;
                if (total + size > PASS_BUDGET) {
                    index.println("budget full, stop");
                    break;
                }

                index.println(String.format("%x-%x %s %s size=%d", start, end, perms, path, size));
                File f = new File(outDir, String.format("r_%x_%d.bin", start, size));
                FileOutputStream fos = null;
                boolean ok = true;
                try {
                    fos = new FileOutputStream(f);
                    long off = start;
                    long left = size;
                    byte[] buf = new byte[(int) Math.min(CHUNK, size)];
                    while (left > 0) {
                        int want = (int) Math.min(buf.length, left);
                        mem.seek(off);
                        int got = mem.read(buf, 0, want);
                        if (got <= 0) {
                            ok = false;
                            break;
                        }
                        fos.write(buf, 0, got);
                        off += got;
                        left -= got;
                    }
                } catch (Throwable t) {
                    ok = false;
                    index.println("  read fail " + Long.toHexString(start) + " " + t);
                } finally {
                    try {
                        if (fos != null) fos.close();
                    } catch (Throwable ignore) {
                    }
                }
                if (ok) {
                    saved++;
                    total += size;
                    Boot.L("  saved " + f.getName());
                } else {
                    f.delete();
                }
            }
            r.close();
            Boot.L("SelfDump 完成： " + saved + " 块，" + (total / 1048576) + "MB");
        } catch (Throwable t) {
            Boot.L("SelfDump FATAL " + android.util.Log.getStackTraceString(t));
        } finally {
            try {
                if (index != null) index.close();
            } catch (Throwable ignore) {
            }
            try {
                if (mem != null) mem.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
