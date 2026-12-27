package cn.mhook.fartmod;

import android.app.Application;
import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import dalvik.system.BaseDexClassLoader;
import dalvik.system.DexFile;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * FART 式「主动调用」Xposed 模块（不依赖 frida）。
 *
 * 目的：加固壳把方法体抽走（dex 里是全 nop），只在方法被调用时才解密回填。
 *      本模块在目标进程内遍历所有 ClassLoader 的所有类，先触发类初始化（&lt;clinit&gt;），
 *      再对每个方法做一次「假调用」，逼壳把 CodeItem 解密写回 dex。
 *      之后用 root memdump 读 /proc/pid/mem 就能拿到已被回填的方法。
 *
 * 配置：/sdcard/fart_target.txt   每一行一个包名；含 * 表示全部
 *      /sdcard/fart_cfg.txt     可选：delay=<毫秒>  mode=<load|call|both>
 * 输出：/sdcard/fart_log_&lt;pkg&gt;.txt   日志
 *      /sdcard/fart_progress_&lt;pkg&gt;.txt 进度（崩溃后可从该 class 序号续跑）
 */
public class FartModule implements IXposedHookLoadPackage {

    private static final String TAG = "mhook_fart";
    private static final String TARGETS = "/sdcard/fart_target.txt";
    private static final String CFG = "/sdcard/fart_cfg.txt";

