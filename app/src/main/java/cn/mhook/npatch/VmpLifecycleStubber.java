package cn.mhook.npatch;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jf.dexlib2.AccessFlags;
import org.jf.dexlib2.Opcode;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.builder.MethodImplementationBuilder;
import org.jf.dexlib2.builder.instruction.BuilderInstruction10x;
import org.jf.dexlib2.builder.instruction.BuilderInstruction11x;
import org.jf.dexlib2.builder.instruction.BuilderInstruction21c;
import org.jf.dexlib2.builder.instruction.BuilderInstruction31i;
import org.jf.dexlib2.builder.instruction.BuilderInstruction35c;
import org.jf.dexlib2.builder.instruction.BuilderInstruction3rc;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.MethodParameter;
import org.jf.dexlib2.immutable.ImmutableMethod;
import org.jf.dexlib2.immutable.ImmutableMethodImplementation;
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference;
import org.jf.dexlib2.immutable.reference.ImmutableTypeReference;
import org.jf.dexlib2.rewriter.DexRewriter;
import org.jf.dexlib2.rewriter.Rewriter;
import org.jf.dexlib2.rewriter.RewriterModule;
import org.jf.dexlib2.rewriter.Rewriters;
import org.jf.dexlib2.writer.io.FileDataStore;
import org.jf.dexlib2.writer.pool.DexPool;

/**
 * VMP/抽取壳留下的「native 生命周期方法」补丁：
 *  - 普通生命周期方法：重建为 `invoke-super 同名(args); return`（父类兜底，避免 UnsatisfiedLinkError）。
 *  - 启动页(Splash/Welcome/Guide...)的 onCreate：重建为「super.onCreate + new Intent 跳主页 + finish」，
 *    否则会卡在启动页（与手工脱修包一致）。
 * 纯 dexlib2，只重写命中方法体。
 */
public final class VmpLifecycleStubber {

    private static final String[] LIFECYCLE = {
            "onCreate", "onStart", "onResume", "onPause", "onStop", "onDestroy", "onRestart",
            "onNewIntent", "onActivityResult", "onRequestPermissionsResult",
            "onSaveInstanceState", "onRestoreInstanceState", "onPostCreate", "onPostResume",
            "onConfigurationChanged", "onWindowFocusChanged",
            "onCreateOptionsMenu", "onPrepareOptionsMenu", "onOptionsItemSelected",
            "onCreateView", "onViewCreated", "onAttach", "onDetach", "onDestroyView",
            "onStartCommand", "onBind", "onHandleIntent",
            "onCreateContextMenu", "onContextItemSelected"
    };

    private VmpLifecycleStubber() {
    }

    private static boolean isLifecycle(String name) {
        for (String s : LIFECYCLE) {
            if (s.equals(name)) return true;
        }
        return false;
    }

    private static boolean looksSplash(String cls) {
        String l = cls.toLowerCase();
        return l.contains("splash") || l.contains("launch") || l.contains("welcome") || l.contains("guide");
    }

    /** 扫描 dump 目录所有 dex，重写 native 生命周期方法。返回命中总数。 */
    public static int patchAll(File dexDir, String appPackage, Consumer<String> log) {
        return patchAll(dexDir, appPackage, null, null, log);
    }

    /**
     * 带清单信息的版本：使用 AndroidManifest 的 MAIN+LAUNCHER 作为入口，
     * 并从清单 Activity 列表里挑选“主页”，比类名猜测准确。
     *
     * @param launcherDotted 清单里的启动 Activity（点号类名），可为 null
     * @param activities     清单里的全部 Activity（点号类名），可为 null
     */
    public static int patchAll(File dexDir, String appPackage, String launcherDotted,
                               java.util.List<String> activities, Consumer<String> log) {
        return patchAll(dexDir, appPackage, launcherDotted, activities, null, log);
    }

