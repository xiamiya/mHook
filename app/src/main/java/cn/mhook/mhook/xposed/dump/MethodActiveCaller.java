package cn.mhook.mhook.xposed.dump;

import de.robv.android.xposed.XposedBridge;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

/**
 * FART 式「主动调用」增强：对抽取壳骨架 dex 的每个类做
 * <clinit> / 构造器 / 静态方法 / 实例方法 的主动调用，触发壳在运行时按方法粒度
 * 回填真实 codeItem；并在过程中周期性调用 {@link CodeItemBackfiller} 把解密后的
 * 指令回填进骨架 dex。
 * <ul>
 *   <li>实例：优先无参构造；否则用 {@code Unsafe.allocateInstance} 造壳对象</li>
 *   <li>全 try/catch + 时间预算 + 每类 1ms 降速，降低触壳反主动调用/拖死风险</li>
 *   <li>outDir 非空时每 8 个类回填一次，末尾再回填一次</li>
 * </ul>
 */
public class MethodActiveCaller {

    private static final String TAG = "ActiveCall";

    public static long run(ClassLoader cl, List<String> classDescs, int budgetMs, long startIdx) {
        return run(cl, classDescs, budgetMs, startIdx, null);
    }

    public static long run(ClassLoader cl, List<String> classDescs, int budgetMs, long startIdx, File outDir) {
        if (cl == null || classDescs == null || classDescs.isEmpty()) return startIdx;
        long deadline = System.currentTimeMillis() + budgetMs;
        long idx = startIdx < 0 ? 0 : startIdx;
        int invoked = 0, classes = 0;
        int size = classDescs.size();
        while (idx < size) {
            if (System.currentTimeMillis() > deadline) break;
            String desc = classDescs.get((int) idx);
            idx++;
            String cn = descToName(desc);
            if (cn == null || skipName(cn)) continue;
            try {
                // initialize=true：触发 <clinit>，抽取壳常在此解密
                Class<?> c = Class.forName(cn, true, cl);
                if (c.isInterface()) continue;
                classes++;
                Object inst = newInstanceSafe(c);
                invoked += invokeCallables(c, inst);
            } catch (Throwable ignored) {
            }
            if (outDir != null && (classes & 7) == 0) {
                try {
                    CodeItemBackfiller.backfillDir(outDir, cl);
                } catch (Throwable ignored) {
                }
            }
            try {
                Thread.sleep(1);
            } catch (Throwable ignored) {
            }
        }
        if (outDir != null) {
            try {
                CodeItemBackfiller.backfillDir(outDir, cl);
            } catch (Throwable ignored) {
            }
        }
        if (classes > 0) {
            try {
                XposedBridge.log("MethodActiveCaller idx=" + startIdx + "->" + idx
                        + "/" + size + " classes=" + classes + " invoked=" + invoked);
            } catch (Throwable ignored) {
            }
        }
        return idx;
    }

    /**
     * 保守主动调用（安全版）：只触发 &lt;clinit&gt; + 无参构造器，不调用任何普通方法（静态/实例/带参构造）。
     * 实测调用第三方 SDK 的任意方法会触发其后台线程空回调 NPE（如 Aqara/Lumi SDK）把目标进程带走；
     * 这里只保留对抽取壳回填必要的类初始化和实例化，并跳过 SDK 包前缀。
     */
    public static long runSafe(ClassLoader cl, List<String> classDescs, int budgetMs, long startIdx) {
        if (cl == null || classDescs == null || classDescs.isEmpty()) return startIdx;
        long deadline = System.currentTimeMillis() + budgetMs;
        long idx = startIdx < 0 ? 0 : startIdx;
        int classes = 0, ctors = 0;
        int size = classDescs.size();
        while (idx < size) {
            if (System.currentTimeMillis() > deadline) break;
            String desc = classDescs.get((int) idx);
            idx++;
            String cn = descToName(desc);
            if (cn == null || skipName(cn)) continue;
            try {
                Class<?> c = Class.forName(cn, true, cl);   // 触发 <clinit>（抽取壳常在此时解密）
                if (c.isInterface()) continue;
                classes++;
                ctors += invokeNoArgCtor(c);
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(1);
            } catch (Throwable ignored) {
            }
        }
        if (classes > 0) {
            try {
                XposedBridge.log("MethodActiveCaller(runSafe) idx=" + startIdx + "->" + idx
                        + "/" + size + " classes=" + classes + " ctors=" + ctors);
            } catch (Throwable ignored) {
            }
        }
        return idx;
    }

