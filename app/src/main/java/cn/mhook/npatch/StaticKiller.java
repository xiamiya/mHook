package cn.mhook.npatch;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

import dalvik.system.DexClassLoader;

/**
 * 静态校验中和（dexlib2 静态 killer，无运行时框架）。
 *
 * 流程：把内置 killer-dex.jar（含 dexlib2 + KillerEngine）解压到 filesDir，
 * 用 DexClassLoader 加载后反射调用 KillerEngine.patchApk() 中和目标 dex 里的
 * 签名校验方法（返回 true），再用 NpatchDeFingerprint 做资源/so 对齐 + apksig 重签名。
 *
 * mode: 0=基础(PM.getPackageInfo + PackageInfo.signatures/signingInfo)
 *       1=高级(+ Signature.hashCode/toCharsString/toByteArray/equals + SigningInfo.*)
 */
public class StaticKiller {

    private static final String ASSET = "killer-dex.jar";

    /** 获取内置 killer-dex.jar（含 dexlib2 + KillerEngine）的 ClassLoader。 */
    public static ClassLoader getLoader(Context ctx) throws Exception {
        File dir = new File(ctx.getFilesDir(), "killer_dex");
        if (dir.exists()) {
            File[] olds = dir.listFiles();
            if (olds != null) for (File o : olds) o.delete();
        }
        if (!dir.exists()) dir.mkdirs();
        File dexJar = new File(dir, "killer-dex.jar");
        try (InputStream is = ctx.getAssets().open(ASSET);
             FileOutputStream fos = new FileOutputStream(dexJar)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        }
        dexJar.setWritable(false);
        dexJar.setReadable(true, false);
        File optDir = new File(ctx.getCacheDir(), "killer_opt");
        if (!optDir.exists()) optDir.mkdirs();
        return new DexClassLoader(dexJar.getPath(), optDir.getPath(), null, ctx.getClassLoader());
    }

    public static File patch(Context ctx, File targetApk, int mode, File outDir) throws Exception {
        File dir = new File(ctx.getFilesDir(), "killer_dex");
        if (dir.exists()) {
            File[] olds = dir.listFiles();
            if (olds != null) {
                for (File o : olds) o.delete();
            }
        }
        if (!dir.exists()) dir.mkdirs();
        File dexJar = new File(dir, "killer-dex.jar");
        try (InputStream is = ctx.getAssets().open(ASSET);
             FileOutputStream fos = new FileOutputStream(dexJar)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) fos.write(buf, 0, n);
        }
        if (dexJar.exists()) {
            dexJar.setWritable(false);
            dexJar.setReadable(true, false);
        }
        File optDir = new File(ctx.getCacheDir(), "killer_opt");
        if (!optDir.exists()) optDir.mkdirs();
        ClassLoader cl = new DexClassLoader(dexJar.getPath(), optDir.getPath(), null, ctx.getClassLoader());

        if (!outDir.exists()) outDir.mkdirs();
        File unsigned = new File(outDir, "static_unsigned.apk");
        Class<?> cls = Class.forName("mt.killer.KillerEngine", true, cl);
        java.lang.reflect.Method patchApk = cls.getMethod("patchApk", String.class, String.class, int.class);
        int count;
        try {
            count = (Integer) patchApk.invoke(null, targetApk.getAbsolutePath(), unsigned.getAbsolutePath(), mode);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            StringBuilder sb = new StringBuilder(c.toString());
            throw new Exception(sb.toString(), c);
        }
        if (count <= 0) {
            throw new Exception("未检测到可中和的签名校验方法");
        }

        // 资源/so 对齐 + 全新签名重签名（无 NPatch 框架产物，不替换标记）
        File finalApk = new File(outDir, "static_killed_" + System.currentTimeMillis() + ".apk");
        NpatchDeFingerprint.process(ctx, unsigned, finalApk, false);
        return finalApk;
    }

    /** 静态校验中和 + 反自毁补丁：中和 PM/Signature 校验 + 硬编码指纹校验（SignCheck/isGenuine 类）。 */
    public static File patchEnhanced(Context ctx, File targetApk, int mode, File outDir) throws Exception {
        File base = patch(ctx, targetApk, mode, outDir);
        // 反自毁：把 dex 里签名/完整性校验 boolean 方法改 return true
        File anti = new File(outDir, "static_anti_" + System.currentTimeMillis() + ".apk");
        int n = AntiTamperPatch.patchApkDexes(base, anti);
        File finalApk = new File(outDir, "static_killed_" + System.currentTimeMillis() + ".apk");
        NpatchDeFingerprint.process(ctx, anti, finalApk, false);
        anti.delete();
        base.delete();
        return finalApk;
    }
}