package cn.mhook.analyze;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import cn.mhook.npatch.AxmlPatch;
import cn.mhook.npatch.DerSignatureKey;
import cn.mhook.npatch.DexScanner;
import cn.mhook.npatch.ZipUtil;

/**
 * 网易易盾 NIS 专用脱修流程（与 360/通用引擎完全独立）。
 *
 * 为什么单独写：易盾的 dex 是「整页加密」而不是「函数抽取」，
 * 静态还原出来就是完整 dex（方法体都在）。通用引擎会把它当抽取壳，
 * 重建 native 生命周期方法（把真实方法替换成空实现），产物必然闪退。
 *
 * 本流程只做四件事：
 *   1) 定位真实 Application（壳入口→真实类）；
 *   2) 改写 AndroidManifest 的 android:name；
 *   3) 去壳重打包：剔除壳 so / 壳 assets / 壳 dex，写入真实 dex；
 *   4) V2/V3 重签。
 */
public final class NisRepack {

    public interface Progress {
        void log(String s);
    }

    private NisRepack() {
    }

    /** 壳特征（文件名小写后匹配）。 */
    private static boolean isShellEntry(String lower) {
        if (lower.endsWith(".dex")) return true;                       // 壳 stub dex 全部丢弃
        if (lower.startsWith("lib/")) {
            if (lower.contains("libnesec") || lower.contains("libunisec")
                    || lower.contains("libinnos") || lower.contains("libinnosecure")) {
                return true;
            }
        }
        if (lower.equals("assets/nedata.db")) return true;
        if (lower.startsWith("assets/libnesec") || lower.startsWith("assets/libunisec")) return true;
        if (lower.startsWith("meta-inf/") && (lower.endsWith(".sf") || lower.endsWith(".rsa")
                || lower.endsWith(".dsa") || lower.endsWith(".ec"))) {
            return true;                                                // 原签名残留
        }
        return false;
    }

    public static File process(Context ctx, File srcApk, File dexDir, File out, Progress prog)
            throws Exception {
        log(prog, "读取 AndroidManifest...");
        byte[] manifest;
        String pkg;
        try (ZipFile zf = new ZipFile(srcApk)) {
            ZipEntry e = zf.getEntry("AndroidManifest.xml");
            if (e == null) throw new Exception("APK 内没有 AndroidManifest.xml");
            manifest = readAll(zf.getInputStream(e));
        }
        pkg = readPackageName(manifest);
        String shellApp = AxmlPatch.findApplicationName(manifest);
        log(prog, "壳入口: " + shellApp + " / 包名: " + pkg);

        List<File> dexFiles = listDexes(dexDir);
        if (dexFiles.isEmpty()) throw new Exception("dex 目录为空");
        log(prog, "真实 dex: " + dexFiles.size() + " 个");

        String realApp = shellApp;
        if (shellApp != null && (DexScanner.isShellProxyName(shellApp)
                || shellApp.toLowerCase().contains("netease"))) {
            List<String[]> apps = DexScanner.findApplicationHierarchy(dexFiles);
            String picked = DexScanner.pickRealApplication(apps, shellApp, pkg);
            if (picked != null && !picked.isEmpty()) realApp = picked;
            log(prog, "真实 Application: " + realApp + "（壳: " + shellApp + "）");
        } else {
            log(prog, "Manifest 未指向壳入口，保持: " + realApp);
        }

        byte[] newManifest = manifest;
        if (realApp != null && shellApp != null && !realApp.equals(shellApp)) {
            newManifest = AxmlPatch.replaceString(manifest, shellApp, realApp);
            if (newManifest == null) throw new Exception("Manifest 改写失败");
            log(prog, "Manifest 已改写");
        }

        File staged = new File(ctx.getCacheDir(), "nis_unsigned_" + System.currentTimeMillis() + ".apk");
        int copied = 0, skipped = 0;
        log(prog, "去壳重打包...");
        ZipUtil.CountingOutputStream counting = new ZipUtil.CountingOutputStream(new FileOutputStream(staged));
        try (ZipOutputStream zout = new ZipOutputStream(counting); ZipFile src = new ZipFile(srcApk)) {
            for (java.util.Enumeration<? extends ZipEntry> en = src.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                String lower = name.toLowerCase();
                if (isShellEntry(lower)) {
                    skipped++;
                    continue;
                }
                if (name.equals("AndroidManifest.xml")) {
                    writeBytes(zout, name, newManifest, true, counting.count());
                    copied++;
                    continue;
                }
                if (e.isDirectory()) continue;
                byte[] data = readAll(src.getInputStream(e));
                boolean keepStored = (e.getMethod() == ZipEntry.STORED);
                writeBytes(zout, name, data, !keepStored, counting.count());
                copied++;
                if (copied % 1500 == 0) log(prog, "  复制条目 " + copied);
            }
            int idx = 0;
            for (File f : dexFiles) {
                String dn = idx == 0 ? "classes.dex" : "classes" + (idx + 1) + ".dex";
                byte[] data = readAll(new FileInputStream(f));
                writeBytes(zout, dn, data, true, counting.count());
                log(prog, "  加入真实 dex " + dn + " (" + (data.length / 1024 / 1024) + " MB)");
                idx++;
            }
        }
        log(prog, "重打包完成: " + staged.getName() + " (" + (staged.length() / 1024 / 1024) + " MB)"
                + "，保留 " + copied + " 项，剔除 " + skipped + " 项壳特征");

        // V2/V3 重签（mHook 证书）
        log(prog, "V2/V3 重签...");
        File cert = new File(ctx.getFilesDir(), "mhook_cert.der");
        File key = new File(ctx.getFilesDir(), "mhook_key.pk8");
        if (!cert.exists() || !key.exists()) {
            byte[] c = readAsset(ctx, "mhook_cert.der");
            byte[] k = readAsset(ctx, "mhook_key.pk8");
            if (c == null || k == null) throw new Exception("缺少 mHook 签名材料");
            writeFile(cert, c);
            writeFile(key, k);
        }
        bin.mt.apksign.V2V3SchemeSigner.sign(staged, new DerSignatureKey(cert, key), true, true);

        if (out.getParentFile() != null && !out.getParentFile().exists()) out.getParentFile().mkdirs();
        copyFile(staged, out);
        staged.delete();
        log(prog, "完成: " + out.getName() + " (" + (out.length() / 1024 / 1024) + " MB)");
        return out;
    }

