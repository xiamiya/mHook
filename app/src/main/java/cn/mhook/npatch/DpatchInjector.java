package cn.mhook.npatch;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Base64;

import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.Field;
import org.jf.dexlib2.immutable.ImmutableClassDef;
import org.jf.dexlib2.immutable.ImmutableDexFile;
import org.jf.dexlib2.immutable.ImmutableField;
import org.jf.dexlib2.immutable.value.ImmutableStringEncodedValue;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * D方案 校验中和注入（移植自 Solab dpatch 方案）。
 * <p>
 * 机制：把目标 APK 的 <application android:appComponentFactory> 改为
 * com.pandora.core.AppFactory，注入 pandora_loader.dex（AppFactory 加载
 * libpandora.so 并 hook PackageManager 签名返回原包签名），并把原包签名
 * Base64 写入 AppFactory$DATA.signatureData。产物用 mHook 证书 V2/V3 重签，
 * 运行期应用内签名校验读取到的是原包签名 → 签名强度检测。
 * <p>
 * 仅支持 arm64-v8a（libpandora.so 为 arm64）。
 */
public class DpatchInjector {

    private static final String APP_FACTORY = "com.pandora.core.AppFactory";
    private static final String FACTORY_TYPE = "Lcom/pandora/core/AppFactory;";
    private static final String DATA_TYPE = "Lcom/pandora/core/AppFactory$DATA;";
    private static final String SIGNATURE_FIELD = "signatureData";
    private static final String PANDORA_DEX_ASSET = "dpatch/pandora_loader.dex";
    private static final String PANDORA_SO_ASSET = "dpatch/libpandora.so";
    private static final String BASE_APK_ENTRY = "assets/base.apk";
    private static final String PANDORA_SO_ENTRY = "assets/libpandora.so";
    private static final int ATTR_APP_COMPONENT_FACTORY = 0x01010399;

    public interface Progress {
        void log(String s);
    }

    /** @return 已签名输出 APK */
    public static File process(Context ctx, File source, File out, Progress prog) throws Exception {
        return process(ctx, source, out, prog, false);
    }

