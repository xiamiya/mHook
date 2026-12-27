package cn.mhook.npatch;

import android.content.Context;
import android.content.pm.PackageInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Fux 方案（360 过签）注入器 —— 复刻 Fux 1.7.10 的过签结构。
 *
 * 原理（来自 Fux 逆向）：
 *  - 原 APK 整体内嵌为 fux/source.apk；
 *  - 入口劫持：android:appComponentFactory = fux.AppEntry（加载 fux/core.dex）；
 *  - fux/runtime.bin 是加密容器（FUXBNDL），内含 core.dex / hook_core.dex / 三个 so / config.bin；
 *  - config.bin（FUXCFG01）里写入原包包名 + 原签名证书 DER，运行期在
 *    Binder（BinderProxy.transactNative）、Parcelable（PackageInfo.CREATOR）、
 *    Java（PackageInfo.<init> / hasSigningCertificate）三层伪造签名，
 *    并把"读自身 APK"重定向到内嵌 source.apk。
 *
 * 本类负责：生成 config.bin/runtime.bin、注入外壳 dex 与 so、改 manifest、重签名。
 */
public class FuxInjector {

    public interface Progress {
        void log(String s);
    }

    private static final String APP_ENTRY = "fux.AppEntry";
    /** 加强版入口：包裹 fux.AppEntry，补 checkSignatures 等未覆盖的查询面。 */
    private static final String TBSIG_ENTRY = "cn.mhook.tbsig.TbEntry";
    private static final String TBSIG_JSON = "assets/tbsig.json";
    private static final String HOST_ENTRY = "fux/source.apk";

    private static final String MAGIC = "FUXBNDL\u0000";    private static final String CFG_MAGIC = "FUXCFG01";
    private static final int INDEXLEN = 443;
    private static final String[] MEMBERS = {
            "config.bin", "core.dex", "hook_core.dex", "core.so", "hook_core.so", "apk_redirect.so"
    };

    private static final byte[] MASTER_KEY = hex("4d952ac77318eb61b03f860dd94257ac21f4689e357bc10aee548316a7cd3962");
    private static final byte[] CFG_KEY = hex("06a30146db3337694a2242b0300c414440ec31b2199fe602dd5b150bd448ad8d");

    public static File process(Context ctx, File source, File out, Progress prog, boolean dataReuse) throws Exception {
        return process(ctx, source, source, out, prog, dataReuse);
    }

