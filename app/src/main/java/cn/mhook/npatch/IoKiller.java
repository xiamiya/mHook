package cn.mhook.npatch;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

import dalvik.system.DexClassLoader;

/**
 * IO redirect killer (based on L-JINBIN/ApkSignatureKillerEx / MT Viakill).
 * Rewrites the target app's Application superclass to bin/mt/signature/KillerApplication9
 * (the byte-identical MT engine, hardcodes pkg+official cert), merges killer classes,
 * injects assets/origin9.apk (the original APK, STORED) + per-abi libSignatureKiller9.so.
 * At runtime: KillerApplication9 killPM spoofs PackageManager signature + libSignatureKiller9
 * xhook redirects reads of the app's own APK to files/origin9.apk (the original), defeating
 * native anti-tamper that reads the APK file.
 *
 * origin: use the user-provided original APK (signBypassApk) if present, else the pre-injection target.
 */
public class IoKiller {

    public interface Progress {
        void log(String s);
    }

    private static void p(Progress prog, String s) {
        if (prog != null) prog.log(s);
    }

    /** IO 重定向方案选项（对应 SR方案 的强度/方案选择）。 */
    public static class Options {
        public boolean creator = true;   // Creator 代理（伪造 PackageInfo/ApplicationInfo）
        public boolean io = true;        // 路径重定向（native hook 读原版 APK）
        public boolean ibinder = true;   // IBinder 代理（Parcel 级 PMS 拦截）
        public boolean reuse = true;     // 数据复用优化（ApkDataMultiplexing，体积去重）
    }

    private static final String KILLER_DEX = "killer-dex.jar";

    public static File patch(Context ctx, File targetApk, File originalApk, File outDir) throws Exception {
        return patch(ctx, targetApk, originalApk, outDir, new Options());
    }

    public static File patch(Context ctx, File targetApk, File originalApk, File outDir, Options opts) throws Exception {
        return patch(ctx, targetApk, originalApk, outDir, opts, false, "");
    }

    public static File patch(Context ctx, File targetApk, File originalApk, File outDir, Options opts,
                             boolean debuggable, String shareUserId) throws Exception {
        return patch(ctx, targetApk, originalApk, outDir, opts, debuggable, shareUserId, null);
    }

