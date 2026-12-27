package cn.mhook.npatch;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.jf.dexlib2.AccessFlags;
import org.jf.dexlib2.Opcode;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.builder.MethodImplementationBuilder;
import org.jf.dexlib2.builder.instruction.BuilderInstruction10x;
import org.jf.dexlib2.builder.instruction.BuilderInstruction11n;
import org.jf.dexlib2.builder.instruction.BuilderInstruction11x;
import org.jf.dexlib2.builder.instruction.BuilderInstruction21s;
import org.jf.dexlib2.builder.instruction.BuilderInstruction35c;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.instruction.Instruction;
import org.jf.dexlib2.iface.instruction.ReferenceInstruction;
import org.jf.dexlib2.iface.reference.MethodReference;
import org.jf.dexlib2.iface.reference.Reference;
import org.jf.dexlib2.iface.reference.TypeReference;
import org.jf.dexlib2.immutable.ImmutableClassDef;
import org.jf.dexlib2.immutable.ImmutableMethod;
import org.jf.dexlib2.immutable.ImmutableMethodImplementation;
import org.jf.dexlib2.immutable.ImmutableMethodParameter;
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference;
import org.jf.dexlib2.writer.io.FileDataStore;
import org.jf.dexlib2.writer.pool.DexPool;

/**
 * 壳桩空实现注入（脱修“删壳调用”的等价安全做法，不改原 dex 指令）：
 *
 * 去壳后真实 dex 里常常残留对壳桩类（如 360 的 Lcom/stub/StubApp;）的方法调用
 * （interface11(I)V / mark()V 等）。壳 dex 被剔除后这些引用会解析失败 → 运行时崩。
 *
 * 本类扫描 dump 目录所有 dex，找出「被引用但未定义」的壳桩类及其被调用的方法，
 * 生成一个空实现的桩类 dex（classes_stub.dex，排序最后），让残留调用变成无害 no-op。
 *
 * 纯 dexlib2，无需重编引擎；不修改任何已存在的 dex 指令。
 */
public final class ShellStubGenerator {

    /** 壳桩类命名前缀（被引用但未定义时才生成空实现）。 */
    private static final String[] SHELL_TYPE_PREFIXES = {
            "Lcom/stub/",              // 360 Jiagu（com.stub.StubApp）
            "Lcom/qihoo/util/",        // 360 util 壳桩
            "Lcom/tencent/StubShell/", // 腾讯乐固
            "Lcom/secneo/apkwrapper/", // 梆梆企业
            "Lcom/SecShell/",          // 梆梆
    };

    private ShellStubGenerator() {
    }

    private static final class StubMethod {
        final String name;
        final List<String> params;
        final String ret;
        final boolean isStatic;
        final boolean isCtor;

        StubMethod(String name, List<String> params, String ret, boolean isStatic, boolean isCtor) {
            this.name = name;
            this.params = params;
            this.ret = ret;
            this.isStatic = isStatic;
            this.isCtor = isCtor;
        }

        String sig() {
            return name + "(" + String.join(",", params) + ")" + ret;
        }
    }

    private static boolean isShellType(String t) {
        if (t == null) return false;
        for (String p : SHELL_TYPE_PREFIXES) {
            if (t.startsWith(p)) return true;
        }
        return t.endsWith("/StubApp;");
    }

