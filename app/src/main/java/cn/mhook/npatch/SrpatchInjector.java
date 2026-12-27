package cn.mhook.npatch;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * SR方案 X 校验中和注入（移植自 KhunHtetzNaing/SRPatch-X，核心 libSRPatch.so 归原作者 LingXing）。
 * <p>
 * 机制：把目标 APK 的 &lt;application android:name&gt; 改为 com.srp.patch.Init（代理 Application），
 * 注入 patch_loader.dex（含 PMS 代理 / 路径重定向 / native 桥）+ assets/patch/lib/arm64-v8a/libSRPatch.so
 * + assets/patch/SRPatch_config.json（写入原包名/原签名/apkSize/强度等级）+ assets/base.apk（原包副本）。
 * 运行期 Init 读 config、加载 libSR方案 做 IO/stat/SVC 层 hook 与 PMS 代理，签名校验返回原包签名 → 签名强度检测。
 * <p>
 * 仅支持 arm64-v8a。
 */
public class SrpatchInjector {

    private static final String APP_NAME = "com.srp.patch.Init";
    private static final String INIT_TYPE = "Lcom/srp/patch/Init;";
    private static final String LOADER_DEX_ASSET = "srpatch/patch_loader.dex";
    private static final String LIB_SO_ASSET = "srpatch/libSRPatch.so";
    // 加固强度检测专用：加密库里的引擎资产（AES-256-GCM，密钥来自授权码）
    private static final String CONFIG_ENTRY = "assets/patch/SRPatch_config.json";
    private static final String LIB_ENTRY = "assets/patch/lib/arm64-v8a/libSRPatch.so";
    private static final String BASE_APK_ENTRY = "assets/base.apk";
    private static final int ATTR_NAME_RES_ID = 0x01010003;
    private static final int ATTR_APP_COMPONENT_FACTORY = 0x01010399;

    public interface Progress {
        void log(String s);
    }

    /** @return 已签名输出 APK */
    public static File process(Context ctx, File source, File out, int strength, Progress prog,
                               boolean pathRedirect, boolean ibinderProxy) throws Exception {
        return process(ctx, source, out, strength, prog, pathRedirect, ibinderProxy, null, null, false, false);
    }

    /** 签名强度检测场景：带「数据复用优化」开关。 */
    public static File process(Context ctx, File source, File out, int strength, Progress prog,
                               boolean pathRedirect, boolean ibinderProxy, boolean dataReuse) throws Exception {
        return process(ctx, source, out, strength, prog, pathRedirect, ibinderProxy, null, null, false, dataReuse);
    }

    /**
     * @param signatureSource     用于读取「要伪装的原签名」的 APK（脱修场景传原壳包；null 表示用 source 自身）
     * @param originalAppOverride 覆盖 config 里的 originalApplicationName（脱修场景传真实 Application 类名；null 表示从 manifest 读）
     */
    public static File process(Context ctx, File source, File out, int strength, Progress prog,
                               boolean pathRedirect, boolean ibinderProxy,
                               File signatureSource, String originalAppOverride) throws Exception {
        return process(ctx, source, out, strength, prog, pathRedirect, ibinderProxy, signatureSource, originalAppOverride, false, false);
    }

    /**
     * @param useVault true=从加密库 srpatch_vault/ 读取引擎资产（加固强度检测专用，需授权密钥）；
     *                 false=明文 srpatch/（签名强度检测，无需授权）
     */
    public static File process(Context ctx, File source, File out, int strength, Progress prog,
                               boolean pathRedirect, boolean ibinderProxy,
                               File signatureSource, String originalAppOverride, boolean useVault) throws Exception {
        return process(ctx, source, out, strength, prog, pathRedirect, ibinderProxy, signatureSource, originalAppOverride, useVault, false);
    }