    public static File patch(Context ctx, File targetApk, File originalApk, File outDir, Options opts,
                             boolean debuggable, String shareUserId, Progress prog) throws Exception {
        p(prog, "  [1/6] 解压 killer-dex.jar 到工作区...");
        File dir = new File(ctx.getFilesDir(), "killer_dex");
        if (dir.exists()) {
            File[] olds = dir.listFiles();
            if (olds != null) for (File o : olds) o.delete();
        }
        if (!dir.exists()) dir.mkdirs();
        File dexJar = new File(dir, "killer-dex.jar");
        try (InputStream is = ctx.getAssets().open(KILLER_DEX);
             FileOutputStream fos = new FileOutputStream(dexJar)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        }
        dexJar.setWritable(false);
        dexJar.setReadable(true, false);
        File optDir = new File(ctx.getCacheDir(), "killer_opt");
        if (!optDir.exists()) optDir.mkdirs();
        ClassLoader cl = new DexClassLoader(dexJar.getPath(), optDir.getPath(), null, ctx.getClassLoader());

        p(prog, "  [2/6] 解析目标 APK 的 Application 类...");
        PackageInfo pi = ctx.getPackageManager().getPackageArchiveInfo(
                targetApk.getAbsolutePath(), PackageManager.GET_ACTIVITIES);
        String appClass = pi != null && pi.applicationInfo != null ? pi.applicationInfo.className : null;
        if (appClass == null) {
            throw new Exception("target APK has no declared Application, cannot inject");
        }

        // manifest 补丁：可调试 / shareUserId（改 application 与 manifest 元素属性）
        File patchTarget = targetApk;
        if (debuggable || (shareUserId != null && !shareUserId.isEmpty())) {
            p(prog, "  [3/6] 打 manifest 补丁（debuggable/shareUserId）...");
            File mt = new File(ctx.getCacheDir(), "io_manifest_" + System.currentTimeMillis() + ".apk");
            patchManifest(targetApk, mt, debuggable, shareUserId);
            patchTarget = mt;
        }

        File staging = new File(ctx.getCacheDir(), "io_stage");
        if (staging.exists()) {
            File[] olds = staging.listFiles();
            if (olds != null) for (File o : olds) o.delete();
        }
        staging.mkdirs();
        new File(staging, "lib").mkdirs();

        p(prog, "  [4/6] 提取原版签名 sig.bin + 注入资源...");
        File originApk = originalApk != null && originalApk.exists() ? originalApk : targetApk;
        // origin.apk 不放入 staging（避免 killer-dex 整读进内存 OOM），由 addAssets 流式嵌入
        byte[] sig = extractSig(ctx, originApk);
        if (sig == null || sig.length == 0) {
            throw new Exception("cannot extract original signature (provide original APK)");
        }
        try (FileOutputStream fos = new FileOutputStream(new File(staging, "sig.bin"))) {
            fos.write(sig);
        }
        // 原版 Application 类名（供 ApplicationInfo 伪装）
        try (FileOutputStream fos = new FileOutputStream(new File(staging, "app_class.txt"))) {
            fos.write(appClass.getBytes("UTF-8"));
        }
        // 方案开关：creator,io,ibinder
        StringBuilder cfg = new StringBuilder();
        if (opts.creator) cfg.append("creator,");
        if (opts.io) cfg.append("io,");
        if (opts.ibinder) cfg.append("ibinder,");
        try (FileOutputStream fos = new FileOutputStream(new File(staging, "config.txt"))) {
            fos.write(cfg.toString().getBytes("UTF-8"));
        }
        String[] abis = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"};
        for (String abi : abis) {
            File f = new File(staging, "lib/" + abi);
            f.mkdirs();
            try (InputStream is = ctx.getAssets().open("killer_libs/" + abi + ".so");
                 FileOutputStream fos = new FileOutputStream(new File(f, "libSignatureKiller9.so"))) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
            } catch (Throwable ignored) {
            }
        }
        File killerApp = new File(staging, "killer-app.dex");
        try (InputStream is = ctx.getAssets().open("killer-app.dex");
             FileOutputStream fos = new FileOutputStream(killerApp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        }

        if (!outDir.exists()) outDir.mkdirs();
        File unsigned = new File(outDir, "io_unsigned.apk");
        Class<?> cls = Class.forName("mt.killer.KillerEngine", true, cl);
        java.lang.reflect.Method m = cls.getMethod("injectKiller", String.class, String.class,
                String.class, String.class, String.class);
        int r;
        try {
            p(prog, "  [5/6] killer 注入（dex合并 + Application改写 + 内嵌 sig/libs）...");
        r = (Integer) m.invoke(null, patchTarget.getAbsolutePath(), unsigned.getAbsolutePath(),
                    appClass, killerApp.getAbsolutePath(), staging.getAbsolutePath());
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            StringBuilder sb = new StringBuilder(c.toString());
            throw new Exception(sb.toString(), c);
        }
        if (r <= 0) {
            throw new Exception("Application class not found: " + appClass);
        }

        // injectKiller 只嵌 sig.bin/libs；origin.apk/config/app_class 由 addAssets 流式嵌入
        File withAssets = new File(outDir, "io_assets_" + System.currentTimeMillis() + ".apk");
        p(prog, "  追加运行时资产 mhook_killer/{origin.apk,config.txt,app_class.txt}（origin 流式嵌入）...");
        addAssets(unsigned, withAssets, staging, originApk, opts.reuse);
        p(prog, "  资产嵌入完成: " + (withAssets.length()/1024/1024) + " MB");

        if (opts.reuse) {
            // 数据复用优化：删除与原包重复的数据段（体积去重），再 V2/V3 签名
            File optimized = new File(outDir, "io_opt_" + System.currentTimeMillis() + ".apk");
            p(prog, "  [6/6] 数据复用优化（体积去重，大包需等待）...");
        bin.zip.DataMultiplexing.optimize(withAssets, optimized, "assets/origin9.apk", false);
        p(prog, "  优化完成: " + (optimized.length()/1024/1024) + " MB（原 " + (withAssets.length()/1024/1024) + " MB）");
            File cert = new File(ctx.getFilesDir(), "mhook_cert.der");
            File key = new File(ctx.getFilesDir(), "mhook_key.pk8");
            if (!cert.exists() || !key.exists()) {
                byte[][] assets = {readAssetBytes(ctx, "mhook_cert.der"), readAssetBytes(ctx, "mhook_key.pk8")};
                File[] outs = {cert, key};
                for (int i = 0; i < assets.length; i++) {
                    if (assets[i] == null) continue;
                    try (FileOutputStream fos = new FileOutputStream(outs[i])) {
                        fos.write(assets[i]);
                    }
                }
            }
            p(prog, "  正在 V2/V3 签名（内置 mhook 证书）...");
        bin.mt.apksign.V2V3SchemeSigner.sign(optimized,
                    new DerSignatureKey(cert, key), true, true);
            unsigned.delete();
            withAssets.delete();
            return optimized;
        }

        File finalApk = new File(outDir, "io_killed_" + System.currentTimeMillis() + ".apk");
        NpatchDeFingerprint.process(ctx, withAssets, finalApk, false);
        p(prog, "  签名完成: " + (finalApk.length()/1024/1024) + " MB");
        unsigned.delete();
        withAssets.delete();
        return finalApk;
    }