    /** 只调用无参构造器（跳过带参构造器与所有普通方法）。 */
    private static int invokeNoArgCtor(Class<?> c) {
        int n = 0;
        try {
            for (Constructor<?> ctor : c.getDeclaredConstructors()) {
                if (ctor.getParameterTypes().length != 0) continue;
                try {
                    ctor.setAccessible(true);
                    ctor.newInstance();
                    n++;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return n;
    }

    private static Object newInstanceSafe(Class<?> c) {
        try {
            Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (Throwable t) {
            // 无无参构造：用 Unsafe.allocateInstance 造一个「壳对象」
            try {
                Class<?> u = Class.forName("sun.misc.Unsafe");
                Field f = u.getDeclaredField("theUnsafe");
                f.setAccessible(true);
                Object unsafe = f.get(null);
                Method mi = u.getMethod("allocateInstance", Class.class);
                return mi.invoke(unsafe, c);
            } catch (Throwable t2) {
                return null;
            }
        }
    }

    private static int invokeCallables(Class<?> c, Object inst) {
        int n = 0;
        try {
            for (Constructor<?> ctor : c.getDeclaredConstructors()) {
                try {
                    ctor.setAccessible(true);
                    ctor.newInstance(genArgs(ctor.getParameterTypes()));
                    n++;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (m.isBridge() || m.isSynthetic()) continue;
                int mod = m.getModifiers();
                if (Modifier.isAbstract(mod) || Modifier.isNative(mod)) continue;
                boolean stat = Modifier.isStatic(mod);
                if (!stat && inst == null) continue;
                try {
                    m.setAccessible(true);
                    m.invoke(stat ? null : inst, genArgs(m.getParameterTypes()));
                    n++;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return n;
    }

    private static Object[] genArgs(Class<?>[] types) {
        if (types == null || types.length == 0) return new Object[0];
        Object[] args = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (!t.isPrimitive()) {
                args[i] = null;
            } else if (t == boolean.class) {
                args[i] = Boolean.FALSE;
            } else if (t == char.class) {
                args[i] = Character.valueOf('\0');
            } else if (t == byte.class) {
                args[i] = Byte.valueOf((byte) 0);
            } else if (t == short.class) {
                args[i] = Short.valueOf((short) 0);
            } else if (t == int.class) {
                args[i] = Integer.valueOf(0);
            } else if (t == long.class) {
                args[i] = Long.valueOf(0L);
            } else if (t == float.class) {
                args[i] = Float.valueOf(0f);
            } else if (t == double.class) {
                args[i] = Double.valueOf(0d);
            } else {
                args[i] = null;
            }
        }
        return args;
    }

    /** 第三方 SDK / 通用库：主动调用会触发它们真实的网络/Bluetooth/回调逻辑，把目标进程打崩。 */
    private static final String[] SDK_PREFIXES = {
            "com.lumiunited.", "com.lumi.", "com.baidu.", "com.baidubce.", "com.tencent.", "com.qq.",
            "com.alibaba.", "com.alipay.", "com.umeng.", "com.bytedance.", "com.xiaomi.", "com.huawei.",
            "com.meizu.", "com.zte.", "com.aliyun.", "com.amap.", "com.autonavi.", "com.loc.",
            "com.google.android.", "com.iflytek.", "com.sina.", "com.heytap.", "com.coloros.",
            "io.reactivex.", "org.json.", "org.bouncycastle.", "org.slf4j.", "org.apache.",
            "com.reandroid.", "com.tamsiree.", "top.niunaijun.", "black.android.", "com.qmuiteam.",
            "com.chad.", "cn.mhook.", "com.facebook.", "com.squareup.", "com.bumptech.", "com.github.",
            "com.blankj.", "com.scwang.", "com.yalantis."
    };

    /** 统一跳过判断：系统/框架前缀 + 第三方 SDK 前缀（保守与激进都生效）。 */
    public static boolean skipName(String cn) {
        if (cn == null) return true;
        if (skipPkg(cn)) return true;
        for (String p : SDK_PREFIXES) {
            if (cn.startsWith(p)) return true;
        }
        return false;
    }

    private static boolean skipPkg(String cn) {
        return cn.startsWith("java.") || cn.startsWith("javax.") || cn.startsWith("android.")
                || cn.startsWith("com.android.") || cn.startsWith("dalvik.") || cn.startsWith("sun.")
                || cn.startsWith("kotlin.") || cn.startsWith("kotlinx.") || cn.startsWith("org.jf.")
                || cn.startsWith("androidx.core.") || cn.startsWith("okhttp3.") || cn.startsWith("okio.")
                || cn.startsWith("com.google.");
    }

    private static String descToName(String desc) {
        if (desc == null || desc.length() < 3) return null;
        if (!desc.startsWith("L") || !desc.endsWith(";")) return desc;
        return desc.substring(1, desc.length() - 1).replace('/', '.');
    }
}
