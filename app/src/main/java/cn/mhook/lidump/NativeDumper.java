package cn.mhook.lidump;

/** 原生转储入口（liblidump.so：arm64-v8a / x86_64） */
public final class NativeDumper {

    private static volatile boolean sLoaded;
    private static String sError = "";
    private static volatile Throwable sLastErr;

    static {
        load();
    }

    /**
     * 目标进程内加载 liblidump.so（同时兼容 x86_64 模拟器上 arm64-v8a 转译进程）：
     * 1) System.loadLibrary 直接找（LSPosed 模块 classloader 的 nativeLibraryDirectories 指向 base.apk!/lib/<abi>）；
     * 2) 模块安装解压目录 /data/app/.../lib/<abi>/ 下按 abi 子目录逐个 System.load；
     * 3) CodeSource 推导的 lib/<abi>/liblidump.so；
     * 4) 从模块 APK 解出对应 ABI 的 liblidump.so 到目标应用 code_cache 再加载（混合 ABI：模块只解压了
     *    x86_64 库，但目标进程是 arm64-v8a）。
     */
    private static void load() {
        Throwable firstErr = null;
        try {
            System.loadLibrary("lidump");
            sLoaded = true;
            return;
        } catch (Throwable t) {
            firstErr = t;
        }

        android.content.Context sys = systemContext();
        android.content.pm.ApplicationInfo modAi = moduleInfo(sys);
        String modApk = moduleApk(sys, modAi);

        // 2) 模块原生库目录里的所有 abi 子目录
        try {
            String dir = modAi != null ? modAi.nativeLibraryDir : null;
            if (dir != null && !dir.isEmpty()) {
                java.io.File libRoot = new java.io.File(dir).getParentFile();
                java.io.File[] abiDirs = libRoot != null ? libRoot.listFiles() : null;
                if (abiDirs != null) {
                    for (java.io.File d : abiDirs) {
                        if (d == null || !d.isDirectory()) continue;
                        java.io.File f = new java.io.File(d, "liblidump.so");
                        if (!f.exists()) continue;
                        if (tryLoad(f)) return;
                    }
                }
                if (tryLoad(new java.io.File(dir, "liblidump.so"))) return;
            }
        } catch (Throwable t) {
            sLastErr = t;
        }

        // 3) 模块 APK 同目录的 lib/<abi>/liblidump.so
        try {
            if (modApk != null) {
                java.io.File apk = new java.io.File(modApk);
                java.io.File dir = apk.getParentFile();
                if (dir != null) {
                    java.io.File[] abiDirs = new java.io.File(dir, "lib").listFiles();
                    if (abiDirs != null) {
                        for (java.io.File d : abiDirs) {
                            if (d == null || !d.isDirectory()) continue;
                            if (tryLoad(new java.io.File(d, "liblidump.so"))) return;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sLastErr = t;
        }

        // 4) 从模块 APK 解出当前进程真实 ABI 的 liblidump.so 到目标应用可写目录后加载
        try {
            if (modApk != null) {
                java.io.File outDir = writableLibDir(sys);
                if (outDir != null) {
                    java.io.File apk = new java.io.File(modApk);
                    if (apk.exists() && apk.canRead()) {
                        String[] abis = {"arm64-v8a", "x86_64", "armeabi-v7a", "x86"};
                        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(apk)) {
                            for (String abi : abis) {
                                java.util.zip.ZipEntry e = zf.getEntry("lib/" + abi + "/liblidump.so");
                                if (e == null) continue;
                                java.io.File out = new java.io.File(outDir, "liblidump_" + abi + ".so");
                                try (java.io.InputStream in = zf.getInputStream(e);
                                     java.io.FileOutputStream fo = new java.io.FileOutputStream(out)) {
                                    byte[] buf = new byte[8192];
                                    int r;
                                    while ((r = in.read(buf)) > 0) fo.write(buf, 0, r);
                                }
                                out.setExecutable(true, false);
                                if (tryLoad(out)) return;
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sLastErr = t;
        }

        sLoaded = false;
        sError = String.valueOf(firstErr) + (sLastErr != null ? " | fallback: " + sLastErr : "");
    }

    private static boolean tryLoad(java.io.File f) {
        try {
            if (f == null || !f.exists()) return false;
            System.load(f.getAbsolutePath());
            sLoaded = true;
            return true;
        } catch (Throwable t) {
            sLastErr = t;
            return false;
        }
    }

    private static android.content.Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method cur = at.getDeclaredMethod("currentActivityThread");
            cur.setAccessible(true);
            Object thread = cur.invoke(null);
            if (thread != null) {
                java.lang.reflect.Method gsc = thread.getClass().getDeclaredMethod("getSystemContext");
                gsc.setAccessible(true);
                return (android.content.Context) gsc.invoke(thread);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static android.content.pm.ApplicationInfo moduleInfo(android.content.Context sys) {
        try {
            if (sys != null) {
                return sys.getPackageManager().getApplicationInfo("xm.mhook.pro", 0);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 模块 APK 路径（PackageManager → 模块 classloader 的 module= → CodeSource），供 LidumpRunner 复用。 */
    public static String moduleApkPath() {
        android.content.Context sys = systemContext();
        return moduleApk(sys, moduleInfo(sys));
    }

    /** 模块 APK 路径：PackageManager.sourceDir → 模块 classloader.toString() 的 module= 路径。 */
    private static String moduleApk(android.content.Context sys,
                                    android.content.pm.ApplicationInfo modAi) {
        if (modAi != null && modAi.sourceDir != null && new java.io.File(modAi.sourceDir).exists()) {
            return modAi.sourceDir;
        }
        try {
            ClassLoader cl = NativeDumper.class.getClassLoader();
            if (cl != null) {
                String s = String.valueOf(cl.toString());
                int i = s.indexOf("module=");
                if (i >= 0) {
                    int start = i + 7;
                    int end = s.indexOf(',', start);
                    int end2 = s.indexOf(']', start);
                    if (end < 0 || (end2 >= 0 && end2 < end)) end = end2;
                    if (end > start) {
                        String p = s.substring(start, end).trim();
                        if (p.startsWith("file:")) p = p.substring(5);
                        if (new java.io.File(p).exists()) return p;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            java.security.CodeSource cs = NativeDumper.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                String p = cs.getLocation().getPath();
                if (p.startsWith("file:")) p = p.substring(5);
                if (p.endsWith(".apk") && new java.io.File(p).exists()) return p;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 目标应用 code_cache 下可写目录（进程 uid 即目标应用 uid）。 */
    private static java.io.File writableLibDir(android.content.Context sys) {
        try {
            if (sys != null) {
                android.content.pm.PackageManager pm = sys.getPackageManager();
                String[] pkgs = pm.getPackagesForUid(android.os.Process.myUid());
                if (pkgs != null) {
                    for (String pkg : pkgs) {
                        if (pkg == null || pkg.contains(":")) continue;
                        try {
                            android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                            if (ai == null || ai.dataDir == null) continue;
                            java.io.File dir = new java.io.File(ai.dataDir, "code_cache/mhook_lidump");
                            if (!dir.exists()) dir.mkdirs();
                            if (dir.exists()) return dir;
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sLastErr = t;
        }
        // 备用：模块里 H.context（目标应用 Context）的 code_cache
        try {
            Class<?> h = Class.forName("cn.mhook.mhook.xposed.utils.H");
            java.lang.reflect.Field f = h.getDeclaredField("context");
            f.setAccessible(true);
            Object o = f.get(null);
            if (o instanceof android.content.Context) {
                java.io.File dir = new java.io.File(((android.content.Context) o).getCodeCacheDir(), "mhook_lidump");
                if (!dir.exists()) dir.mkdirs();
                if (dir.exists()) return dir;
            }
        } catch (Throwable t) {
            sLastErr = t;
        }
        return null;
    }

    /** 供 MemUtil 等触发初始化加载 */
    static void touch() {
    }

    public static boolean available() { return sLoaded; }
    public static String loadError() { return sError; }

    public static native int dumpMaps(String outdir);
    public static native long dumpModule(String module, String outdir);
    public static native int dumpAllDex(String outdir, int minSize, int dedupe);
    public static native int dumpMemory(String file, long addr, long len);
    /** 成功返回 null，失败返回 dlerror 文本 */
    public static native String injectSo(String path);
    public static native String listModules(String sep, String filter);
    public static native int dumpAllMemory(String dir, int minSize);
    public static native long dumpRange(String file, long start, long end);
    public static native int dumpDexAt(long addr, String outdir);
    public static native long[] dexCacheAddrs();

    private NativeDumper() {}
}