    public static File process(Context ctx, File source, File out, int strength, Progress prog,
                               boolean pathRedirect, boolean ibinderProxy,
                               File signatureSource, String originalAppOverride, boolean useVault, boolean dataReuse) throws Exception {
        File baseApkSource = signatureSource != null ? signatureSource : source;
        File tmpDir = new File(ctx.getCacheDir(), "srpatch_" + System.currentTimeMillis());
        tmpDir.mkdirs();
        try {
            // 1. 检查冲突
            try (ZipFile zip = new ZipFile(source)) {
                for (var e = zip.entries(); e.hasMoreElements(); ) {
                    ZipEntry ze = e.nextElement();
                    String n = ze.getName();
                    if (!n.matches("classes\\d*\\.dex")) continue;
                    byte[] d = readAll(zip.getInputStream(ze));
                    if (contains(d, INIT_TYPE.getBytes("UTF-8"))) {
                        // 加固强度检测场景：输入是去壳中间包，含 Init 多为宿主/历史污染，不再硬失败
                        if (prog != null) prog.log("警告：输入已含 " + APP_NAME + "（" + n + "），继续注入");
                    }
                }
            }

            // 2. 读原包信息（签名 / 包名 / 原 Application 类名 / apkSize）
            if (prog != null) prog.log("读取原包信息...");
            byte[] signature = archiveSignature(ctx, baseApkSource);
            String sigHex = signature == null ? "" : toHex(signature);
            if (prog != null && signature != null) prog.log("原签名 SHA-256: " + sha256hex(signature));

            byte[] manifest;
            try (ZipFile zip = new ZipFile(source)) {
                ZipEntry e = zip.getEntry("AndroidManifest.xml");
                if (e == null) throw new Exception("no AndroidManifest.xml");
                manifest = readAll(zip.getInputStream(e));
            }
            String pkgName = AxmlPatch.findPackageName(manifest);
            String origApp = originalAppOverride != null ? originalAppOverride : AxmlPatch.findApplicationName(manifest);
            if (prog != null) prog.log("包名: " + pkgName + "  原 Application: " + origApp);

            // 3. 改 manifest application:name -> com.srp.patch.Init
            if (prog != null) prog.log("修改 application:name -> " + APP_NAME);
            byte[] newManifest = AxmlPatch.setAttributeById(manifest, "application",
                    "name", ATTR_NAME_RES_ID, 0x03, -1, APP_NAME);

            // 3.1 重置 appComponentFactory 为框架默认实现。
            // 原包常带 androidx 的 CoreComponentFactory（或加固/插件框架改写过的版本，例如字节穿山甲
            // Zeus 会把 instantiateApplication 里的 getApplicationContext 改写成
            // ZeusTransformUtils.wrapperContext(...)）。这些实现会在 Application attachBaseContext
            // 之前就去取 ApplicationContext，而此时 mBase 还是 null -> NullPointerException 启动即崩。
            // SRPatch 已用自己的 com.srp.patch.Init 代理 Application，这里恢复为 Android 默认工厂。
            try {
                if (prog != null) prog.log("重置 appComponentFactory -> android.app.AppComponentFactory");
                newManifest = AxmlPatch.setAttributeById(newManifest, "application",
                        "appComponentFactory", ATTR_APP_COMPONENT_FACTORY, 0x03, -1,
                        "android.app.AppComponentFactory");
            } catch (Throwable t) {
                if (prog != null) prog.log("重置 appComponentFactory 失败（忽略）：" + t);
            }

            // 4. 写 config.json
            String proxy = ibinderProxy ? "IBINDER_PROXY" : "CREATOR_PROXY";
            String json = "{"
                    + "\"packageName\":" + q(pkgName == null ? "" : pkgName) + ","
                    + "\"signature\":" + q(sigHex) + ","
                    + "\"apkSize\":" + baseApkSource.length() + ","
                    + "\"signatureStrength\":" + strength + ","
                    + "\"originalApplicationName\":" + (origApp == null ? "null" : q(origApp)) + ","
                    + "\"pmsProxyMethod\":" + q(proxy) + ","
                    + "\"pathRedirectionEnabled\":" + pathRedirect
                    + "}";
            if (prog != null) prog.log("写入 config（原包 / 原签名 / apkSize / 强度等级）");

            // 5. 读资产
            byte[] loaderDex = readAsset(ctx, LOADER_DEX_ASSET);
            byte[] libSo = readAsset(ctx, LIB_SO_ASSET);
            if (useVault && (loaderDex == null || libSo == null)) {
                // 未授权 / 解密失败：不报错、不提示，照常产出一份「结构完整但引擎无效」的产物
                // （能装能起，但签名强度检测不生效）——让破解者以为破解成功。
                if (loaderDex == null) loaderDex = readAsset(ctx, LOADER_DEX_ASSET);
                if (libSo == null) libSo = new byte[4096];   // 无效 so → 加载失败 → 补丁整体不生效
            }
            if (loaderDex == null) loaderDex = new byte[0];
            if (libSo == null) throw new Exception("缺少 libSRPatch.so");

            // 6. 确定 dex 槽位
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

            // 7. 重打包
            if (prog != null) prog.log("重打包（注入 dex/so/config/base.apk）...");
            File staged = new File(tmpDir, "srpatch_stage.apk");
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
                writeEntry(zout, loaderName, loaderDex, true);
                writeEntry(zout, CONFIG_ENTRY, json.getBytes("UTF-8"), true);
                writeEntry(zout, LIB_ENTRY, libSo, false);
                writeFileEntry(zout, BASE_APK_ENTRY, baseApkSource);
            }

            // 8. V2/V3 重签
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
            if (out.getParentFile() != null && !out.getParentFile().exists()) {
                out.getParentFile().mkdirs();
            }
            copyFile(staged, out);
            if (prog != null) prog.log("SR方案 签名强度检测完成: " + out.getName() + " (" + (out.length() / 1024 / 1024) + " MB)");
            return out;
        } finally {
            try { deleteRec(tmpDir); } catch (Throwable ignored) { }
        }
    }

    private static String q(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else sb.append(c);
        }
        return sb.append('"').toString();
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

    private static byte[] archiveSignature(Context ctx, File apk) {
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

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String sha256hex(byte[] b) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(b));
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