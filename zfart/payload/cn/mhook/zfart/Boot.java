package cn.mhook.zfart;

import android.app.Application;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import dalvik.system.BaseDexClassLoader;
import dalvik.system.DexFile;

/**
 * 在目标 App 进程内（Zygisk 注入，无 Xposed）触发所有类的初始化，
 * 逼迫加固壳把被抽取的方法体解密写回 dex；之后用 root memdump 读取即可。
 */
public final class Boot {

    private static PrintWriter log;
    static String pkgName = "";

    private Boot() {
    }

    static void L(String s) {
        android.util.Log.e("zfart", s);
        try {
            if (log != null) log.println(s);
        } catch (Throwable ignore) {
        }
    }

    /** 由 Zygisk 在 postAppSpecialize（合法 Java 线程）里调用。 */
    public static void start(String pkg) {
        try {
            L("Boot.start pkg=" + pkg);
            Thread t = new Thread(new Worker(pkg), "zfart-work");
            t.start();
            L("thread started, state=" + t.getState());
        } catch (Throwable t) {
            L("start FATAL " + android.util.Log.getStackTraceString(t));
        }
    }

    public static void run(Application app) {
        try {
            File dir = app.getFilesDir();
            log = new PrintWriter(new FileOutputStream(new File(dir, "zfart_log.txt"), true), true);
            L("==== zfart 开始 pid=" + android.os.Process.myPid() + " ====");

            // 拦 System.exit / Runtime.exit：遍历类初始化时某些 <clinit> 会自毁
            try {
                System.setSecurityManager(new SecurityManager() {
                    @Override
                    public void checkPermission(java.security.Permission p) {
                    }

                    @Override
                    public void checkExit(int status) {
                        L("拦截 exit(" + status + ")");
                        throw new SecurityException("blocked exit " + status);
                    }
                });
                L("SecurityManager 已安装");
            } catch (Throwable t) {
                L("SecurityManager 安装失败 " + t);
            }

            pkgName = app.getPackageName();
            // SelfDump.startLooper(app);  // 关闭：dump 线程会导致进程提前死亡
            ClassLoader cl = app.getClassLoader();
            List<DexFile> dexes = new ArrayList<DexFile>();
            collect(cl, dexes);
            L("DexFile " + dexes.size() + " 个");

            Set<String> names = new LinkedHashSet<String>();
            for (DexFile df : dexes) {
                try {
                    Enumeration<String> en = df.entries();
                    int c = 0;
                    while (en.hasMoreElements()) {
                        String s = en.nextElement();
                        if (s != null && !s.startsWith("[")) {
                            names.add(s);
                            c++;
                        }
                    }
                    L("  " + df.getName() + " -> " + c);
                } catch (Throwable t) {
                    L("  entries 失败 " + t);
                }
            }
            L("去重后 " + names.size() + " 类");

            int ok = 0, fail = 0;
            long t0 = System.currentTimeMillis();
            List<String> all = new ArrayList<String>(names);
            for (int i = 0; i < all.size(); i++) {
                try {
                    Class.forName(all.get(i), true, cl);
                    ok++;
                } catch (Throwable t) {
                    fail++;
                }
                if ((i & 0x3FF) == 0) {
                    L("进度 " + i + "/" + all.size() + " ok=" + ok + " fail=" + fail
                            + " " + (System.currentTimeMillis() - t0) / 1000 + "s");
                }
            }
            L("==== 完成 ok=" + ok + " fail=" + fail
                    + " 用时=" + (System.currentTimeMillis() - t0) / 1000 + "s ====");
            // 立刻在进程内自我 dump（不等外部 memdump，避免被壳杀掉后抓不到）
            try { Thread.sleep(1000); } catch (Throwable ignore) {}
            SelfDump.dump(new File(app.getFilesDir(), "zdump1"));
        } catch (Throwable t) {
            L("FATAL " + android.util.Log.getStackTraceString(t));
        }
    }

    private static void collect(ClassLoader cl, List<DexFile> out) {
        Set<Object> seen = new LinkedHashSet<Object>();
        for (ClassLoader c = cl; c != null; c = c.getParent()) {
            walk(c, out, seen, 0);
        }
    }

    private static void walk(ClassLoader cl, List<DexFile> out, Set<Object> seen, int depth) {
        if (cl == null || depth > 6 || !(cl instanceof BaseDexClassLoader)) {
            return;
        }
        try {
            java.lang.reflect.Field f = BaseDexClassLoader.class.getDeclaredField("pathList");
            f.setAccessible(true);
            Object pathList = f.get(cl);
            java.lang.reflect.Field fe = pathList.getClass().getDeclaredField("dexElements");
            fe.setAccessible(true);
            Object[] elements = (Object[]) fe.get(pathList);
            for (Object e : elements) {
                try {
                    java.lang.reflect.Field fd = e.getClass().getDeclaredField("dexFile");
                    fd.setAccessible(true);
                    Object df = fd.get(e);
                    if (df != null && seen.add(df)) {
                        out.add((DexFile) df);
                    }
                } catch (Throwable ignore) {
                }
            }
        } catch (Throwable ignore) {
        }
    }
}