    public static int patchAll(File dexDir, String appPackage, String launcherDotted,
                               java.util.List<String> activities,
                               java.util.Set<String> parents, Consumer<String> log) {
        File[] fs = dexDir.listFiles();
        if (fs == null) return 0;
        java.util.Arrays.sort(fs);
        List<File> dexes = new ArrayList<>();
        for (File f : fs) {
            if (f.isFile() && f.getName().endsWith(".dex")) dexes.add(f);
        }
        String launcherType = toType(launcherDotted);
        boolean entrySplash = launcherType != null
                ? looksSplash(launcherType) || launcherType.contains("Splash")
                : true;
        String mainType = findMainType(dexes, appPackage, launcherType, activities, parents);
        if (log != null) {
            log.accept("VMP: 入口=" + (launcherDotted != null ? launcherDotted : "未识别")
                    + (entrySplash ? "（按启动页处理）" : "（按主页处理，不跳转）")
                    + "，目标主页=" + (mainType != null ? mainType : "未找到"));
        }
        int total = 0;
        for (File f : dexes) {
            try {
                total += patchFile(f, mainType, launcherType, entrySplash);
            } catch (Throwable t) {
                if (log != null) log.accept("VMP 补丁跳过 " + f.getName() + "：" + t.getMessage());
            }
        }
        return total;
    }

    private static String toType(String dotted) {
        if (dotted == null || dotted.isEmpty()) return null;
        return "L" + dotted.replace('.', '/') + ";";
    }

