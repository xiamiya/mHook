package cn.mhook.npatch;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * NPatch 签名强度检测输出去特征：把 NPatch / LSPatch 指纹（assets/npatch、top/nkbe/npatch 类、
 * libnpatch.so、metaloader、org.lsposed、LSPAppComponentFactoryStub、npatch 元数据 等）
 * 全局等长替换为随机名，并用全新自签证书重新签名，输出干净 APK。
 */
public class NpatchDeFingerprint {

    // 随机字母表：不含 a/c/e/h/l/m/n/o/p/r/t，确保替换结果不会再次命中目标词
    private static final char[] ALPHA = "bdfgijkqsuvwxyz".toCharArray();

    // 等长替换（保持分隔符位置）
    private static final String[] MARKERS = {
            "top/nkbe/npatch",
            "top.nkbe.npatch",
            "LSPAppComponentFactoryStub",
            "metaloader",
            "loader.bin",
            "config.json",
            "origin.apk",
            "NPatch",
            "npatch"
    };

    public static File process(Context ctx, File inApk, File outApk) throws Exception {
        return process(ctx, inApk, outApk, true);
    }

    /** @param deFingerprint false 时只做对齐+重签名，不做 NPatch 标记替换（供静态校验中和等无框架产物使用）。 */
    public static File process(Context ctx, File inApk, File outApk, boolean deFingerprint) throws Exception {
        // 生成等长随机替换，保持 dotted/slashed 包名一致
        String[] repl = new String[MARKERS.length];
        String slashedPkg = maskPkg("top/nkbe/npatch");
        String dottedPkg = slashedPkg.replace('/', '.');
        for (int i = 0; i < MARKERS.length; i++) {
            String m = MARKERS[i];
            switch (m) {
                case "top/nkbe/npatch":
                    repl[i] = slashedPkg;
                    break;
                case "top.nkbe.npatch":
                    repl[i] = dottedPkg;
                    break;
                default:
                    repl[i] = mask(m);
            }
        }
        if (!deFingerprint) {
            // 无框架产物：不替换任何标记，仅走对齐+重签名
            java.util.Arrays.fill(repl, null);
        }

        File repacked = new File(ctx.getCacheDir(), "defp_unsigned.apk");
        ClassLoader killerLoader = deFingerprint ? cn.mhook.npatch.StaticKiller.getLoader(ctx) : null;
        repack(inApk, repacked, repl, killerLoader);
        ClassLoader loader = NpatchEngine.getLoader(ctx);
        sign(repacked, outApk, loader);
        return outApk;
    }