    /**
     * 扫描 dexDir 内 classes*.dex，注入壳桩空实现 dex。
     *
     * @return 生成的桩方法总数（0 = 无需注入）
     */
    public static int generate(File dexDir, Consumer<String> log) throws Exception {
        File[] files = dexDir.listFiles();
        if (files == null) return 0;
        java.util.Arrays.sort(files);

        Set<String> defined = new HashSet<>();
        Map<String, Map<String, StubMethod>> stubs = new LinkedHashMap<>();

        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".dex")) continue;
            if (f.getName().equals("classes_stub.dex")) continue;
            byte[] bytes;
            try {
                bytes = java.nio.file.Files.readAllBytes(f.toPath());
            } catch (Throwable t) {
                continue;
            }
            DexBackedDexFile d;
            try {
                d = new DexBackedDexFile(Opcodes.getDefault(), bytes);
            } catch (Throwable t) {
                continue;
            }
            for (ClassDef cd : d.getClasses()) {
                defined.add(cd.getType());
            }
            for (ClassDef cd : d.getClasses()) {
                for (Method m : cd.getMethods()) {
                    MethodImplementation impl = m.getImplementation();
                    if (impl == null) continue;
                    for (Instruction ins : impl.getInstructions()) {
                        if (!(ins instanceof ReferenceInstruction)) continue;
                        Reference ref = ((ReferenceInstruction) ins).getReference();
                        if (ref instanceof MethodReference) {
                            MethodReference mr = (MethodReference) ref;
                            String dc = mr.getDefiningClass();
                            if (!isShellType(dc)) continue;
                            Opcode op = ins.getOpcode();
                            boolean isStatic = (op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE);
                            boolean isCtor = "<init>".equals(mr.getName());
                            List<String> params = new ArrayList<>();
                            for (CharSequence pt : mr.getParameterTypes()) params.add(pt.toString());
                            StubMethod sm = new StubMethod(mr.getName(), params, mr.getReturnType(), isStatic, isCtor);
                            stubs.computeIfAbsent(dc, k -> new LinkedHashMap<>()).put(sm.sig(), sm);
                        } else if (ref instanceof TypeReference) {
                            String t = ((TypeReference) ref).getType();
                            if (isShellType(t)) {
                                stubs.computeIfAbsent(t, k -> new LinkedHashMap<>());
                            }
                        }
                    }
                }
            }
        }

        // 只保留「被引用但未定义」的壳类
        Map<String, Map<String, StubMethod>> need = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, StubMethod>> e : stubs.entrySet()) {
            if (defined.contains(e.getKey())) continue;
            need.put(e.getKey(), e.getValue());
        }
        if (need.isEmpty()) {
            return 0;
        }

        List<ImmutableClassDef> classes = new ArrayList<>();
        int totalMethods = 0;
        for (Map.Entry<String, Map<String, StubMethod>> e : need.entrySet()) {
            String type = e.getKey();
            List<ImmutableMethod> direct = new ArrayList<>();
            List<ImmutableMethod> virtual = new ArrayList<>();
            boolean hasCtor = false;
            for (StubMethod sm : e.getValue().values()) {
                List<ImmutableMethodParameter> ps = new ArrayList<>();
                for (String pt : sm.params) ps.add(new ImmutableMethodParameter(pt,
                        (Set<org.jf.dexlib2.iface.Annotation>) null, null));
                int acc;
                if (sm.isCtor) {
                    acc = AccessFlags.PUBLIC.getValue() | AccessFlags.CONSTRUCTOR.getValue();
                    hasCtor = true;
                } else if (sm.isStatic) {
                    acc = AccessFlags.PUBLIC.getValue() | AccessFlags.STATIC.getValue();
                } else {
                    acc = AccessFlags.PUBLIC.getValue();
                }
                ImmutableMethod im = new ImmutableMethod(
                        type, sm.name, ps, sm.ret, acc,
                        (Set<org.jf.dexlib2.iface.Annotation>) null,
                        (Set<org.jf.dexlib2.HiddenApiRestriction>) null,
                        emptyImpl(sm));
                if (sm.isStatic || sm.isCtor) direct.add(im);
                else virtual.add(im);
                totalMethods++;
            }
            if (!hasCtor) {
                // 补一个默认构造函数，保证类可实例化且通过校验
                direct.add(new ImmutableMethod(
                        type, "<init>", new ArrayList<ImmutableMethodParameter>(), "V",
                        AccessFlags.PUBLIC.getValue() | AccessFlags.CONSTRUCTOR.getValue(),
                        (Set<org.jf.dexlib2.iface.Annotation>) null,
                        (Set<org.jf.dexlib2.HiddenApiRestriction>) null,
                        emptyImpl(new StubMethod("<init>", new ArrayList<String>(), "V", false, true))));
                totalMethods++;
            }
            ImmutableClassDef cd = new ImmutableClassDef(
                    type,
                    AccessFlags.PUBLIC.getValue() | 0x0020 /*ACC_SUPER*/,
                    "Ljava/lang/Object;",
                    new ArrayList<String>(),
                    null,
                    null,
                    new ArrayList<>(),
                    new ArrayList<>(),
                    direct,
                    virtual);
            classes.add(cd);
        }

        // 写出 classes_stub.dex（文件名排序在 classesN.dex 之后，引擎会顺序带上）
        File out = new File(dexDir, "classes_stub.dex");
        DexPool pool = new DexPool(Opcodes.getDefault());
        for (ImmutableClassDef cd : classes) {
            pool.internClass(cd);
        }
        try (FileOutputStream fos = new FileOutputStream(out)) {
            pool.writeTo(new FileDataStore(out));
        }

        if (log != null) {
            StringBuilder sb = new StringBuilder("壳桩空实现：");
            sb.append(classes.size()).append(" 个类 / ").append(totalMethods).append(" 个方法 -> ");
            sb.append("classes_stub.dex");
            log.accept(sb.toString());
            for (String t : need.keySet()) {
                log.accept("  桩类 " + t + "：" + need.get(t).size() + " 方法");
            }
        }
        return totalMethods;
    }

    /**
     * dump 内没有任何 Application 候选（应用本身无自定义 Application，如主题魔盒）时，
     * 注入一个默认 Application 子类，让脱修引擎把清单 Application 指向它，
     * 而不是回退到已被剔除的壳类（会导致启动崩溃）。纯 app 侧，无需重编引擎。
     */
    public static boolean ensureDefaultApplication(File dexDir, Consumer<String> log) throws Exception {
        File[] files = dexDir.listFiles();
        if (files == null) return false;
        java.util.Arrays.sort(files);
        java.util.List<File> dexes = new ArrayList<>();
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".dex")) dexes.add(f);
        }
        java.util.List<String[]> apps = DexScanner.findApplicationHierarchy(dexes);
        if (!apps.isEmpty()) {
            if (log != null) log.accept("已有 Application 候选 " + apps.size() + " 个，无需注入默认 Application");
            return false;
        }

        final String TYPE = "Lmhook/bridge/DefaultApp;";
        // <init>: invoke-direct {p0}, Landroid/app/Application;-><init>()V ; return-void
        MethodImplementationBuilder mib = new MethodImplementationBuilder(1);
        mib.addInstruction(new BuilderInstruction35c(
                Opcode.INVOKE_DIRECT, 1, 0, 0, 0, 0, 0,
                new ImmutableMethodReference("Landroid/app/Application;", "<init>",
                        new ArrayList<String>(), "V")));
        mib.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        ImmutableMethodImplementation ctorImpl = ImmutableMethodImplementation.of(mib.getMethodImplementation());
        ImmutableMethod ctor = new ImmutableMethod(
                TYPE, "<init>", new ArrayList<ImmutableMethodParameter>(), "V",
                AccessFlags.PUBLIC.getValue() | AccessFlags.CONSTRUCTOR.getValue(),
                (Set<org.jf.dexlib2.iface.Annotation>) null,
                (Set<org.jf.dexlib2.HiddenApiRestriction>) null,
                ctorImpl);

        ImmutableClassDef cd = new ImmutableClassDef(
                TYPE,
                AccessFlags.PUBLIC.getValue() | 0x0020 /*ACC_SUPER*/,
                "Landroid/app/Application;",
                new ArrayList<String>(),
                null,
                null,
                new ArrayList<>(),
                new ArrayList<>(),
                java.util.Collections.singletonList(ctor),
                new ArrayList<ImmutableMethod>());

        File stub = new File(dexDir, "classes_stub.dex");
        DexPool pool = new DexPool(Opcodes.getDefault());
        if (stub.exists()) {
            try {
                byte[] b = java.nio.file.Files.readAllBytes(stub.toPath());
                DexBackedDexFile d = new DexBackedDexFile(Opcodes.getDefault(), b);
                for (ClassDef c : d.getClasses()) {
                    pool.internClass(c);
                }
            } catch (Throwable ignore) {
            }
        }
        pool.internClass(cd);
        try (FileOutputStream fos = new FileOutputStream(stub)) {
            pool.writeTo(new FileDataStore(stub));
        }
        if (log != null) log.accept("dump 内无真实 Application：注入默认 Application 子类 mhook.bridge.DefaultApp");
        return true;
    }

    private static ImmutableMethodImplementation emptyImpl(StubMethod sm) {
        int ins = sm.params.size() + (sm.isStatic ? 0 : 1);
        // 特例 1：getDex(DexFile)Enumeration -> 返回 dexFile.entries()
        // 360 壳用它把 dex 暴露给壳；壳剔除后返回 null 会让调用方遍历时 NPE。
        if ("Ljava/util/Enumeration;".equals(sm.ret)
                && sm.params.size() == 1
                && "Ldalvik/system/DexFile;".equals(sm.params.get(0))) {
            int regCount = Math.max(ins, 2);
            int base = regCount - ins;
            int dexReg = sm.isStatic ? base : base + 1;
            MethodImplementationBuilder mb = new MethodImplementationBuilder(regCount);
            mb.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, dexReg, 0, 0, 0, 0,
                    new ImmutableMethodReference("Ldalvik/system/DexFile;", "entries",
                            java.util.Collections.<String>emptyList(), "Ljava/util/Enumeration;")));
            mb.addInstruction(new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
            mb.addInstruction(new BuilderInstruction11x(Opcode.RETURN_OBJECT, 0));
            return ImmutableMethodImplementation.of(mb.getMethodImplementation());
        }

        // 特例 2：requestPermissions(Activity, String[])V -> 透传到 Activity.requestPermissions(..., 0)
        // 否则权限申请被静默吞掉，后续功能异常。
        if ("V".equals(sm.ret) && sm.name.toLowerCase().contains("permission")) {
            int actIdx = sm.params.indexOf("Landroid/app/Activity;");
            int strIdx = sm.params.indexOf("[Ljava/lang/String;");
            if (actIdx >= 0 && strIdx >= 0) {
                int regCount = ins + 1;
                int base = regCount - ins;
                int codeReg = regCount - 1;
                int actReg = base + (sm.isStatic ? actIdx : actIdx + 1);
                int strReg = base + (sm.isStatic ? strIdx : strIdx + 1);
                MethodImplementationBuilder mb = new MethodImplementationBuilder(regCount);
                mb.addInstruction(new BuilderInstruction11n(Opcode.CONST_4, codeReg, 0));
                mb.addInstruction(new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 3,
                        actReg, strReg, codeReg, 0, 0,
                        new ImmutableMethodReference("Landroid/app/Activity;", "requestPermissions",
                                java.util.Arrays.asList("[Ljava/lang/String;", "I"), "V")));
                mb.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
                return ImmutableMethodImplementation.of(mb.getMethodImplementation());
            }
        }
        // 直通：返回类型为对象/数组且某参数类型与返回类型相同 → 返回该参数。
        // 典型：360 壳 API Lcom/stub/StubApp;->getOrigApplicationContext(Context)Context
        // 必须原样返回传入的 Context，返回 null 会导致调用方拿到 null Context → NPE。
        if (sm.ret != null && (sm.ret.startsWith("L") || sm.ret.startsWith("["))) {
            for (int j = 0; j < sm.params.size(); j++) {
                if (sm.ret.equals(sm.params.get(j))) {
                    int regCount = Math.max(ins, 1);
                    int reg = regCount - ins + (sm.isStatic ? j : j + 1);
                    MethodImplementationBuilder mb = new MethodImplementationBuilder(regCount);
                    mb.addInstruction(new BuilderInstruction11x(Opcode.RETURN_OBJECT, reg));
                    return ImmutableMethodImplementation.of(mb.getMethodImplementation());
                }
            }
        }
        boolean wide = "J".equals(sm.ret) || "D".equals(sm.ret);
        int regCount = Math.max(ins, wide ? 2 : 1);

        MethodImplementationBuilder mib = new MethodImplementationBuilder(regCount);
        if (sm.isCtor) {
            int p0 = regCount - ins; // 实例方法首参寄存器
            mib.addInstruction(new BuilderInstruction35c(
                    Opcode.INVOKE_DIRECT, 1, p0, 0, 0, 0, 0,
                    new ImmutableMethodReference("Ljava/lang/Object;", "<init>",
                            new ArrayList<String>(), "V")));
            mib.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        } else if ("V".equals(sm.ret)) {
            mib.addInstruction(new BuilderInstruction10x(Opcode.RETURN_VOID));
        } else if (wide) {
            mib.addInstruction(new BuilderInstruction21s(Opcode.CONST_WIDE_16, 0, 0));
            mib.addInstruction(new BuilderInstruction11x(Opcode.RETURN_WIDE, 0));
        } else if (sm.ret != null && sm.ret.startsWith("L") || (sm.ret != null && sm.ret.startsWith("["))) {
            mib.addInstruction(new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
            mib.addInstruction(new BuilderInstruction11x(Opcode.RETURN_OBJECT, 0));
        } else {
            mib.addInstruction(new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
            mib.addInstruction(new BuilderInstruction11x(Opcode.RETURN, 0));
        }
        return ImmutableMethodImplementation.of(mib.getMethodImplementation());
    }
}
