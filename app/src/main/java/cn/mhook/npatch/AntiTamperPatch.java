package cn.mhook.npatch;

import java.io.File;
import java.io.IOException;

import org.jf.dexlib2.Opcode;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.dexbacked.DexBackedDexFile;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.DexFile;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.immutable.ImmutableMethod;
import org.jf.dexlib2.builder.Label;
import org.jf.dexlib2.builder.MethodImplementationBuilder;
import org.jf.dexlib2.builder.instruction.BuilderInstruction10x;
import org.jf.dexlib2.builder.instruction.BuilderInstruction11n;
import org.jf.dexlib2.builder.instruction.BuilderInstruction11x;
import org.jf.dexlib2.builder.instruction.BuilderInstruction21c;
import org.jf.dexlib2.builder.instruction.BuilderInstruction21t;
import org.jf.dexlib2.builder.instruction.BuilderInstruction22c;
import org.jf.dexlib2.builder.instruction.BuilderInstruction35c;
import org.jf.dexlib2.immutable.ImmutableMethodImplementation;
import org.jf.dexlib2.immutable.reference.ImmutableFieldReference;
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference;
import org.jf.dexlib2.immutable.reference.ImmutableTypeReference;
import org.jf.dexlib2.rewriter.DexRewriter;
import org.jf.dexlib2.rewriter.Rewriter;
import org.jf.dexlib2.rewriter.RewriterModule;
import org.jf.dexlib2.rewriter.Rewriters;
import org.jf.dexlib2.writer.io.FileDataStore;
import org.jf.dexlib2.writer.pool.DexPool;

/**
 * 通用反自毁补丁：把「签名/完整性校验」类布尔方法改成直接 return true。
 * 覆盖硬编码指纹比较（SignCheck.check / isGenuine 等静态校验中和无法中和的模式）。
 */
public class AntiTamperPatch {
    /** 反自毁补丁总开关：仅「静态校验中和(高级·反自毁)」需要，其它过签方式由调用方置 false。 */
    public static volatile boolean enabled = true;

    private static final String[] CLASS_KEYWORDS = {
            "signcheck", "genuine", "fingerprint", "cert"
    };

    private static final String[] REF_KEYWORDS = {
            "android/content/pm/signature", "android/content/pm/signinginfo",
            "->signatures", "signinginfo", "getpackagesigninginfo",
            "fingerprint", "signcheck", "genuine"
    };

    /** 预过滤关键字（全部小写 ASCII）：命中任一才值得跑 dexlib2（与匹配条件一一对应，无漏网）。 */
    private static final String[] PREFILTER_KEYWORDS = {
            "signcheck", "genuine", "fingerprint", "cert",
            "signature", "signinginfo", "getpackagesigninginfo", "getpackageinfo",
            "system;->exit", "qunxun/baselib/base/fj"
    };