    public static File process(Context ctx, File source, File out, Progress prog, boolean dataReuse) throws Exception {
        File tmpDir = new File(ctx.getCacheDir(), "dpatch_" + System.currentTimeMillis());
        tmpDir.mkdirs();
        try {
            // 1. 检查是否已注入 / 冲突
            try (ZipFile zip = new ZipFile(source)) {
                for (var e = zip.entries(); e.hasMoreElements(); ) {
                    ZipEntry ze = e.nextElement();
                    String n = ze.getName();
                    if (!n.matches("classes\\d*\\.dex")) continue;
                    byte[] d = readAll(zip.getInputStream(ze));
                    if (contains(d, FACTORY_TYPE.getBytes("UTF-8"))) {
                        throw new Exception("目标 APK 已包含 " + APP_FACTORY + "（可能已注入）");
                    }
                }
            }

            // 2. 读原包签名
            if (prog != null) prog.log("读取原包签名...");
            byte[] signature = archiveSignature(ctx, source);
            if (signature == null) throw new Exception("无法读取原包签名证书");
            String sigBase64 = Base64.encodeToString(signature, Base64.NO_WRAP);
            if (prog != null) prog.log("原签名 SHA-256: " + sha256hex(signature));

            // 3. 改 manifest：appComponentFactory -> AppFactory
            if (prog != null) prog.log("修改 appComponentFactory -> " + APP_FACTORY);
            byte[] manifest;
            try (ZipFile zip = new ZipFile(source)) {
                ZipEntry e = zip.getEntry("AndroidManifest.xml");
                if (e == null) throw new Exception("no AndroidManifest.xml");
                manifest = readAll(zip.getInputStream(e));
            }
            byte[] newManifest = AxmlPatch.setAttributeById(manifest, "application",
                    "appComponentFactory", ATTR_APP_COMPONENT_FACTORY, 0x03, -1, APP_FACTORY);

            // 4. 注入 pandora_loader.dex（写签名到 AppFactory$DATA.signatureData）
            if (prog != null) prog.log("注入 pandora_loader.dex（写入原签名）...");
            byte[] loaderDex = readAsset(ctx, PANDORA_DEX_ASSET);
            if (loaderDex == null) throw new Exception("缺少 pandora_loader.dex");
            byte[] pandoraDex = writeSignatureToDex(loaderDex, sigBase64);

            // 5. 确定新 dex 槽位 + 收集 arm64 so 支持
            int maxIdx = 0;
            try (ZipFile zip = new ZipFile(source)) {
                for (var e = zip.entries(); e.hasMoreElements(); ) {
                    String n = e.nextElement().getName();
                    if (n.matches("classes\\d*\\.dex")) {
                        if (n.equals("classes.dex")) { if (maxIdx < 1) maxIdx = 1; }
                        else {
                            int idx = Integer.parseInt(n.substring(7, n.length() - 4));
                            if (idx > maxIdx) maxIdx = idx;
                        }
                    }
                }
            }
            String loaderName = (maxIdx == 0) ? "classes.dex" : "classes" + (maxIdx + 1) + ".dex";

            // 6. libpandora.so
            if (prog != null) prog.log("嵌入 libpandora.so (arm64) + base.apk...");
            byte[] pandoraSo = readAsset(ctx, PANDORA_SO_ASSET);
            if (pandoraSo == null) throw new Exception("缺少 libpandora.so");

            // 7. 重打包
            File staged = new File(tmpDir, "dpatch_stage.apk");
            try (ZipFile zip = new ZipFile(source);
                 ZipUtil.CountingOutputStream counting = new ZipUtil.CountingOutputStream(new FileOutputStream(staged));
                 ZipOutputStream zout = new ZipOutputStream(counting)) {
                byte[] buf = new byte[65536];
                for (var e = zip.entries(); e.hasMoreElements(); ) {
                    ZipEntry ze = e.nextElement();
                    String name = ze.getName();
                    String lower = name.toLowerCase();
                    if (lower.startsWith("meta-inf/")) {
                        if (lower.endsWith(".sf") || lower.endsWith(".rsa")
                                || lower.endsWith(".dsa") || lower.endsWith(".ec")
                                || lower.equals("meta-inf/manifest.mf")) {
                            continue;
                        }
                    }
                    byte[] data = null;
                    if ("AndroidManifest.xml".equals(name)) data = newManifest;
                    ZipEntry ne = new ZipEntry(name);
                    if (data != null) {
                        ne.setMethod(ZipEntry.STORED);
                        ne.setSize(data.length);
                        ne.setCompressedSize(data.length);
                        CRC32 crc = new CRC32();
                        crc.update(data);
                        ne.setCrc(crc.getValue());
                    } else if (ze.getMethod() == ZipEntry.STORED) {
                        ne.setMethod(ZipEntry.STORED);
                        ne.setSize(ze.getSize());
                        ne.setCompressedSize(ze.getCompressedSize());
                        ne.setCrc(ze.getCrc());
                    } else {
                        ne.setMethod(ZipEntry.DEFLATED);
                    }
                    ZipUtil.alignStoreEntry(counting.count(), ne, name);
                    zout.putNextEntry(ne);
                    if (data != null) {
                        zout.write(data);
                    } else {
                        InputStream in = zip.getInputStream(ze);
                        int n;
                        while ((n = in.read(buf)) != -1) zout.write(buf, 0, n);
                        in.close();
                    }
                    zout.closeEntry();
                }
                // 注入 pandora dex
                writeEntry(zout, loaderName, pandoraDex, true);
                // 嵌入 libpandora.so + base.apk（原包）
                writeEntry(zout, PANDORA_SO_ENTRY, pandoraSo, false);
                writeFileEntry(zout, BASE_APK_ENTRY, source);
            }

            // 8. V2/V3 重签（mHook 证书）
            if (prog != null) prog.log("V2/V3 重签...");
            File cert = new File(ctx.getFilesDir(), "mhook_cert.der");
            File key = new File(ctx.getFilesDir(), "mhook_key.pk8");
            if (!cert.exists() || !key.exists()) {
                byte[] c = readAsset(ctx, "mhook_cert.der");
                byte[] k = readAsset(ctx, "mhook_key.pk8");
                if (c != null) writeFile(cert, c);
                if (k != null) writeFile(key, k);
            }
            staged = MultiplexOptimizer.optimize(staged, tmpDir, BASE_APK_ENTRY, dataReuse);
            bin.mt.apksign.V2V3SchemeSigner.sign(staged, new DerSignatureKey(cert, key), true, true);
            // 确保输出目录存在（copyFile 不会自动建目录，缺了会 ENOENT）
            if (out.getParentFile() != null && !out.getParentFile().exists()) {
                out.getParentFile().mkdirs();
            }
            copyFile(staged, out);
            if (prog != null) prog.log("D方案 签名强度检测完成: " + out.getName() + " (" + (out.length() / 1024 / 1024) + " MB)");
            return out;
        } finally {
            try { deleteRec(tmpDir); } catch (Throwable ignored) { }
        }
    }