    /**
     * @param source     要内嵌运行的应用包（可以是脱壳后的无壳包）
     * @param signSource 提供「原签名证书 / 版本号」的包（通常是被加固的原始 APK）
     */
    public static File process(Context ctx, File source, File signSource, File out, Progress prog,
                               boolean dataReuse) throws Exception {
        File tmpDir = new File(ctx.getCacheDir(), "fux_" + System.currentTimeMillis());
        tmpDir.mkdirs();
        try {
            if (prog != null) prog.log("读取目标 APK 信息...");
            byte[] manifest;
            String packageName;
            try (ZipFile zip = new ZipFile(source)) {
                ZipEntry e = zip.getEntry("AndroidManifest.xml");
                if (e == null) throw new Exception("no AndroidManifest.xml");
                manifest = readAll(zip.getInputStream(e));
            }
            packageName = AxmlEncoder.getPackageName(manifest);
            if (packageName == null || packageName.isEmpty()) throw new Exception("无法读取包名");

            PackageInfo pi = ctx.getPackageManager().getPackageArchiveInfo(signSource.getAbsolutePath(), 0);
            int versionCode = 1;
            if (pi != null) {
                try {
                    versionCode = (int) pi.getLongVersionCode();
                } catch (Throwable t) {
                    versionCode = pi.versionCode;
                }
            }

            if (prog != null) prog.log("包名: " + packageName + "  versionCode: " + versionCode);

            // 1. 原包签名证书
            List<byte[]> certs = ApkSignatures.collect(signSource);
            if (certs.isEmpty()) throw new Exception("读取不到原包签名证书（v1/v2/v3 均未找到）");
            // 原包用了哪些签名方案：重签完全跟随（v1 / v1+v2 / v1+v2+v3 / v2 / v2+v3 / v3）
            int schemes = ApkSignatures.schemes(signSource);
            boolean origV1 = (schemes & ApkSignatures.SCHEME_V1) != 0;
            boolean origV2 = (schemes & ApkSignatures.SCHEME_V2) != 0;
            boolean origV3 = (schemes & ApkSignatures.SCHEME_V3) != 0;
            boolean signV1 = origV1;
            boolean signV2 = origV2 || (!origV1 && !origV3);   // 未签名 / 只有 v1 的极端包用 v2 兜底
            boolean signV3 = origV3;
            if (!signV1 && !signV2 && !signV3) {
                signV2 = true;      // 原包完全没有签名：用 v2 兜底
            }
            if (prog != null) {
                prog.log("原包签名方案: " + (origV1 ? "v1 " : "") + (origV2 ? "v2 " : "")
                        + (origV3 ? "v3" : ""));
                prog.log("重签方案: " + (signV1 ? "v1 " : "") + (signV2 ? "v2 " : "")
                        + (signV3 ? "v3" : ""));
            }

            String derHex = hexUpper(certs.get(0));
            if (prog != null) prog.log("原签名证书: " + certs.get(0).length + " B / SHA-256 "
                    + sha256Hex(certs.get(0)));

            // 2. 生成 config.bin（含各组件 SHA-256，Fux 核心会按这些值校验）
            String origComponentFactory = AxmlEncoder.getAppComponentFactory(manifest);
            // app_component_name 决定 Fux 是否把「原工厂」委托起来。
            // 只有 AndroidX/Support 这类组件工厂适合委托；加固壳自己的工厂
            // （如 360 的 com.qihoo.util.qihooutil）一委托就会被壳接管并自检自杀，
            // 所以非 AndroidX 的一律置空。
            boolean delegateFactory = origComponentFactory != null
                    && (origComponentFactory.startsWith("androidx.")
                    || origComponentFactory.startsWith("android.support."));
            String componentName = delegateFactory ? origComponentFactory : "";
            if (prog != null) {
                prog.log("原 appComponentFactory: " + origComponentFactory
                        + (delegateFactory ? "（委托）" : "（不委托，置空）"));
            }
            String sourceSha = sha256File(source);
            String coreSha = sha256Asset(ctx, "fux/core.so");
            String hookSha = sha256Asset(ctx, "fux/hook_core.so");
            String redirectSha = sha256Asset(ctx, "fux/apk_redirect.so");
            String configJson = buildConfigJson(packageName, derHex, versionCode,
                    componentName, sourceSha, coreSha, hookSha, redirectSha);
            byte[] configBin = buildConfigBin(packageName, configJson);
            if (prog != null) prog.log("config.bin: " + configBin.length + " B");

            // 3. 打包 runtime.bin
            byte[] runtime = buildRuntime(ctx, configBin);
            if (prog != null) prog.log("runtime.bin: " + runtime.length + " B");

            // 4. 改 manifest：完整重编码（minSdk 31 + hasCode + appComponentFactory）。
            // 不保留任何模板：application 名保持原样，由入口工厂接管实例化。
            byte[] tbsigDex = readAsset(ctx, "tbsig/tbsig.dex");
            byte[] tbsigSo = readAsset(ctx, "tbsig/libtbsig.so");
            // 临时关闭加强模块：验证人卫（网易易盾）是否被多出来的 tbsig dex/so 条目触发崩溃。
            // 纯 Fux 只要能过签，加强模块对这类包不是必需品。
            boolean useTbSig = false && tbsigDex != null && tbsigDex.length > 0
                    && tbsigSo != null && tbsigSo.length > 0;
            String factory = useTbSig ? TBSIG_ENTRY : APP_ENTRY;
            byte[] newManifest = AxmlEncoder.inject(manifest, factory, 31);
            if (prog != null) prog.log("manifest: minSdk -> 31, appComponentFactory -> " + factory);

            // 5. 选 dex 槽位
            int maxIdx = 0;
            try (ZipFile zip = new ZipFile(source)) {
                for (var e = zip.entries(); e.hasMoreElements(); ) {
                    String n = e.nextElement().getName();
                    if (n.matches("classes\\d*\\.dex")) {
                        if (n.equals("classes.dex")) {
                            if (maxIdx < 1) maxIdx = 1;
                        } else {
                            int idx = Integer.parseInt(n.substring(7, n.length() - 4));
                            if (idx > maxIdx) maxIdx = idx;
                        }
                    }
                }
            }
            String entryDex = (maxIdx == 0) ? "classes.dex" : "classes" + (maxIdx + 1) + ".dex";
            byte[] appEntryDex = readAsset(ctx, "fux/appentry.dex");
            byte[] abiGuard = readAsset(ctx, "fux/libfux_abi_guard.so");
            if (appEntryDex == null) throw new Exception("缺少 fux/appentry.dex");

            // 6. 重打包
            if (prog != null) prog.log("重打包（内嵌 source.apk + runtime.bin + 外壳 dex）...");
            File staged = new File(tmpDir, "fux_stage.apk");
            try (ZipFile zip = new ZipFile(source);
                 FileOutputStream fos = new FileOutputStream(staged);
                 ZipUtil.CountingOutputStream counting = new ZipUtil.CountingOutputStream(fos);
                 ZipOutputStream zout = new ZipOutputStream(counting)) {
                byte[] buf = new byte[65536];
                for (var e = zip.entries(); e.hasMoreElements(); ) {
                    ZipEntry ze = e.nextElement();
                    String name = ze.getName();
                    String lower = name.toLowerCase();
                    if (lower.endsWith("libtoolchecker.so")
                            && !lower.startsWith("lib/arm64-v8a/")) {
                        continue;
                    }
                    if (lower.startsWith("meta-inf/")) {
                        if (lower.endsWith(".sf") || lower.endsWith(".rsa")
                                || lower.endsWith(".dsa") || lower.endsWith(".ec")
                                || lower.equals("meta-inf/manifest.mf")) {
                            continue;
                        }
                    }
                    byte[] data = null;
                    if ("AndroidManifest.xml".equals(name)) data = newManifest;
                    boolean forceStore = "resources.arsc".equalsIgnoreCase(name);
                    ZipEntry ne = new ZipEntry(name);
                    if (data != null || forceStore) {
                        byte[] content = data;
                        long size = data != null ? data.length : ze.getSize();
                        long crcVal;
                        if (data != null) {
                            CRC32 crc = new CRC32();
                            crc.update(data);
                            crcVal = crc.getValue();
                        } else {
                            crcVal = ze.getCrc();
                        }
                        ne.setMethod(ZipEntry.STORED);
                        ne.setSize(size);
                        ne.setCompressedSize(size);
                        ne.setCrc(crcVal);
                        ZipUtil.alignStoreEntry(counting.count(), ne, name);
                    } else if (ze.getMethod() == ZipEntry.STORED) {
                        ne.setMethod(ZipEntry.STORED);
                        ne.setSize(ze.getSize());
                        ne.setCompressedSize(ze.getCompressedSize());
                        ne.setCrc(ze.getCrc());
                        ZipUtil.alignStoreEntry(counting.count(), ne, name);
                    } else {
                        ne.setMethod(ZipEntry.DEFLATED);
                    }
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
                writeEntry(zout, entryDex, appEntryDex, true, counting.count());
                if (useTbSig) {
                    String sigDex = (maxIdx == 0) ? "classes2.dex" : "classes" + (maxIdx + 2) + ".dex";
                    writeEntry(zout, sigDex, tbsigDex, true, counting.count());
                    // extractNativeLibs=false 的应用要求 .so 必须 STORED + 对齐，不能压缩
                    writeEntry(zout, "lib/arm64-v8a/libtbsig.so", tbsigSo, false, counting.count());
                    if (prog != null) prog.log("过签加强版已启用: " + sigDex + " + libtbsig.so");
                }
                writeEntry(zout, "fux/runtime.bin", runtime, true, counting.count());
                writeFileEntry(zout, "fux/source.apk", source, counting.count());
                if (abiGuard != null) {
                    writeEntry(zout, "lib/arm64-v8a/libfux_abi_guard.so", abiGuard, false,
                            counting.count());
                }
            }

            // 7. 体积优化：原包数据复用（外层条目直接指向 fux/source.apk 内部数据段）
            //    Fux 模式恒定开启（无用户开关）；校验不过就回退，保证可用性优先。
            File toSign = staged;
            boolean canMultiplex = !signV1 && !signV2;
            if (!canMultiplex) {
                // v2 在别名复用后会失效（实测 v2 false / v3 true）；v1 需要重写整个 zip，
                // 复用也留不住。需要 v1/v2 就不做复用，宁可大一点也不能签出坏包。
                if (prog != null) prog.log("需要签 v1/v2，跳过数据复用优化");
            } else if (prog != null) {
                prog.log("数据复用优化...");
            }
            File optimized = canMultiplex
                    ? MultiplexOptimizer.optimize(staged, tmpDir, HOST_ENTRY, true) : staged;
            if (optimized != staged) {
                if (verifyMultiplexed(optimized, source)) {
                    toSign = optimized;
                    if (prog != null) prog.log("数据复用完成: "
                            + (staged.length() / 1024 / 1024) + " MB -> "
                            + (optimized.length() / 1024 / 1024) + " MB");
                } else if (prog != null) {
                    prog.log("数据复用校验未通过（内嵌包完整性/对齐），回退未优化包");
                }
            }

            // 8. 重签
            if (prog != null) {
                prog.log("重签（" + (signV1 ? "v1" : "") + (signV1 && (signV2 || signV3) ? "+" : "")
                        + (signV2 ? "v2" : "") + (signV2 && signV3 ? "+" : "")
                        + (signV3 ? "v3" : "") + "）...");
            }
            File cert = new File(ctx.getFilesDir(), "mhook_cert.der");
            File key = new File(ctx.getFilesDir(), "mhook_key.pk8");
            if (!cert.exists() || !key.exists()) {
                byte[] c = readAsset(ctx, "mhook_cert.der");
                byte[] k = readAsset(ctx, "mhook_key.pk8");
                if (c == null || k == null) throw new Exception("缺少 mHook 签名材料");
                writeFile(cert, c);
                writeFile(key, k);
            }
            if (signV1) {
                // v1 会重写 zip，必须在 v2/v3 之前；否则追加的签名块会让 v1 的偏移失效
                V1SchemeSigner.sign(toSign, cert, key);
            }
            if (signV2 || signV3) {
                bin.mt.apksign.V2V3SchemeSigner.sign(toSign, new DerSignatureKey(cert, key),
                        signV2, signV3);
            }
            if (out.getParentFile() != null && !out.getParentFile().exists()) out.getParentFile().mkdirs();
            copyFile(toSign, out);
            if (prog != null) prog.log("Fux 方案完成: " + out.getName()
                    + " (" + (out.length() / 1024 / 1024) + " MB)");
            return out;
        } finally {
            try { deleteRec(tmpDir); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------

    private static String buildConfigJson(String pkg, String derHex, int versionCode,
                                          String origComponentFactory, String sourceSha,
                                          String coreSha, String hookSha, String redirectSha) {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"hook_mode\":\"X\",\"io_redirect_backend\":\"X\",\"syscall_provider\":\"fux\",")
          .append("\"hook_core\":0,\"package_info_hook\":\"binder_proxy\",\"bypass_sign_type\":3,")
          .append("\"dynamic_mode\":false,\"fp\":false,\"ver\":38,")
          .append("\"app_component_name\":\"").append(origComponentFactory).append("\",");
        sb.append("\"sign\":[\"").append(derHex).append("\"],");
        sb.append("\"signing_profiles_schema_version\":1,");
        sb.append("\"signing_profiles\":[{")
          // 1.7.10 相对 1.7.5 的唯一功能变化：profile 上限 36 -> 37（Android 17）
          .append("\"min_api\":31,\"max_api\":37,\"scheme\":\"v3\",\"signature_scheme_version\":3,")
          .append("\"current_signatures\":[\"").append(derHex).append("\"],")
          .append("\"signing_certificate_history\":[\"").append(derHex).append("\"],")
          .append("\"legacy_signatures\":[\"").append(derHex).append("\"],")
          .append("\"past_signer_flags\":[]}]");
        sb.append(",\"build_nonce\":\"").append(hexLower(randomBytes(16))).append("\"");
        sb.append(",\"source_sha256\":\"").append(sourceSha).append("\"");
        sb.append(",\"core_so_sha256\":\"").append(coreSha).append("\"");
        sb.append(",\"hook_core_so_sha256\":\"").append(hookSha).append("\"");
        sb.append(",\"apk_redirect_so_sha256\":\"").append(redirectSha).append("\"");
        sb.append(",\"real_version_code\":").append(versionCode);
        sb.append('}');
        return sb.toString();
    }

    private static byte[] buildConfigBin(String pkg, String json) throws Exception {
        byte[] pkgBytes = pkg.getBytes("UTF-8");
        byte[] jsonBytes = json.getBytes("UTF-8");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write((pkgBytes.length >> 8) & 0xFF);
        bos.write(pkgBytes.length & 0xFF);
        bos.write(pkgBytes);
        bos.write(jsonBytes);
        byte[] plain = bos.toByteArray();
        byte[] nonce = randomBytes(16);
        byte[] body = ksStream(plain, 0, nonce, CFG_KEY, 4);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(CFG_MAGIC.getBytes("UTF-8"));
        out.write(nonce);
        out.write((body.length >> 24) & 0xFF);
        out.write((body.length >> 16) & 0xFF);
        out.write((body.length >> 8) & 0xFF);
        out.write(body.length & 0xFF);
        out.write(sha256(plain));
        out.write(body);
        return out.toByteArray();
    }

    private static byte[] buildRuntime(Context ctx, byte[] configBin) throws Exception {
        java.util.Map<String, byte[]> parts = new java.util.LinkedHashMap<>();
        parts.put("config.bin", configBin);
        for (int i = 1; i < MEMBERS.length; i++) {
            byte[] b = readAsset(ctx, "fux/" + MEMBERS[i]);
            if (b == null) throw new Exception("缺少资源 fux/" + MEMBERS[i]);
            parts.put(MEMBERS[i], b);
        }
        byte[] nonce = randomBytes(16);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        List<Object[]> recs = new ArrayList<>();
        for (String name : MEMBERS) {
            byte[] raw = parts.get(name);
            byte[] comp = deflate(raw);
            int off = data.size();
            data.write(ksStream(comp, INDEXLEN + off, nonce, MASTER_KEY, 8));
            recs.add(new Object[]{name, off, comp.length, raw.length, raw});
        }
        ByteArrayOutputStream idx = new ByteArrayOutputStream();
        for (Object[] r : recs) {
            String name = (String) r[0];
            byte[] nb = name.getBytes("UTF-8");
            idx.write((nb.length >> 8) & 0xFF);
            idx.write(nb.length & 0xFF);
            idx.write(nb);
            idx.write(1);
            writeBE64(idx, (Integer) r[1]);
            writeBE64(idx, (Integer) r[2]);
            writeBE64(idx, (Integer) r[3]);
            byte[] raw = (byte[]) r[4];
            CRC32 crc = new CRC32();
            crc.update(raw);
            writeBE32(idx, (int) crc.getValue());
            idx.write(sha256(raw));
        }
        byte[] idxPlain = idx.toByteArray();
        byte[] idxEnc = ksStream(idxPlain, 0, nonce, MASTER_KEY, 8);
        byte[] dataBytes = data.toByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MAGIC.getBytes("UTF-8"));
        writeBE32(out, 1);
        writeBE32(out, 0);
        out.write(nonce);
        writeBE32(out, MEMBERS.length);
        writeBE32(out, idxEnc.length);
        writeBE64(out, dataBytes.length);
        out.write(sha256(idxPlain));
        out.write(idxEnc);
        out.write(dataBytes);
        return out.toByteArray();
    }

    private static byte[] ksStream(byte[] data, int counter, byte[] nonce, byte[] key, int ctrBytes) throws Exception {
        byte[] out = new byte[data.length];
        int pos = counter;
        int end = counter + data.length;
        int i = 0;
        while (pos < end) {
            long blk = pos / 32;
            int rem = pos % 32;
            byte[] blkBytes = new byte[ctrBytes];
            for (int k = ctrBytes - 1; k >= 0; k--) {
                blkBytes[k] = (byte) (blk & 0xFF);
                blk >>= 8;
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(key);
            md.update(nonce);
            md.update(blkBytes);
            byte[] ks = md.digest();
            int n = Math.min(32 - rem, end - pos);
            for (int k = 0; k < n; k++) {
                out[i + k] = (byte) (data[i + k] ^ ks[rem + k]);
            }
            i += n;
            pos += n;
        }
        return out;
    }

    private static byte[] deflate(byte[] raw) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        d.setInput(raw);
        d.finish();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        while (!d.finished()) {
            int n = d.deflate(buf);
            bos.write(buf, 0, n);
        }
        d.end();
        return bos.toByteArray();
    }

    private static void writeEntry(ZipOutputStream zout, String name, byte[] data, boolean deflate,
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
            ZipUtil.alignStoreEntry(pos, ne, name, true);
            zout.putNextEntry(ne);
            zout.write(data);
        }
        zout.closeEntry();
    }

    private static void writeFileEntry(ZipOutputStream zout, String name, File file, long pos) throws Exception {
        ZipEntry ne = new ZipEntry(name);
        ne.setMethod(ZipEntry.STORED);
        ne.setSize(file.length());
        ne.setCompressedSize(file.length());
        CRC32 crc = new CRC32();
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) crc.update(buf, 0, n);
        }
        ne.setCrc(crc.getValue());
        ZipUtil.alignStoreEntry(pos, ne, name);
        zout.putNextEntry(ne);
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) zout.write(buf, 0, n);
        }
        zout.closeEntry();
    }

    // ---- utils ----

    private static byte[] readAsset(Context ctx, String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            return readAll(in);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static void writeFile(File f, byte[] data) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new java.io.FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    private static void deleteRec(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new java.security.SecureRandom().nextBytes(b);
        return b;
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static String sha256File(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        return hexLower(md.digest());
    }

    private static String sha256Asset(Context ctx, String name) throws Exception {
        byte[] data = readAsset(ctx, name);
        if (data == null) throw new Exception("缺少资源 " + name);
        return hexLower(sha256(data));
    }

    private static String sha256Stream(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        return hexLower(md.digest());
    }

    /**
     * 数据复用后的校验：内嵌原包必须逐字节不变（config 里写死了 source_sha256），
     * 且 STORED 条目保持对齐（resources.arsc 4 字节 / .so 4K 页）。
     * 校验不过就回退未优化包，宁可大一点也不能装不上。
     */
    private static boolean verifyMultiplexed(File apk, File source) {
        try (bin.zip.ZipFile z = new bin.zip.ZipFile(apk)) {
            bin.zip.ZipEntry host = z.getEntry(HOST_ENTRY);
            if (host == null) return false;
            String hostSha = sha256Stream(z.getInputStream(host));
            if (!hostSha.equals(sha256File(source))) return false;
            for (bin.zip.ZipEntry e : z.getEntries()) {
                if (e.getMethod() != bin.zip.ZipMaker.METHOD_STORED) continue;
                String n = e.getName();
                if ("resources.arsc".equals(n) && e.getDataOffset() % 4 != 0) return false;
                if (n.endsWith(".so") && e.getDataOffset() % 4096 != 0) return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] d = sha256(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String hexUpper(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02X", b));
        return sb.toString();
    }

    private static String hexLower(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static byte[] hex(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static void writeBE32(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeBE64(ByteArrayOutputStream out, long v) {
        for (int i = 7; i >= 0; i--) out.write((int) ((v >> (i * 8)) & 0xFF));
    }
}