    /** 就地修改 dex 文件，返回修补方法数。 */
    public static int patch(File dexFile) throws IOException {
        File tmpOut = File.createTempFile("antidex_out_", ".dex");
        tmpOut.deleteOnExit();
        try {
            int n = patch(tmpOut, dexFile);
            if (n > 0) {
                java.nio.file.Files.copy(tmpOut.toPath(), dexFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return n;
        } finally {
            tmpOut.delete();
        }
    }

    /** 内存版：修补 dex 字节，返回新字节。 */
    public static byte[] patchBytes(byte[] dex) throws IOException {
        File tmpOut = File.createTempFile("antidex_out_", ".dex");
        tmpOut.deleteOnExit();
        try {
            int n = patchFromBytes(dex, tmpOut);
            if (n <= 0) return dex;
            return java.nio.file.Files.readAllBytes(tmpOut.toPath());
        } finally {
            tmpOut.delete();
        }
    }

    /** 大小写不敏感地在 dex 原始字节里找关键字；0 命中则无需 dexlib2（当前整包重建纯浪费）。 */
    private static boolean likelyHasTarget(byte[] dex) {
        for (String k : PREFILTER_KEYWORDS) {
            byte[] needle = k.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            int n = needle.length;
            outer:
            for (int i = 0; i + n <= dex.length; i++) {
                if ((dex[i] | 0x20) != needle[0]) continue;
                for (int j = 1; j < n; j++) {
                    if ((dex[i + j] | 0x20) != needle[j]) continue outer;
                }
                return true;
            }
        }
        return false;
    }

    /** 内存核心：byte[] 加载 dex（免临时文件）→ 预过滤 → 0 命中短路（不写 outFile）→ 有命中才 DexPool 重建。 */
    public static int patchFromBytes(byte[] dex, File outFile) throws IOException {
        if (!likelyHasTarget(dex)) return 0;
        DexBackedDexFile source = new DexBackedDexFile(Opcodes.getDefault(), dex);
        final int[] count = {0};
        DexRewriter rewriter = new DexRewriter(new RewriterModule() {
            @Override
            public Rewriter<Method> getMethodRewriter(Rewriters rewriters) {
                return new Rewriter<Method>() {
                    @Override
                    public Method rewrite(Method method) {
                        if (isLaunchExitVerifier(method)) {
                            count[0]++;
                            return emptyVoid(method);
                        }
                        if (isFjOnCreate(method)) {
                            count[0]++;
                            return rebuildFjOnCreate(method);
                        }
                        if (isAntiTamper(method)) {
                            count[0]++;
                            return returnTrue(method);
                        }
                        return method;
                    }
                };
            }
        });
        DexFile rewritten = rewriter.getDexFileRewriter().rewrite(source);
        java.util.List<ClassDef> clsList = new java.util.ArrayList<>();
        for (ClassDef cd : rewritten.getClasses()) {
            // 必须真实迭代 methods 触发懒加载的 method 级 rewrite，count[0] 才会累加
            for (org.jf.dexlib2.iface.Method ignored : cd.getMethods()) { }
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

    /** 处理 APK 内全部 classes*.dex（重写 APK，保留 STORED 资源），返回修补方法总数。 */
    public static int patchApkDexes(File inApk, File outApk) throws IOException {
        return patchApkDexes(inApk, outApk, null);
    }

    /** 带进度回调版本：每个 dex 扫描/命中都会回调，避免长时间无输出让用户误以为卡死。 */
    public static int patchApkDexes(File inApk, File outApk, java.util.function.Consumer<String> log) throws IOException {
        // 反自毁补丁总开关：只有「静态校验中和(高级·反自毁)」需要它。
        // 其它过签方式（Fux/IO/DPatch/SR/NPatch/静态基础）自带运行时伪造，
        // 不该顺带改 dex（脱修引擎第 6 步会无条件调到这里，靠这个开关关掉）。
        if (!enabled) {
            if (log != null) log.accept("  反自毁补丁已按所选过签方式关闭");
            try (java.io.InputStream in = new java.io.FileInputStream(inApk);
                 java.io.OutputStream out = new java.io.FileOutputStream(outApk)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
            }
            return 0;
        }
        int total = 0;
        if (log != null) log.accept("  正在解包并逐个 dex 做关键字预筛 + 方法重写（大包可能耗时 1~2 分钟，请勿退出）...");
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(inApk);
             ZipUtil.CountingOutputStream counting = new ZipUtil.CountingOutputStream(new java.io.FileOutputStream(outApk));
             java.util.zip.ZipOutputStream zout = new java.util.zip.ZipOutputStream(counting)) {
            byte[] buf = new byte[65536];
            for (var e = zip.entries(); e.hasMoreElements(); ) {
                java.util.zip.ZipEntry ze = e.nextElement();
                String name = ze.getName();
                byte[] data = null;
                if (name.startsWith("classes") && name.endsWith(".dex")) {
                    if (log != null) log.accept("  扫描 " + name + " ...");
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    try (java.io.InputStream is = zip.getInputStream(ze)) {
                        int n;
                        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                    }
                    byte[] dexBytes = bos.toByteArray();
                    if (likelyHasTarget(dexBytes)) {
                        if (log != null) log.accept("  命中特征，正在重写 " + name + " 中的校验方法...");
                        File tmpOut = File.createTempFile("antidex_out_", ".dex");
                        tmpOut.deleteOnExit();
                        try {
                            int n = patchFromBytes(dexBytes, tmpOut);
                            if (n > 0) {
                                data = java.nio.file.Files.readAllBytes(tmpOut.toPath());
                                total += n;
                                if (log != null) log.accept("  " + name + " 命中 " + n + " 个方法");
                            } else if (log != null) {
                                log.accept("  " + name + " 无命中，保持原样");
                            }
                        } catch (Throwable t) {
                            data = null;
                            if (log != null) log.accept("  " + name + " 重写失败，保持原样");
                        } finally {
                            tmpOut.delete();
                        }
                    } else if (log != null) {
                        log.accept("  " + name + " 无特征，跳过");
                    }
                }
                java.util.zip.ZipEntry ne = new java.util.zip.ZipEntry(name);
                if (data != null) {
                    ne.setMethod(java.util.zip.ZipEntry.DEFLATED);
                } else if (ze.getMethod() == java.util.zip.ZipEntry.STORED) {
                    ne.setMethod(java.util.zip.ZipEntry.STORED);
                    ne.setSize(ze.getSize());
                    ne.setCompressedSize(ze.getCompressedSize());
                    ne.setCrc(ze.getCrc());
                } else {
                    ne.setMethod(java.util.zip.ZipEntry.DEFLATED);
                }
                ZipUtil.alignStoreEntry(counting.count(), ne, name);
                zout.putNextEntry(ne);
                if (data != null) {
                    zout.write(data);
                } else {
                    try (java.io.InputStream is = zip.getInputStream(ze)) {
                        int n;
                        while ((n = is.read(buf)) != -1) zout.write(buf, 0, n);
                    }
                }
                zout.closeEntry();
            }
        }
        return total;
    }

    /** 修补 dex 输出到 outFile，返回修补方法数。0 命中不写 outFile。 */
    public static int patch(File outFile, File dexFile) throws IOException {
        byte[] raw = java.nio.file.Files.readAllBytes(dexFile.toPath());
        return patchFromBytes(raw, outFile);
    }

    private static boolean isAntiTamper(Method method) {
        if (!"Z".equals(method.getReturnType())) return false;
        int acc = method.getAccessFlags();
        if ((acc & org.jf.dexlib2.AccessFlags.ABSTRACT.getValue()) != 0) return false;
        if ((acc & org.jf.dexlib2.AccessFlags.NATIVE.getValue()) != 0) return false;
        String cls = method.getDefiningClass().toLowerCase();
        for (String k : CLASS_KEYWORDS) {
            if (cls.contains(k)) return true;
        }
        org.jf.dexlib2.iface.MethodImplementation impl = method.getImplementation();
        if (impl == null) return false;
        for (org.jf.dexlib2.iface.instruction.Instruction insn : impl.getInstructions()) {
            if (insn instanceof org.jf.dexlib2.iface.instruction.ReferenceInstruction) {
                String r = ((org.jf.dexlib2.iface.instruction.ReferenceInstruction) insn)
                        .getReference().toString().toLowerCase();
                for (String k : REF_KEYWORDS) {
                    if (r.contains(k)) return true;
                }
            }
        }
        return false;
    }

    /** void 方法 + 引用 System.exit + 引用签名类 = 启动期自毁校验（System.exit(0) 自杀）。 */
    private static boolean isLaunchExitVerifier(Method method) {
        if (!"V".equals(method.getReturnType())) return false;
        int acc = method.getAccessFlags();
        if ((acc & org.jf.dexlib2.AccessFlags.ABSTRACT.getValue()) != 0) return false;
        if ((acc & org.jf.dexlib2.AccessFlags.NATIVE.getValue()) != 0) return false;
        org.jf.dexlib2.iface.MethodImplementation impl = method.getImplementation();
        if (impl == null) return false;
        boolean hasExit = false;
        boolean hasSig = false;
        for (org.jf.dexlib2.iface.instruction.Instruction insn : impl.getInstructions()) {
            if (insn instanceof org.jf.dexlib2.iface.instruction.ReferenceInstruction) {
                String r = ((org.jf.dexlib2.iface.instruction.ReferenceInstruction) insn)
                        .getReference().toString().toLowerCase();
                if (r.contains("java/lang/system;->exit")) hasExit = true;
                if (r.contains("signature") || r.contains("signinginfo")
                        || r.contains("getpackageinfo")) hasSig = true;
            }
        }
        return hasExit && hasSig;
    }

    /** Media One 的 FJ.onCreate：启动 Activity 基类，末尾有 MD5(签名) 校验 → finish()。 */
    private static boolean isFjOnCreate(Method method) {
        return "Lcom/qunxun/baselib/base/FJ;".equals(method.getDefiningClass())
                && "onCreate".equals(method.getName());
    }

    private static Method emptyVoid(Method method) {
        org.jf.dexlib2.iface.MethodImplementation origImpl = method.getImplementation();
        int params = 0;
        for (Object ignored : method.getParameters()) params++;
        int insSize = params + (((method.getAccessFlags() & org.jf.dexlib2.AccessFlags.STATIC.getValue()) != 0) ? 0 : 1);
        int regCount = Math.max(insSize, origImpl != null ? origImpl.getRegisterCount() : 1);
        MethodImplementationBuilder mib = new MethodImplementationBuilder(regCount);
        mib.addInstruction(new BuilderInstruction10x(org.jf.dexlib2.Opcode.RETURN_VOID));
        ImmutableMethodImplementation impl = ImmutableMethodImplementation.of(mib.getMethodImplementation());
        return new ImmutableMethod(
                method.getDefiningClass(),
                method.getName(),
                method.getParameters(),
                method.getReturnType(),
                method.getAccessFlags(),
                method.getAnnotations(),
                method.getHiddenApiRestrictions(),
                impl
        );
    }

    /** 重建 FJ.onCreate：保留业务逻辑，删除末尾 MD5(签名) 校验 → finish() 段。 */
    private static Method rebuildFjOnCreate(Method method) {
        final String FJ = "Lcom/qunxun/baselib/base/FJ;";
        MethodImplementationBuilder mib = new MethodImplementationBuilder(3);
        // p0=this -> reg1, p1 (bundle/临时) -> reg2, v0 -> reg0

        // invoke-super {p0, p1}, onCreate(Bundle)V
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_SUPER, 2, 1, 2, 0, 0, 0,
                new ImmutableMethodReference("Lcom/trello/rxlifecycle3/components/support/RxAppCompatActivity;",
                        "onCreate", java.util.Collections.singletonList("Landroid/os/Bundle;"), "V")));

        // const/4 p1, 0x1 ; setRequestedOrientation(1)
        mib.addInstruction(new BuilderInstruction11n(org.jf.dexlib2.Opcode.CONST_4, 2, 1));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 2, 1, 2, 0, 0, 0,
                new ImmutableMethodReference("Landroid/app/Activity;",
                        "setRequestedOrientation", java.util.Collections.singletonList("I"), "V")));