    private static PrintWriter log;
    private static String pkgName;
    private static Context sCtx;
    private static java.util.List<String> logPaths = new ArrayList<String>();
    private static volatile boolean running = false;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!isTarget(lpparam.packageName)) {
            return;
        }
        // 注意：不要用 XposedBridge.log——它会往 logcat 打 LSPosedFramework 标签，壳会扫
        blockSuicide(lpparam.classLoader);
        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                final Application app = (Application) param.thisObject;
                sCtx = app;
                mark(app, "onCreate_hooked");
                if (running) {
                    return;
                }
                running = true;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            work(app);
                        } catch (Throwable t) {
                            logLine("FATAL " + Log.getStackTraceString(t));
                        }
                    }
                }, "mhook-fart").start();
            }
        });
    }

    // ---------------- 配置 ----------------

    private static String readAll(String path) {
        try {
            File f = new File(path);
            if (!f.exists()) {
                return null;
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line.trim()).append('\n');
            }
            r.close();
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isTarget(String pkg) {
        String cfg = readAll(TARGETS);
        if (cfg == null) {
            // 读不到配置（目标进程常因分区存储读不了 /sdcard）：
            // 默认生效——作用范围本来就由 LSPosed 的勾选决定
            return true;
        }
        for (String line : cfg.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.equals("*") || line.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    private static int cfgInt(String key, int def) {
        String cfg = readAll(CFG);
        if (cfg == null) {
            return def;
        }
        for (String line : cfg.split("\n")) {
            line = line.trim();
            if (line.startsWith(key + "=")) {
                try {
                    return Integer.parseInt(line.substring(key.length() + 1).trim());
                } catch (Throwable ignore) {
                }
            }
        }
        return def;
    }

    private static String cfgStr(String key, String def) {
        String cfg = readAll(CFG);
        if (cfg == null) {
            return def;
        }
        for (String line : cfg.split("\n")) {
            line = line.trim();
            if (line.startsWith(key + "=")) {
                return line.substring(key.length() + 1).trim();
            }
        }
        return def;
    }

    // ---------------- 主流程 ----------------

    private static void work(Application app) throws Throwable {
        pkgName = app.getPackageName();
        sCtx = app;
        // 依次尝试多个可写位置：内部 files -> 外部私有目录 -> /sdcard 根
        File[] cands = new File[]{
                new File(app.getFilesDir(), "fart_log.txt"),
                new File(app.getExternalFilesDir(null) == null ? app.getCacheDir() : app.getExternalFilesDir(null), "fart_log.txt"),
                new File("/sdcard/fart_log_" + pkgName + ".txt")
        };
        for (File f : cands) {
            try {
                f.getParentFile().mkdirs();
                log = new PrintWriter(new FileOutputStream(f, true), true);
                logPaths.add(f.getAbsolutePath());
                break;
            } catch (Throwable ignore) {
            }
        }
        mark(app, "hook_fired");
        int delay = cfgInt("delay", 8000);
        String mode = cfgStr("mode", "load");
        int startIdx = readProgress();

        logLine("==== FART 主动调用开始 ====");
        logLine("pkg=" + pkgName + " pid=" + Process.myPid() + " delay=" + delay
                + " mode=" + mode + " resumeFrom=" + startIdx);

        // 等壳完成自身初始化（Application.onCreate 之后壳还会继续解密）
        sleep(delay);

        List<DexFile> dexFiles = collectDexFiles(app);
        logLine("收集到 DexFile " + dexFiles.size() + " 个");
        if (dexFiles.isEmpty()) {
            logLine("没有 DexFile，退出");
            return;
        }

        // 汇总所有类名
        Set<String> classNames = new LinkedHashSet<String>();
        for (DexFile df : dexFiles) {
            try {
                Enumeration<String> en = df.entries();
                int n = 0;
                while (en.hasMoreElements()) {
                    String cn = en.nextElement();
                    if (cn != null && !cn.startsWith("[")) {
                        classNames.add(cn);
                        n++;
                    }
                }
                logLine("  " + df.getName() + " -> " + n + " 类");
            } catch (Throwable t) {
                logLine("  entries 失败: " + t);
            }
        }
        logLine("去重后类数 " + classNames.size());

        List<String> all = new ArrayList<String>(classNames);
        int loaded = 0, invoked = 0, failed = 0;
        long t0 = System.currentTimeMillis();

        for (int i = startIdx; i < all.size(); i++) {
            String cn = all.get(i);
            ClassLoader cl = app.getClassLoader();
            Class<?> c = null;
            try {
                c = Class.forName(cn, false, cl);   // false：先不初始化
            } catch (Throwable t) {
                failed++;
            }
            if (c != null) {
                if (!"call".equals(mode)) {           // load / both：触发 <clinit>
                    try {
                        Class.forName(cn, true, cl);
                        loaded++;
                    } catch (Throwable ignore) {
                    }
                }
                if ("call".equals(mode) || "both".equals(mode)) {
                    invoked += invokeAll(c);
                }
            }

            if ((i & 0xFF) == 0) {
                writeProgress(i);
                long dt = System.currentTimeMillis() - t0;
                logLine(String.format("进度 %d/%d  已init=%d 已调用=%d 失败=%d 用时=%ds",
                        i, all.size(), loaded, invoked, failed, dt / 1000));
            }
        }
        writeProgress(all.size());
        logLine("==== 完成 ==== init=" + loaded + " invoked=" + invoked
                + " classFail=" + failed + " 用时=" + (System.currentTimeMillis() - t0) / 1000 + "s");
    }

    /** 假调用一个类的所有方法/构造器：只为触发壳的解密，返回值/异常都不关心。 */
    private static int invokeAll(Class<?> c) {
        int n = 0;
        Object inst = null;
        boolean triedInst = false;

        Method[] ms;
        try {
            ms = c.getDeclaredMethods();
        } catch (Throwable t) {
            return 0;
        }
        for (Method m : ms) {
            try {
                m.setAccessible(true);
                Class<?>[] ps = m.getParameterTypes();
                Object[] args = defaults(ps);
                if (Modifier.isStatic(m.getModifiers())) {
                    m.invoke(null, args);
                } else {
                    if (!triedInst) {
                        triedInst = true;
                        inst = newInstance(c);
                    }
                    m.invoke(inst, args);       // inst 可能为 null：仍会走到 invoke 路径
                }
                n++;
            } catch (Throwable ignore) {
                n++;                            // 抛异常也算走过 invoke
            }
        }
        // 构造器也过一遍
        try {
            for (Constructor<?> ctor : c.getDeclaredConstructors()) {
                ctor.setAccessible(true);
                try {
                    ctor.newInstance(defaults(ctor.getParameterTypes()));
                } catch (Throwable ignore) {
                }
                n++;
            }
        } catch (Throwable ignore) {
        }
        return n;
    }

    private static Object newInstance(Class<?> c) {
        try {
            Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (Throwable t) {
            try {
                for (Constructor<?> ctor : c.getDeclaredConstructors()) {
                    ctor.setAccessible(true);
                    return ctor.newInstance(defaults(ctor.getParameterTypes()));
                }
            } catch (Throwable ignore) {
            }
        }
        return null;
    }

    private static Object[] defaults(Class<?>[] ps) {
        Object[] a = new Object[ps.length];
        for (int i = 0; i < ps.length; i++) {
            Class<?> p = ps[i];
            if (!p.isPrimitive()) {
                a[i] = null;
            } else if (p == int.class) {
                a[i] = 0;
            } else if (p == long.class) {
                a[i] = 0L;
            } else if (p == boolean.class) {
                a[i] = false;
            } else if (p == byte.class) {
                a[i] = (byte) 0;
            } else if (p == short.class) {
                a[i] = (short) 0;
            } else if (p == char.class) {
                a[i] = (char) 0;
            } else if (p == float.class) {
                a[i] = 0f;
            } else if (p == double.class) {
                a[i] = 0d;
            }
        }
        return a;
    }

    // ---------------- DexFile 收集 ----------------

    private static List<DexFile> collectDexFiles(Context ctx) {
        List<DexFile> out = new ArrayList<DexFile>();
        Set<Object> seen = new LinkedHashSet<Object>();
        collectFrom(ctx.getClassLoader(), out, seen);
        // 再扫一遍已加载的所有 classloader（动态加载的插件 dex）
        for (ClassLoader cl : loadedClassLoaders()) {
            collectFrom(cl, out, seen);
        }
        return out;
    }

    private static void collectFrom(ClassLoader cl, List<DexFile> out, Set<Object> seen) {
        if (cl == null) {
            return;
        }
        try {
            if (!(cl instanceof BaseDexClassLoader)) {
                return;
            }
            Object pathList = XposedHelpers.getObjectField(cl, "pathList");
            Object[] elements = (Object[]) XposedHelpers.getObjectField(pathList, "dexElements");
            for (Object e : elements) {
                Object df = null;
                try {
                    df = XposedHelpers.getObjectField(e, "dexFile");
                } catch (Throwable ignore) {
                }
                if (df != null && seen.add(df)) {
                    out.add((DexFile) df);
                }
            }
        } catch (Throwable ignore) {
        }
    }

    /** 从 ActivityThread 抓所有已创建的 ClassLoader（含动态加载的）。 */
    private static List<ClassLoader> loadedClassLoaders() {
        List<ClassLoader> list = new ArrayList<ClassLoader>();
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object cur = XposedHelpers.callStaticMethod(at, "currentActivityThread");
            Object apcs = XposedHelpers.getObjectField(cur, "mAllApplications");
            // 兜底：直接从 sCurrentActivityThread 里的 ResourcesManager 拿不到，这里用反射扫 packages
            Object pkgs = XposedHelpers.getObjectField(cur, "mPackages");
            if (pkgs instanceof java.util.Map) {
                for (Object v : ((java.util.Map<?, ?>) pkgs).values()) {
                    try {
                        Object cl = XposedHelpers.getObjectField(v, "mClassLoader");
                        if (cl instanceof ClassLoader) {
                            list.add((ClassLoader) cl);
                        }
                    } catch (Throwable ignore) {
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return list;
    }

    // ---------------- 工具 ----------------

    private static int readProgress() {
        try {
            String s = readAll("/sdcard/fart_progress_" + pkgName + ".txt");
            if (s != null && s.trim().length() > 0) {
                return Integer.parseInt(s.trim().split("\n")[0].trim());
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    private static void writeProgress(int idx) {
        try {
            File f = new File(sCtx == null ? "/sdcard" : sCtx.getFilesDir().getAbsolutePath(), "fart_progress.txt");
            FileOutputStream fos = new FileOutputStream(f, false);
            fos.write(String.valueOf(idx).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignore) {
        }
    }

    private static void blockSuicide(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod("java.lang.System", cl, "exit", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    
                    param.setResult(null);
                }
            });
        } catch (Throwable ignore) {
        }
        try {
            XposedHelpers.findAndHookMethod("java.lang.Runtime", cl, "exit", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    
                    param.setResult(null);
                }
            });
        } catch (Throwable ignore) {
        }
        try {
            XposedHelpers.findAndHookMethod("android.os.Process", cl, "killProcess", int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    
                    param.setResult(null);
                }
            });
        } catch (Throwable ignore) {
        }
    }

    private static void mark(Context ctx, String what) {
        try {
            File f = new File(ctx.getFilesDir(), "fart_hook.txt");
            FileOutputStream fos = new FileOutputStream(f, true);
            fos.write((what + " pid=" + Process.myPid() + " t=" + System.currentTimeMillis() + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignore) {
        }

    }

    private static void logLine(String s) {
        try {
            if (log != null) {
                log.println(s);
            }
            if (sCtx != null && logPaths.isEmpty()) {
                mark(sCtx, s);
            }

        } catch (Throwable ignore) {
        }
    }

    private static void sleep(int ms) {
        try {
            Thread.sleep(ms);
        } catch (Throwable ignore) {
        }
    }
}