    // ------------------------------------------------------------------

    private static List<File> listDexes(File dir) {
        List<File> out = new ArrayList<>();
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            String n = f.getName().toLowerCase();
            if (n.endsWith(".dex") && f.isFile()) out.add(f);
        }
        out.sort(Comparator.comparingInt(f -> dexIndex(f.getName())));
        return out;
    }

    /** classes.dex=0, classes2.dex=1 ... */
    private static int dexIndex(String name) {
        String n = name.toLowerCase();
        if (!n.startsWith("classes") || !n.endsWith(".dex")) return 9999;
        String mid = n.substring(7, n.length() - 4);
        if (mid.isEmpty()) return 0;
        try {
            return Integer.parseInt(mid) - 1;
        } catch (Throwable t) {
            return 9999;
        }
    }

    private static String readPackageName(byte[] manifest) {
        try {
            return cn.mhook.npatch.AxmlEncoder.getPackageName(manifest);
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeBytes(ZipOutputStream zout, String name, byte[] data, boolean deflate,
                                   long pos) throws Exception {
        ZipEntry ne = new ZipEntry(name);
        if (deflate) {
            ne.setMethod(ZipEntry.DEFLATED);
            zout.putNextEntry(ne);
            zout.write(data);
        } else {
            ne.setMethod(ZipEntry.STORED);
            ne.setSize(data.length);
            ne.setCompressedSize(data.length);
            CRC32 crc = new CRC32();
            crc.update(data);
            ne.setCrc(crc.getValue());
            // newEntry=true：.so 做 16384(16KB) 页对齐、resources.arsc 做 4 字节对齐。
            // 原包 extractNativeLibs=false 时，.so 不页对齐会直接安装失败（res=-2）。
            ZipUtil.alignStoreEntry(pos, ne, name, true);
            zout.putNextEntry(ne);
            zout.write(data);
        }
        zout.closeEntry();
    }

    private static byte[] readAsset(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            return readAll(in);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream i = in) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = i.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    private static void writeFile(File f, byte[] data) throws Exception {
        try (FileOutputStream fo = new FileOutputStream(f)) {
            fo.write(data);
        }
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from); FileOutputStream o = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) o.write(buf, 0, n);
        }
    }

    private static void log(Progress p, String s) {
        if (p != null) p.log(s);
    }
}
