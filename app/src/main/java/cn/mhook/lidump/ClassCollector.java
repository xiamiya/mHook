package cn.mhook.lidump;

import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Set;

/** 主动调用的类名收集：A pathList→DexFile.entries / B getClassNameList / C 解析已 dump dex 的 string_ids */
public final class ClassCollector {
    private static final String TAG = "mHookPro-Lidump";

    public static Set<String> collect(ClassLoader cl, String dumpedDexDir) {
        Set<String> out = new LinkedHashSet<>();
        try { collectByDexFile(cl, out); } catch (Throwable t) { Log.d(TAG, "collectA: " + t); }
        if (out.isEmpty()) {
            try { collectByClassList(cl, out); } catch (Throwable t) { Log.d(TAG, "collectB: " + t); }
        }
        if (out.isEmpty() && dumpedDexDir != null) {
            try { collectByDexStrings(dumpedDexDir, out); } catch (Throwable t) { Log.d(TAG, "collectC: " + t); }
        }
        Log.i(TAG, "class candidate count = " + out.size());
        return out;
    }

    private static void collectByDexFile(ClassLoader cl, Set<String> out) throws Exception {
        while (cl != null) {
            Object pathList = get(cl, "pathList");
            if (pathList != null) {
                Object[] els = (Object[]) get(pathList, "dexElements");
                if (els != null) {
                    for (Object el : els) {
                        Object dexFile = get(el, "dexFile");
                        if (dexFile == null) continue;
                        Object it = invoke(dexFile, "entries");
                        if (it instanceof java.util.Enumeration) {
                            java.util.Enumeration<?> e = (java.util.Enumeration<?>) it;
                            while (e.hasMoreElements()) {
                                Object n = e.nextElement();
                                if (n instanceof String) out.add((String) n);
                            }
                        }
                    }
                }
            }
            cl = (ClassLoader) get(cl, "parent");
        }
    }

    private static void collectByClassList(ClassLoader cl, Set<String> out) throws Exception {
        Class<?> dexFileCls = Class.forName("dalvik.system.DexFile");
        Method getCl = dexFileCls.getDeclaredMethod("getClassNameList", long.class);
        getCl.setAccessible(true);
        while (cl != null) {
            Object pathList = get(cl, "pathList");
            if (pathList != null) {
                Object[] els = (Object[]) get(pathList, "dexElements");
                if (els != null) {
                    for (Object el : els) {
                        Object dexFile = get(el, "dexFile");
                        if (dexFile == null) continue;
                        Object cookie = get(dexFile, "mCookie");
                        if (cookie == null) continue;
                        long c;
                        if (cookie instanceof Long) c = (Long) cookie;
                        else if (cookie instanceof Object[]) {
                            Object[] arr = (Object[]) cookie;
                            c = arr.length > 0 && arr[0] instanceof Long ? (Long) arr[0] : 0L;
                        } else continue;
                        if (c == 0L) continue;
                        String[] names = (String[]) getCl.invoke(null, c);
                        if (names != null) for (String n : names) if (n != null) out.add(n);
                    }
                }
            }
            cl = (ClassLoader) get(cl, "parent");
        }
    }

    private static void collectByDexStrings(String dir, Set<String> out) throws IOException {
        File d = new File(dir);
        File[] files = d.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.getName().endsWith(".dex")) continue;
            byte[] all;
            long flen = f.length();
            if (flen < 0x70 || flen > (64L << 20)) continue;
            try (FileInputStream in = new FileInputStream(f)) {
                all = new byte[(int) flen];
                int off = 0;
                while (off < all.length) {
                    int r = in.read(all, off, all.length - off);
                    if (r <= 0) break;
                    off += r;
                }
                if (off < 0x70) continue;
            }
            if (all[0] != 'd' || all[1] != 'e' || all[2] != 'x') continue;
            int strN = rd32(all, 0x38), strOff = rd32(all, 0x3C);
            for (int i = 0; i < strN; i++) {
                int p = strOff + i * 4;
                if (p < 0 || p + 4 > all.length) break;
                int off = rd32(all, p);
                if (off <= 0 || off >= all.length) continue;
                int q = off, len = 0, shift = 0;
                while (q < all.length) {
                    int b = all[q++] & 0xFF;
                    len |= (b & 0x7F) << shift;
                    shift += 7;
                    if ((b & 0x80) == 0) break;
                    if (shift > 28) break;
                }
                if (len <= 2 || len > 400 || q + len > all.length) continue;
                String s = new String(all, q, len, java.nio.charset.StandardCharsets.UTF_8);
                if (s.startsWith("L") && s.endsWith(";") && !s.contains("(")) {
                    out.add(s.substring(1, s.length() - 1).replace('/', '.'));
                }
            }
        }
    }

    private static int rd32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    private static Object get(Object o, String name) {
        if (o == null) return null;
        try {
            Field f = findField(o.getClass(), name);
            if (f == null) return null;
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable t) { return null; }
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try { return c.getDeclaredField(name); } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static Object invoke(Object o, String name) {
        try {
            Method m = o.getClass().getDeclaredMethod(name);
            m.setAccessible(true);
            return m.invoke(o);
        } catch (Throwable t) { return null; }
    }

    private ClassCollector() {}
}