    /** 生成 3/4/6 段随机包名（斜杠分隔），共 13 个字母。 */
    private static String maskPkg(String s) {
        Random r = new Random();
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '/' || c == '.') {
                sb.append(c);
            } else {
                sb.append(ALPHA[r.nextInt(ALPHA.length)]);
            }
        }
        return sb.toString();
    }

    private static String mask(String s) {
        Random r = new Random();
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '/' || c == '.' || c == '-' || c == '_' || c == ':') {
                sb.append(c);
            } else {
                sb.append(ALPHA[r.nextInt(ALPHA.length)]);
            }
        }
        return sb.toString();
    }

    private static void repack(File in, File out, String[] repl, ClassLoader killerLoader) throws Exception {
        try (ZipFile zin = new ZipFile(in);
             java.io.DataOutputStream outStream =
                     new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(out)))) {
            byte[] buf = new byte[65536];
            java.util.Enumeration<? extends ZipEntry> en = zin.entries();
            java.util.List<byte[]> cd = new java.util.ArrayList<>();
            long offset = 0;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                long localHeaderOffset = offset;
                String name = e.getName();
                String newName = name;
                for (int i = 0; i < MARKERS.length; i++) {
                    if (repl[i] == null) continue;
                    if (newName.contains(MARKERS[i])) {
                        newName = newName.replace(MARKERS[i], repl[i]);
                    }
                }
                byte[] data;
                boolean needReplace = false;
                for (String r : repl) if (r != null) { needReplace = true; break; }
                boolean streamIt = !needReplace;
                File streamed = null;
                long streamedCrc = 0, streamedSize = 0, streamedCompressed = 0;
                if (!streamIt) {
                    try (java.io.InputStream is = zin.getInputStream(e)) {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        int n;
                        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                        data = bos.toByteArray();
                    }
                    boolean dexMagic = data.length >= 4 && data[0] == 'd' && data[1] == 'e'
                            && data[2] == 'x' && data[3] == '\n';
                    boolean isNpatchDex = dexMagic
                            && containsBytes(data, "top/nkbe/npatch".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    if (isNpatchDex && killerLoader != null) {
                        // 含 NPatch 框架类的 dex（classes.dex 或 assets/.../loader.bin 等）：
                        // dexlib2 重命名标记并保持 string_ids 有序
                        data = renameDexViaKiller(killerLoader, data, repl);
                    } else if (!dexMagic) {
                        data = replaceAll(data, repl);
                    }
                    // App 自身的 dex 不替换（避免误改 npatch/LSP 子串），原样保留
                } else {
                    // 流式：无需标记替换的大条目（origin.apk 等），落到临时文件避免 OOM
                    boolean align4 = newName.equals("resources.arsc");
                    boolean alignLib = newName.startsWith("lib/") && newName.endsWith(".so");
                    boolean wantStored = align4 || alignLib || e.getMethod() == ZipEntry.STORED;
                    streamed = File.createTempFile("defp_stream_", ".tmp");
                    streamed.deleteOnExit();
                    java.util.zip.CRC32 crc32 = new java.util.zip.CRC32();
                    if (wantStored) {
                        try (java.io.InputStream is = zin.getInputStream(e);
                             java.io.FileOutputStream fos = new java.io.FileOutputStream(streamed)) {
                            int n;
                            while ((n = is.read(buf)) != -1) {
                                crc32.update(buf, 0, n);
                                streamedSize += n;
                                fos.write(buf, 0, n);
                            }
                        }
                        streamedCompressed = streamedSize;
                    } else {
                        try (java.io.InputStream is = zin.getInputStream(e);
                             java.util.zip.DeflaterOutputStream dos =
                                     new java.util.zip.DeflaterOutputStream(new java.io.FileOutputStream(streamed),
                                             new java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true))) {
                            int n;
                            while ((n = is.read(buf)) != -1) {
                                crc32.update(buf, 0, n);
                                streamedSize += n;
                                dos.write(buf, 0, n);
                            }
                        }
                        streamedCompressed = streamed.length();
                    }
                    streamedCrc = crc32.getValue();
                    data = null;
                }

                byte[] nameBytes = newName.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                boolean align4 = newName.equals("resources.arsc");
                boolean alignLib = newName.startsWith("lib/") && newName.endsWith(".so");
                int method;
                byte[] payload = null;
                long crcValue, sizeValue, compressedValue;
                if (streamed != null) {
                    method = (align4 || alignLib || e.getMethod() == ZipEntry.STORED) ? ZipEntry.STORED : ZipEntry.DEFLATED;
                    crcValue = streamedCrc;
                    sizeValue = streamedSize;
                    compressedValue = streamedCompressed;
                } else if (align4 || alignLib || e.getMethod() == ZipEntry.STORED) {
                    method = ZipEntry.STORED;
                    payload = data;
                    java.util.zip.CRC32 c = new java.util.zip.CRC32();
                    c.update(data);
                    crcValue = c.getValue();
                    sizeValue = data.length;
                    compressedValue = data.length;
                } else {
                    method = ZipEntry.DEFLATED;
                    java.util.zip.Deflater def = new java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true);
                    def.setInput(data);
                    def.finish();
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] tmp = new byte[8192];
                    while (!def.finished()) {
                        int l = def.deflate(tmp);
                        bos.write(tmp, 0, l);
                    }
                    def.end();
                    payload = bos.toByteArray();
                    java.util.zip.CRC32 c = new java.util.zip.CRC32();
                    c.update(data);
                    crcValue = c.getValue();
                    sizeValue = data.length;
                    compressedValue = payload.length;
                }

                // 对齐：resources.arsc -> 4 字节；lib/*.so(STORE) -> 4096 页对齐（targetSdk>=30 硬性要求）
                int extraLen = 0;
                int alignTo = align4 ? 4 : (alignLib ? 4096 : 0);
                if (alignTo > 0) {
                    extraLen = (int) ((alignTo - ((offset + 30 + nameBytes.length) % alignTo)) % alignTo);
                }

                // ---- local file header (little-endian) ----
                writeLEInt(outStream, 0x04034b50);
                writeLEShort(outStream, 20);          // version needed
                writeLEShort(outStream, 0);           // flags
                writeLEShort(outStream, method);
                writeLEShort(outStream, 0);           // mod time
                writeLEShort(outStream, 0x21);        // mod date
                writeLEInt(outStream, (int) crcValue);
                writeLEInt(outStream, (int) compressedValue);
                writeLEInt(outStream, (int) sizeValue);
                writeLEShort(outStream, nameBytes.length);
                writeLEShort(outStream, extraLen);
                outStream.write(nameBytes);
                for (int k = 0; k < extraLen; k++) outStream.writeByte(0);
                if (streamed != null) {
                    try (java.io.InputStream sis = new java.io.FileInputStream(streamed)) {
                        int n;
                        while ((n = sis.read(buf)) != -1) outStream.write(buf, 0, n);
                    }
                    streamed.delete();
                    streamed = null;
                } else {
                    outStream.write(payload);
                }
                offset += 30 + nameBytes.length + extraLen + compressedValue;

                // ---- central directory record（暂存，little-endian） ----
                ByteArrayOutputStream cb = new ByteArrayOutputStream();
                java.io.DataOutputStream c = new java.io.DataOutputStream(cb);
                writeLEInt(c, 0x02014b50);
                writeLEShort(c, 20);                  // version made by
                writeLEShort(c, 20);                  // version needed
                writeLEShort(c, 0);                   // flags
                writeLEShort(c, method);
                writeLEShort(c, 0);                   // time
                writeLEShort(c, 0x21);                // date
                writeLEInt(c, (int) crcValue);
                writeLEInt(c, (int) compressedValue);
                writeLEInt(c, (int) sizeValue);
                writeLEShort(c, nameBytes.length);
                writeLEShort(c, 0);                   // extra len
                writeLEShort(c, 0);                   // comment len
                writeLEShort(c, 0);                   // disk start
                writeLEShort(c, 0);                   // internal attrs
                writeLEInt(c, 0);                     // external attrs
                writeLEInt(c, (int) localHeaderOffset); // local header offset
                c.write(nameBytes);
                c.flush();
                cd.add(cb.toByteArray());
            }

            // ---- central directory ----
            long cdStart = offset;
            long cdSize = 0;
            for (byte[] rec : cd) {
                outStream.write(rec);
                cdSize += rec.length;
            }

            // ---- EOCD ----
            writeLEInt(outStream, 0x06054b50);
            writeLEShort(outStream, 0);
            writeLEShort(outStream, 0);
            writeLEShort(outStream, cd.size());
            writeLEShort(outStream, cd.size());
            writeLEInt(outStream, (int) cdSize);
            writeLEInt(outStream, (int) cdStart);
            writeLEShort(outStream, 0);
            outStream.flush();
        }
    }

    private static void writeLEInt(java.io.DataOutputStream out, int v) throws java.io.IOException {
        out.writeByte(v & 0xFF);
        out.writeByte((v >>> 8) & 0xFF);
        out.writeByte((v >>> 16) & 0xFF);
        out.writeByte((v >>> 24) & 0xFF);
    }

    private static void writeLEShort(java.io.DataOutputStream out, int v) throws java.io.IOException {
        out.writeByte(v & 0xFF);
        out.writeByte((v >>> 8) & 0xFF);
    }

    private static byte[] replaceAll(byte[] data, String[] repl) {
        byte[] d = data;
        for (int i = 0; i < MARKERS.length; i++) {
            if (repl[i] == null) continue;
            d = rep(d, MARKERS[i].getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    repl[i].getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return d;
    }

    private static boolean containsBytes(byte[] data, byte[] needle) {
        if (data == null || needle == null || data.length < needle.length) return false;
        for (int i = 0; i + needle.length <= data.length; i++) {
            boolean eq = true;
            for (int k = 0; k < needle.length; k++) {
                if (data[i + k] != needle[k]) { eq = false; break; }
            }
            if (eq) return true;
        }
        return false;
    }

    private static byte[] renameDexViaKiller(ClassLoader cl, byte[] dex, String[] repl) throws Exception {
        File tmp = File.createTempFile("dfp", ".dex");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
            fos.write(dex);
        }
        try {
            Class<?> cls = Class.forName("mt.killer.KillerEngine", true, cl);
            java.lang.reflect.Method m = cls.getMethod("renameDexMarkers",
                    String.class, String[].class, String[].class);
            m.invoke(null, tmp.getAbsolutePath(), MARKERS, repl);
            java.io.FileInputStream fis = new java.io.FileInputStream(tmp);
            try {
                byte[] out = new byte[fis.available()];
                fis.read(out);
                return out;
            } finally {
                fis.close();
            }
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            throw new Exception("dex rename failed: " + c, c);
        } finally {
            tmp.delete();
        }
    }

    private static byte[] rep(byte[] data, byte[] from, byte[] to) {
        if (from.length != to.length) throw new IllegalStateException("len mismatch");
        byte[] lspd = ".lspd".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        int i = 0;
        outer:
        while (i < data.length) {
            if (i + from.length <= data.length) {
                for (int k = 0; k < from.length; k++) {
                    if (data[i + k] != from[k]) {
                        out.write(data[i]);
                        i++;
                        continue outer;
                    }
                }
                // 保护 lspd/nativebridge（JNI 注册类名），避免破坏 native 库符号匹配
                boolean protectedLspd = i + from.length + lspd.length <= data.length;
                if (protectedLspd) {
                    for (int k = 0; k < lspd.length; k++) {
                        if (data[i + from.length + k] != lspd[k]) { protectedLspd = false; break; }
                    }
                }
                if (protectedLspd) {
                    out.write(data[i]);
                    i++;
                    continue outer;
                }
                out.write(to, 0, to.length);
                i += from.length;
            } else {
                out.write(data[i]);
                i++;
            }
        }
        return out.toByteArray();
    }

    /** 用全新 RSA 自签证书 + apksig 重新签名（v1+v2）。 */
    private static void sign(File in, File out, ClassLoader L) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();

        Class<?> x500 = Class.forName("org.bouncycastle.asn1.x500.X500Name", true, L);
        Object name = x500.getConstructor(String.class).newInstance("CN=mHook Signer, O=mHook");
        Class<?> spkiCls = Class.forName("org.bouncycastle.asn1.x509.SubjectPublicKeyInfo", true, L);
        Object pubKeyInfo = spkiCls.getMethod("getInstance", Object.class)
                .invoke(null, kp.getPublic().getEncoded());
        Class<?> builderCls = Class.forName("org.bouncycastle.cert.X509v3CertificateBuilder", true, L);
        Date notBefore = new Date(System.currentTimeMillis() - 86400L * 1000);
        Date notAfter = new Date(System.currentTimeMillis() + 3650L * 86400 * 1000);
        Object builder = builderCls.getConstructor(x500, BigInteger.class, Date.class, Date.class, x500, spkiCls)
                .newInstance(name, BigInteger.valueOf(System.currentTimeMillis()),
                        notBefore, notAfter, name, pubKeyInfo);
        Class<?> csbCls = Class.forName("org.bouncycastle.operator.jcajce.JcaContentSignerBuilder", true, L);
        Object csb = csbCls.getConstructor(String.class).newInstance("SHA256withRSA");
        Object signer = csbCls.getMethod("build", PrivateKey.class).invoke(csb, kp.getPrivate());
        Class<?> contentSigner = Class.forName("org.bouncycastle.operator.ContentSigner", true, L);
        Object holder = builderCls.getMethod("build", contentSigner).invoke(builder, signer);
        byte[] der = (byte[]) holder.getClass().getMethod("getEncoded").invoke(holder);

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));

        Class<?> scBuilderCls = Class.forName("com.android.apksig.ApkSigner$SignerConfig$Builder", true, L);
        Object scBuilder = scBuilderCls.getConstructor(String.class, PrivateKey.class, List.class)
                .newInstance("mHook", kp.getPrivate(), Collections.singletonList((X509Certificate) cert));
        Object signerConfig = scBuilderCls.getMethod("build").invoke(scBuilder);

        Class<?> apkBuilderCls = Class.forName("com.android.apksig.ApkSigner$Builder", true, L);
        Object apkBuilder = apkBuilderCls.getConstructor(List.class)
                .newInstance(Collections.singletonList(signerConfig));
        apkBuilder = apkBuilderCls.getMethod("setInputApk", File.class).invoke(apkBuilder, in);
        apkBuilder = apkBuilderCls.getMethod("setOutputApk", File.class).invoke(apkBuilder, out);
        Object apkSigner = apkBuilderCls.getMethod("build").invoke(apkBuilder);
        apkSigner.getClass().getMethod("sign").invoke(apkSigner);
    }

    /** 重算 dex header 的 SHA-1(offset12) 与 Adler32 checksum(offset8)，使与内容匹配。 */
    private static void fixDexHeader(byte[] dex) {
        try {
            if (dex == null || dex.length < 32) return;
            java.security.MessageDigest sha1 = java.security.MessageDigest.getInstance("SHA-1");
            sha1.update(dex, 32, dex.length - 32);
            byte[] sig = sha1.digest();
            System.arraycopy(sig, 0, dex, 12, 20);
            java.util.zip.Adler32 adler = new java.util.zip.Adler32();
            adler.update(dex, 12, dex.length - 12);
            int c = (int) adler.getValue();
            dex[8] = (byte) (c & 0xFF);
            dex[9] = (byte) ((c >>> 8) & 0xFF);
            dex[10] = (byte) ((c >>> 16) & 0xFF);
            dex[11] = (byte) ((c >>> 24) & 0xFF);
        } catch (Throwable ignored) {
        }
    }
}