    /** 用 dexlib2 修改 pandora_loader.dex 里 AppFactory$DATA.signatureData 字段值。 */
    static byte[] writeSignatureToDex(byte[] dex, String signatureBase64) throws Exception {
        File tmpIn = File.createTempFile("pdx_", ".dex");
        File tmpOut = File.createTempFile("pdx_out_", ".dex");
        tmpIn.deleteOnExit();
        tmpOut.deleteOnExit();
        try {
            writeFile(tmpIn, dex);
            org.jf.dexlib2.iface.DexFile dexFile = org.jf.dexlib2.DexFileFactory.loadDexFile(tmpIn, Opcodes.getDefault());
            boolean found = false;
            List<ClassDef> classes = new ArrayList<>();
            for (ClassDef cd : dexFile.getClasses()) {
                if (DATA_TYPE.equals(cd.getType())) {
                    List<Field> fields = new ArrayList<>();
                    for (Field f : cd.getFields()) {
                        if (SIGNATURE_FIELD.equals(f.getName()) && "Ljava/lang/String;".equals(f.getType())) {
                            fields.add(new ImmutableField(f.getDefiningClass(), f.getName(), f.getType(),
                                    f.getAccessFlags(), new ImmutableStringEncodedValue(signatureBase64),
                                    f.getAnnotations(), f.getHiddenApiRestrictions()));
                            found = true;
                        } else {
                            fields.add(ImmutableField.of(f));
                        }
                    }
                    classes.add(new ImmutableClassDef(cd.getType(), cd.getAccessFlags(), cd.getSuperclass(),
                            cd.getInterfaces(), cd.getSourceFile(), cd.getAnnotations(), fields, cd.getMethods()));
                } else {
                    classes.add(ImmutableClassDef.of(cd));
                }
            }
            if (!found) throw new Exception("pandora_loader.dex 缺少 signatureData 字段");
            org.jf.dexlib2.iface.DexFile newDex = new ImmutableDexFile(Opcodes.getDefault(), classes);
            org.jf.dexlib2.writer.pool.DexPool pool = new org.jf.dexlib2.writer.pool.DexPool(Opcodes.getDefault());
            for (ClassDef cd : newDex.getClasses()) pool.internClass(cd);
            pool.writeTo(new org.jf.dexlib2.writer.io.FileDataStore(tmpOut));
            return readAllBytes(tmpOut);
        } finally {
            tmpIn.delete();
            tmpOut.delete();
        }
    }

    private static boolean contains(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static byte[] archiveSignature(Context ctx, File apk) throws Exception {
        try {
            PackageInfo info;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info = ctx.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(),
                        PackageManager.GET_SIGNING_CERTIFICATES);
                if (info != null && info.signingInfo != null
                        && info.signingInfo.getApkContentsSigners() != null
                        && info.signingInfo.getApkContentsSigners().length > 0) {
                    return info.signingInfo.getApkContentsSigners()[0].toByteArray();
                }
            } else {
                @SuppressWarnings("deprecation")
                PackageInfo info2 = ctx.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(),
                        PackageManager.GET_SIGNATURES);
                if (info2 != null && info2.signatures != null && info2.signatures.length > 0) {
                    return info2.signatures[0].toByteArray();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String sha256hex(byte[] b) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static byte[] readAllBytes(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static byte[] readAsset(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name);
             java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeFile(File f, byte[] data) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
        }
    }

    private static void writeEntry(ZipOutputStream zout, String name, byte[] data, boolean deflated) throws Exception {
        ZipEntry ne = new ZipEntry(name);
        if (deflated) {
            ne.setMethod(ZipEntry.DEFLATED);
        } else {
            ne.setMethod(ZipEntry.STORED);
            ne.setSize(data.length);
            ne.setCompressedSize(data.length);
            CRC32 crc = new CRC32();
            crc.update(data);
            ne.setCrc(crc.getValue());
        }
        zout.putNextEntry(ne);
        zout.write(data);
        zout.closeEntry();
    }

    private static void writeFileEntry(ZipOutputStream zout, String name, File file) throws Exception {
        ZipEntry ne = new ZipEntry(name);
        ne.setMethod(ZipEntry.STORED);
        ne.setSize(file.length());
        ne.setCompressedSize(file.length());
        CRC32 crc = new CRC32();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) crc.update(buf, 0, n);
        }
        ne.setCrc(crc.getValue());
        zout.putNextEntry(ne);
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) zout.write(buf, 0, n);
        }
        zout.closeEntry();
    }

    private static void deleteRec(File f) {
        if (f == null) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteRec(c);
        f.delete();
    }
}