    /** 注入资产的目录名（mHook 特征名，替代 mt_killer）。 */
    private static final String ASSET_DIR = "assets/mhook_killer";

    /** 追加 assets/kmod/{config.txt,app_class.txt} 到 APK，并把 mt_killer 旧目录重命名为 kmod。 */
    private static void addAssets(File in, File out, File staging, File originApk, boolean reuse) throws Exception {
        byte[] config = java.nio.file.Files.readAllBytes(new File(staging, "config.txt").toPath());
        byte[] appCls = java.nio.file.Files.readAllBytes(new File(staging, "app_class.txt").toPath());
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(in);
             java.util.zip.ZipOutputStream zout = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(out))) {
            byte[] buf = new byte[65536];
            for (var e = zip.entries(); e.hasMoreElements(); ) {
                java.util.zip.ZipEntry ze = e.nextElement();
                String name = ze.getName();
                // 剔除原包 META-INF 旧签名（V1 与新的 V2/V3 不一致会无法安装）
                if (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".RSA")
                        || name.endsWith(".DSA") || name.endsWith(".EC") || name.equals("META-INF/MANIFEST.MF"))) {
                    continue;
                }
                // mt_killer → mhook_killer 重命名
                if (name.startsWith("assets/mt_killer/")) {
                    name = ASSET_DIR + name.substring("assets/mt_killer".length());
                }
                java.util.zip.ZipEntry ne = new java.util.zip.ZipEntry(name);
                if (ze.getMethod() == java.util.zip.ZipEntry.STORED) {
                    ne.setMethod(java.util.zip.ZipEntry.STORED);
                    ne.setSize(ze.getSize());
                    ne.setCompressedSize(ze.getCompressedSize());
                    ne.setCrc(ze.getCrc());
                } else {
                    ne.setMethod(java.util.zip.ZipEntry.DEFLATED);
                }
                zout.putNextEntry(ne);
                try (java.io.InputStream is = zip.getInputStream(ze)) {
                    int n;
                    while ((n = is.read(buf)) != -1) zout.write(buf, 0, n);
                }
                zout.closeEntry();
            }
            // origin 流式嵌入（避免整读内存）：与 MT 一致放在根 assets/origin9.apk（KillerApplication9 硬编码读取此路径）
            // reuse=true 时必须以 STORED 嵌入（DataMultiplexing host 需要 STORED），且只嵌根路径这一份供复用
            String[] originNames = reuse
                    ? new String[]{"assets/origin9.apk"}
                    : new String[]{"assets/origin9.apk", ASSET_DIR + "/origin9.apk"};
            for (String originName : originNames) {
                java.util.zip.ZipEntry originEntry = new java.util.zip.ZipEntry(originName);
                if (reuse) {
                    originEntry.setMethod(java.util.zip.ZipEntry.STORED);
                    originEntry.setSize(originApk.length());
                    originEntry.setCompressedSize(originApk.length());
                    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                    try (java.io.InputStream is = new java.io.FileInputStream(originApk)) {
                        int n;
                        while ((n = is.read(buf)) != -1) crc.update(buf, 0, n);
                    }
                    originEntry.setCrc(crc.getValue());
                } else {
                    originEntry.setMethod(java.util.zip.ZipEntry.DEFLATED);
                }
                zout.putNextEntry(originEntry);
                try (java.io.InputStream is = new java.io.FileInputStream(originApk)) {
                    int n;
                    while ((n = is.read(buf)) != -1) zout.write(buf, 0, n);
                }
                zout.closeEntry();
            }
            byte[][] extras = {config, appCls};
            String[] names = {ASSET_DIR + "/config.txt", ASSET_DIR + "/app_class.txt"};
            for (int i = 0; i < extras.length; i++) {
                java.util.zip.ZipEntry ne = new java.util.zip.ZipEntry(names[i]);
                ne.setMethod(java.util.zip.ZipEntry.DEFLATED);
                zout.putNextEntry(ne);
                zout.write(extras[i]);
                zout.closeEntry();
            }
        }
    }

    private static byte[] extractSig(Context ctx, File apk) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageArchiveInfo(
                    apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            if (pi != null && pi.signatures != null && pi.signatures.length > 0) {
                return pi.signatures[0].toByteArray();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 给 APK 的 manifest 加 debuggable / shareUserId 属性。 */
    private static void patchManifest(File in, File out, boolean debuggable, String shareUserId) throws Exception {
        byte[] manifest = null;
        java.util.zip.ZipFile zip = new java.util.zip.ZipFile(in);
        try {
            java.util.zip.ZipEntry e = zip.getEntry("AndroidManifest.xml");
            if (e != null) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                try (InputStream is = zip.getInputStream(e)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                }
                manifest = bos.toByteArray();
            }
        } finally {
            zip.close();
        }
        if (manifest == null) throw new Exception("no AndroidManifest.xml");

        if (debuggable) {
            manifest = AxmlPatch.setAttribute(manifest, "application", "debuggable",
                    0x12 /* TYPE_INT_BOOLEAN */, 1, null);
        }
        if (shareUserId != null && !shareUserId.isEmpty()) {
            manifest = AxmlPatch.setAttribute(manifest, "manifest", "shareUserId",
                    0x03 /* TYPE_STRING */, 0, shareUserId);
        }

        // 重写 APK（替换 manifest，保留 STORED）
        try (java.util.zip.ZipFile zin = new java.util.zip.ZipFile(in);
             java.util.zip.ZipOutputStream zout = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(out))) {
            byte[] buf = new byte[65536];
            for (var e = zin.entries(); e.hasMoreElements(); ) {
                java.util.zip.ZipEntry ze = e.nextElement();
                String name = ze.getName();
                byte[] data = null;
                if ("AndroidManifest.xml".equals(name)) data = manifest;
                java.util.zip.ZipEntry ne = new java.util.zip.ZipEntry(name);
                if (data != null) {
                    ne.setMethod(java.util.zip.ZipEntry.STORED);
                    ne.setSize(data.length);
                    ne.setCompressedSize(data.length);
                    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                    crc.update(data);
                    ne.setCrc(crc.getValue());
                } else if (ze.getMethod() == java.util.zip.ZipEntry.STORED) {
                    ne.setMethod(java.util.zip.ZipEntry.STORED);
                    ne.setSize(ze.getSize());
                    ne.setCompressedSize(ze.getCompressedSize());
                    ne.setCrc(ze.getCrc());
                } else {
                    ne.setMethod(java.util.zip.ZipEntry.DEFLATED);
                }
                zout.putNextEntry(ne);
                if (data != null) {
                    zout.write(data);
                } else {
                    try (InputStream is = zin.getInputStream(ze)) {
                        int n;
                        while ((n = is.read(buf)) != -1) zout.write(buf, 0, n);
                    }
                }
                zout.closeEntry();
            }
        }
    }

    private static byte[] readAssetBytes(Context ctx, String name) {
        try (InputStream is = ctx.getAssets().open(name);
             java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream is = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        }
    }
}