    private static String simpleName(String t) {
        int slash = t.lastIndexOf('/');
        String s = slash >= 0 ? t.substring(slash + 1) : t;
        if (s.startsWith("L")) s = s.substring(1);
        if (s.endsWith(";")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * 按打分选主页（比“第一个命中”稳）：
     *  +100 简单名正好 MainActivity
     *   +60 路径含 /HomePage/
     *   +40 被别的 Activity 声明为 parentActivityName
     *   +30 singleTask/exported=false（清单暂未传入，保留位）
     *   +20 名字含 home/index
     *   -80 名字含 setting/about/permission/web/describe/manager/list/detail/splash/loading/check
     *   -100 等于入口
     */
    private static String findMainType(List<File> dexes, String appPackage, String launcherType,
                                       java.util.List<String> activities,
                                       java.util.Set<String> parents) {
        if (activities != null && !activities.isEmpty()) {
            String best = null;
            int bestScore = Integer.MIN_VALUE;
            for (String a : activities) {
                String t = toType(a);
                if (t == null || t.equals(launcherType)) continue;
                int s = scoreMain(t, parents);
                if (s > bestScore) {
                    bestScore = s;
                    best = t;
                }
            }
            if (best != null) return best;
        }
        return findMainTypeFromDex(dexes, appPackage, launcherType);
    }

    private static int scoreMain(String t, java.util.Set<String> parents) {
        String sm = simpleName(t);
        String low = t.toLowerCase();
        int s = 0;
        if (sm.equalsIgnoreCase("MainActivity")) s += 100;
        if (low.replace('.', '/').contains("/homepage/")) s += 60;
        if (parents != null) {
            for (String p : parents) {
                if (t.equals(toType(p))) {
                    s += 40;
                    break;
                }
            }
        }
        if (low.contains("home") || low.contains("index")) s += 20;
        String[] bad = {"setting", "about", "permission", "web", "describe", "manager",
                "list", "detail", "splash", "loading", "check"};
        for (String k : bad) {
            if (low.contains(k)) {
                s -= 80;
                break;
            }
        }
        return s;
    }

    /** dex 扫描兜底。 */
    private static String findMainTypeFromDex(List<File> dexes, String appPackage, String launcherType) {
        List<String> mains = new ArrayList<>();
        for (File f : dexes) {
            try {
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                DexBackedDexFile d = new DexBackedDexFile(Opcodes.getDefault(), b);
                for (ClassDef cd : d.getClasses()) {
                    String t = cd.getType();
                    int slash = t.lastIndexOf('/');
                    String simple = t.substring(slash + 1, t.length() - 1);
                    if (simple.equals("MainActivity") && !t.equals(launcherType)) mains.add(t);
                }
            } catch (Throwable ignored) {
            }
        }
        if (mains.isEmpty()) return null;
        String pkgPath = appPackage == null ? null : appPackage.replace('.', '/');
        for (String t : mains) if (t.contains("/HomePage/") || (pkgPath != null && t.startsWith("L" + pkgPath + "/HomePage/"))) return t;
        if (pkgPath != null) for (String t : mains) if (t.startsWith("L" + pkgPath + "/")) return t;
        return mains.get(0);
    }

    private static int patchFile(File dexFile, String mainType, String launcherType, boolean entrySplash) throws IOException {
        byte[] raw = java.nio.file.Files.readAllBytes(dexFile.toPath());
        File tmp = File.createTempFile("vmplife_", ".dex");
        tmp.deleteOnExit();
        try {
            int n = patchFromBytes(raw, tmp, mainType, launcherType, entrySplash);
            if (n > 0) {
                java.nio.file.Files.copy(tmp.toPath(), dexFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return n;
        } finally {
            tmp.delete();
        }
    }

    public static int patchFromBytes(byte[] dex, File outFile, final String mainType) throws IOException {
        return patchFromBytes(dex, outFile, mainType, null, true);
    }

    public static int patchFromBytes(byte[] dex, File outFile, final String mainType,
                                     final String launcherType, final boolean entrySplash) throws IOException {
        DexBackedDexFile source = new DexBackedDexFile(Opcodes.getDefault(), dex);
        final int[] count = {0};
        DexRewriter rewriter = new DexRewriter(new RewriterModule() {
            @Override
            public Rewriter<Method> getMethodRewriter(Rewriters rewriters) {
                return new Rewriter<Method>() {
                    @Override
                    public Method rewrite(Method method) {
                        if (!isTarget(method)) return method;
                        try {
                            Method m;
                            String cls = method.getDefiningClass();
                            // 启动页判定：优先用清单 MAIN+LAUNCHER 的入口类；
                            // 入口不是“启动页”语义时不做跳转，避免把真正的主页跳走
                            boolean isEntry = launcherType != null && cls.equals(launcherType);
                            boolean splash = entrySplash && (isEntry || looksSplash(cls));
                            if ("onCreate".equals(method.getName()) && splash && mainType != null) {
                                m = splashImpl(method, mainType);
                            } else {
                                m = stubSuper(method);
                            }
                            count[0]++;
                            return m;
                        } catch (Throwable t) {
                            return method;
                        }
                    }
                };
            }
        });
        org.jf.dexlib2.iface.DexFile rewritten = rewriter.getDexFileRewriter().rewrite(source);
        List<ClassDef> clsList = new ArrayList<>();
        for (ClassDef cd : rewritten.getClasses()) {
            for (Method ignored : cd.getMethods()) { /* 触发懒加载 rewrite */ }
            clsList.add(cd);
        }
        if (count[0] == 0) return 0;
        DexPool pool = new DexPool(rewritten.getOpcodes());
        for (ClassDef cd : clsList) {
            pool.internClass(cd);
        }
        pool.writeTo(new FileDataStore(outFile));
        return count[0];
    }

    private static boolean isTarget(Method m) {
        if ((m.getAccessFlags() & AccessFlags.NATIVE.getValue()) == 0) return false;
        if ((m.getAccessFlags() & AccessFlags.ABSTRACT.getValue()) != 0) return false;
        return isLifecycle(m.getName());
    }

    /** super.同名(args) ; (move-result ;) return。 */
    private static Method stubSuper(Method m) {
        List<? extends MethodParameter> params = m.getParameters();
        int pcount = params.size();
        boolean isStatic = (m.getAccessFlags() & AccessFlags.STATIC.getValue()) != 0;
        int ins = pcount + (isStatic ? 0 : 1);
        int regCount = ins + 1;
        int base = regCount - ins;

        List<String> ptypes = new ArrayList<>();
        for (MethodParameter p : params) ptypes.add(p.getType());
        ImmutableMethodReference ref = new ImmutableMethodReference(
                m.getDefiningClass(), m.getName(), ptypes, m.getReturnType());

        MethodImplementationBuilder b = new MethodImplementationBuilder(regCount);
        int argCount = pcount + (isStatic ? 0 : 1);
        emitInvokeSuper(b, base, argCount, ref);
        emitReturn(b, m.getReturnType(), 0);
        return rebuild(m, ImmutableMethodImplementation.of(b.getMethodImplementation()));
    }

    /** super.onCreate(bundle); new Intent(this, Main); setClass; addFlags(NEW_TASK); startActivity; finish; return。 */
    private static Method splashImpl(Method m, String mainType) {
        // 期望签名 (Landroid/os/Bundle;)V
        List<? extends MethodParameter> params = m.getParameters();
        String bundleType = params.size() > 0 ? params.get(0).getType() : "Landroid/os/Bundle;";
        List<String> ptypes = new ArrayList<>();
        for (MethodParameter p : params) ptypes.add(p.getType());
        ImmutableMethodReference superRef = new ImmutableMethodReference(
                m.getDefiningClass(), "onCreate", ptypes, "V");

        int ins = params.size() + 1;              // this + params
        int regCount = ins + 2;                   // v0,v1 临时
        int base = regCount - ins;                // p0 here
        int p0 = base;
        MethodImplementationBuilder b = new MethodImplementationBuilder(regCount);

        // invoke-super {p0, p1}, onCreate(params)
        emitInvokeSuper(b, base, ins, superRef);

        // v0 = new Intent()
        b.addInstruction(new BuilderInstruction21c(Opcode.NEW_INSTANCE, 0,
                new ImmutableTypeReference("Landroid/content/Intent;")));
        b.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_DIRECT, 1, 0, 0, 0, 0, 0,
                new ImmutableMethodReference("Landroid/content/Intent;", "<init>",
                        new ArrayList<String>(), "V")));
        // const-class v1, Main
        b.addInstruction(new BuilderInstruction21c(Opcode.CONST_CLASS, 1,
                new ImmutableTypeReference(mainType)));
        // invoke-virtual {v0, p0, v1}, Intent.setClass(Context,Class)Intent
        b.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 3, 0, p0, 1, 0, 0,
                new ImmutableMethodReference("Landroid/content/Intent;", "setClass",
                        java.util.Arrays.asList("Landroid/content/Context;", "Ljava/lang/Class;"),
                        "Landroid/content/Intent;")));
        // const v1, 0x10000000 (FLAG_ACTIVITY_NEW_TASK)
        b.addInstruction(new BuilderInstruction31i(Opcode.CONST, 1, 0x10000000));
        // invoke-virtual {v0, v1}, Intent.addFlags(I)Intent
        b.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0,
                new ImmutableMethodReference("Landroid/content/Intent;", "addFlags",
                        java.util.Collections.singletonList("I"), "Landroid/content/Intent;")));
        // invoke-virtual {p0, v0}, Activity.startActivity(Intent)V
        b.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 2, p0, 0, 0, 0, 0,
                new ImmutableMethodReference("Landroid/app/Activity;", "startActivity",
                        java.util.Collections.singletonList("Landroid/content/Intent;"), "V")));
        // invoke-virtual {p0}, Activity.finish()V
        b.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, p0, 0, 0, 0, 0,
                new ImmutableMethodReference("Landroid/app/Activity;", "finish",
                        new ArrayList<String>(), "V")));
        b.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        return rebuild(m, ImmutableMethodImplementation.of(b.getMethodImplementation()));
    }

    private static void emitInvokeSuper(MethodImplementationBuilder b, int base, int argCount, ImmutableMethodReference ref) {
        if (argCount <= 5) {
            b.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_SUPER, argCount,
                    clamp(base), clamp(base + 1), clamp(base + 2), clamp(base + 3), clamp(base + 4), ref));
        } else {
            b.addInstruction(new BuilderInstruction3rc(Opcode.INVOKE_SUPER_RANGE, base, argCount, ref));
        }
    }

    private static void emitReturn(MethodImplementationBuilder b, String ret, int reg) {
        if ("V".equals(ret)) {
            b.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        } else if ("J".equals(ret) || "D".equals(ret)) {
            b.addInstruction(new BuilderInstruction11x(Opcode.MOVE_RESULT_WIDE, reg));
            b.addInstruction(new BuilderInstruction11x(Opcode.RETURN_WIDE, reg));
        } else if (ret.startsWith("L") || ret.startsWith("[")) {
            b.addInstruction(new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, reg));
            b.addInstruction(new BuilderInstruction11x(Opcode.RETURN_OBJECT, reg));
        } else {
            b.addInstruction(new BuilderInstruction11x(Opcode.MOVE_RESULT, reg));
            b.addInstruction(new BuilderInstruction11x(Opcode.RETURN, reg));
        }
    }

    private static int clamp(int r) {
        return r < 0 ? 0 : (r > 15 ? 15 : r);
    }

    private static Method rebuild(Method m, ImmutableMethodImplementation impl) {
        int acc = m.getAccessFlags() & ~AccessFlags.NATIVE.getValue();
        return new ImmutableMethod(
                m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(), acc,
                m.getAnnotations(), m.getHiddenApiRestrictions(), impl);
    }
}