        // g() -> p1 ; setContentView(p1)
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference(FJ, "g", java.util.Collections.emptyList(), "I")));
        mib.addInstruction(new BuilderInstruction11x(org.jf.dexlib2.Opcode.MOVE_RESULT, 2));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 2, 1, 2, 0, 0, 0,
                new ImmutableMethodReference("Landroidx/appcompat/app/AppCompatActivity;",
                        "setContentView", java.util.Collections.singletonList("I"), "V")));

        // getWindow().getDecorView() -> p1 ; iput-object p1, p0, FJ->d
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference("Landroid/app/Activity;",
                        "getWindow", java.util.Collections.emptyList(), "Landroid/view/Window;")));
        mib.addInstruction(new BuilderInstruction11x(org.jf.dexlib2.Opcode.MOVE_RESULT_OBJECT, 2));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 2, 0, 0, 0, 0,
                new ImmutableMethodReference("Landroid/view/Window;",
                        "getDecorView", java.util.Collections.emptyList(), "Landroid/view/View;")));
        mib.addInstruction(new BuilderInstruction11x(org.jf.dexlib2.Opcode.MOVE_RESULT_OBJECT, 2));
        mib.addInstruction(new BuilderInstruction22c(
                org.jf.dexlib2.Opcode.IPUT_OBJECT, 2, 1,
                new ImmutableFieldReference(FJ, "d", "Landroid/view/View;")));

        // getIntent() -> p1; if-eqz skip; f(intent)
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference("Landroid/app/Activity;",
                        "getIntent", java.util.Collections.emptyList(), "Landroid/content/Intent;")));
        mib.addInstruction(new BuilderInstruction11x(org.jf.dexlib2.Opcode.MOVE_RESULT_OBJECT, 2));
        Label l1 = mib.getLabel("l1");
        mib.addInstruction(new BuilderInstruction21t(org.jf.dexlib2.Opcode.IF_EQZ, 2, l1));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 2, 1, 2, 0, 0, 0,
                new ImmutableMethodReference(FJ, "f", java.util.Collections.singletonList("Landroid/content/Intent;"), "V")));
        mib.addLabel("l1");

        // i()
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference(FJ, "i", java.util.Collections.emptyList(), "V")));

        // l()Z; if-eqz skip; Lac/c.c().p(this)
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference(FJ, "l", java.util.Collections.emptyList(), "Z")));
        mib.addInstruction(new BuilderInstruction11x(org.jf.dexlib2.Opcode.MOVE_RESULT, 2));
        Label l2 = mib.getLabel("l2");
        mib.addInstruction(new BuilderInstruction21t(org.jf.dexlib2.Opcode.IF_EQZ, 2, l2));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
                new ImmutableMethodReference("Lac/c;", "c", java.util.Collections.emptyList(), "Lac/c;")));
        mib.addInstruction(new BuilderInstruction11x(org.jf.dexlib2.Opcode.MOVE_RESULT_OBJECT, 2));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 2, 2, 1, 0, 0, 0,
                new ImmutableMethodReference("Lac/c;", "p", java.util.Collections.singletonList("Ljava/lang/Object;"), "V")));
        mib.addLabel("l2");

        // initView(); initListener()
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference(FJ, "initView", java.util.Collections.emptyList(), "V")));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference(FJ, "initListener", java.util.Collections.emptyList(), "V")));

        // new Lg4/g; c(this)
        mib.addInstruction(new BuilderInstruction21c(
                org.jf.dexlib2.Opcode.NEW_INSTANCE, 2, new ImmutableTypeReference("Lg4/g;")));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_DIRECT, 1, 2, 0, 0, 0, 0,
                new ImmutableMethodReference("Lg4/g;", "<init>", java.util.Collections.emptyList(), "V")));
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 2, 2, 1, 0, 0, 0,
                new ImmutableMethodReference("Lg4/g;", "c", java.util.Collections.singletonList("Landroid/app/Activity;"), "V")));

        // initData(); return
        mib.addInstruction(new BuilderInstruction35c(
                org.jf.dexlib2.Opcode.INVOKE_VIRTUAL, 1, 1, 0, 0, 0, 0,
                new ImmutableMethodReference(FJ, "initData", java.util.Collections.emptyList(), "V")));
        mib.addInstruction(new BuilderInstruction10x(org.jf.dexlib2.Opcode.RETURN_VOID));

        ImmutableMethodImplementation impl = ImmutableMethodImplementation.of(mib.getMethodImplementation());
        return new ImmutableMethod(
                method.getDefiningClass(),
                method.getName(),
                method.getParameters(),
                method.getReturnType(),
                method.getAccessFlags(),
                method.getAnnotations(),
                method.getHiddenApiRestrictions(),
                impl
        );
    }

    private static Method returnTrue(Method method) {
        org.jf.dexlib2.iface.MethodImplementation origImpl = method.getImplementation();
        // registerCount 必须 >= ins_size（参数个数 + 非 static 的 this），否则 ART 校验失败
        int params = 0;
        for (Object ignored : method.getParameters()) params++;
        int insSize = params + (((method.getAccessFlags() & org.jf.dexlib2.AccessFlags.STATIC.getValue()) != 0) ? 0 : 1);
        int regCount = Math.max(insSize, origImpl != null ? origImpl.getRegisterCount() : 1);
        MethodImplementationBuilder mib = new MethodImplementationBuilder(regCount);
        mib.addInstruction(new BuilderInstruction11n(org.jf.dexlib2.Opcode.CONST_4, 0, 1));
        mib.addInstruction(new BuilderInstruction11x(org.jf.dexlib2.Opcode.RETURN, 0));
        ImmutableMethodImplementation impl = ImmutableMethodImplementation.of(mib.getMethodImplementation());
        return new ImmutableMethod(
                method.getDefiningClass(),
                method.getName(),
                method.getParameters(),
                method.getReturnType(),
                method.getAccessFlags(),
                method.getAnnotations(),
                method.getHiddenApiRestrictions(),
                impl
        );
    }
}