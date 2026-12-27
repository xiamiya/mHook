package cn.mhook.npatch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * v1（JAR）签名：生成 META-INF/MANIFEST.MF + CERT.SF + CERT.RSA。
 *
 * <p>为什么自己写：仓库里的 {@code bin.mt.apksign} 只有 v2/v3，没有 v1。
 * 而很多原包是 v1 或 v1+v2+v3，重签若漏掉 v1，包在低版本/某些校验面上就不一致。
 *
 * <p>只做 Java 标准库能覆盖的部分：SHA-256 摘要 + RSA/EC 签名 + 手写最小 PKCS#7。
 * Android 与 JVM 都能跑，不依赖 BouncyCastle。
 */
public final class V1SchemeSigner {

    private static final String MF = "META-INF/MANIFEST.MF";
    private static final String SF = "META-INF/CERT.SF";
    private static final String RSA = "META-INF/CERT.RSA";

    private V1SchemeSigner() {
    }

    /**
     * 对已打包好的 APK 做 v1 签名（会重写 zip，保留 STORED 条目的对齐）。
     *
     * @param apk 就地签名（先写临时文件再替换）
     */
    public static void sign(File apk, File certDer, File keyPk8) throws Exception {
        X509Certificate cert;
        try (InputStream in = new FileInputStream(certDer)) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(in);
        }
        PrivateKey key = loadPrivateKey(keyPk8);

        Map<String, String> digests = new LinkedHashMap<>();   // 条目名 -> SHA-256(base64)
        Map<String, Long> sizes = new LinkedHashMap<>();
        Map<String, Long> crcs = new LinkedHashMap<>();
        Map<String, Boolean> stored = new LinkedHashMap<>();

        try (ZipFile zip = new ZipFile(apk)) {
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry ze = e.nextElement();
                String name = ze.getName();
                if (ze.isDirectory()) {
                    continue;
                }
                if (isSignatureFile(name)) {
                    continue;
                }
                byte[] data = readAll(zip.getInputStream(ze));
                digests.put(name, base64(sha256(data)));
                sizes.put(name, (long) data.length);
                CRC32 crc = new CRC32();
                crc.update(data);
                crcs.put(name, crc.getValue());
                stored.put(name, ze.getMethod() == ZipEntry.STORED);
            }
        }

        byte[] manifest = buildManifest(digests);
        byte[] sf = buildSignatureFile(manifest, digests);
        byte[] pkcs7 = buildPkcs7(sf, cert, key);

        File tmp = new File(apk.getParentFile(), apk.getName() + ".v1tmp");
        try (ZipFile zip = new ZipFile(apk);
             FileOutputStream fos = new FileOutputStream(tmp);
             ZipUtil.CountingOutputStream counting = new ZipUtil.CountingOutputStream(fos);
             ZipOutputStream zout = new ZipOutputStream(counting)) {
            byte[] buf = new byte[65536];
            // 签名三件套必须写在最前面：Android 的 JAR 校验有流式语义，
            // 先读到 MANIFEST/SF 才能覆盖后面的条目，否则会报「entry not signed」。
            putBytes(zout, MF, manifest);
            putBytes(zout, SF, sf);
            putBytes(zout, RSA, pkcs7);
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry ze = e.nextElement();
                String name = ze.getName();
                if (isSignatureFile(name)) {
                    continue;
                }
                ZipEntry ne = new ZipEntry(name);
                if (ze.getMethod() == ZipEntry.STORED) {
                    ne.setMethod(ZipEntry.STORED);
                    long size = sizes.containsKey(name) ? sizes.get(name) : ze.getSize();
                    long crc = crcs.containsKey(name) ? crcs.get(name) : ze.getCrc();
                    ne.setSize(size);
                    ne.setCompressedSize(size);
                    ne.setCrc(crc);
                    ZipUtil.alignStoreEntry(counting.count(), ne, name, true);
                } else {
                    ne.setMethod(ZipEntry.DEFLATED);
                }
                zout.putNextEntry(ne);
                if (ze.isDirectory()) {
                    zout.closeEntry();
                    continue;
                }
                InputStream in = zip.getInputStream(ze);
                int n;
                while ((n = in.read(buf)) != -1) {
                    zout.write(buf, 0, n);
                }
                in.close();
                zout.closeEntry();
            }
        }

        if (!tmp.renameTo(apk)) {
            copy(tmp, apk);
            tmp.delete();
        }
    }

    /** 读 PKCS#8 私钥，RSA/EC 都试一遍（按文件内容判断，不猜算法）。 */
    private static PrivateKey loadPrivateKey(File keyFile) throws Exception {
        byte[] der = readAll(new FileInputStream(keyFile));
        java.security.spec.PKCS8EncodedKeySpec spec =
                new java.security.spec.PKCS8EncodedKeySpec(der);
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(spec);
        } catch (Throwable ignored) {
        }
        return KeyFactory.getInstance("EC").generatePrivate(spec);
    }

    // ------------------------------------------------------------------ manifest

    private static byte[] buildManifest(Map<String, String> digests) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("Manifest-Version: 1.0\r\n");
        sb.append("Created-By: 1.0 (mHook)\r\n");
        sb.append("\r\n");
        for (Map.Entry<String, String> e : digests.entrySet()) {
            sb.append("Name: ").append(e.getKey()).append("\r\n");
            sb.append(wrap("SHA-256-Digest: " + e.getValue())).append("\r\n\r\n");
        }
        return sb.toString().getBytes("UTF-8");
    }

    private static byte[] buildSignatureFile(byte[] manifest, Map<String, String> digests)
            throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("Signature-Version: 1.0\r\n");
        sb.append("Created-By: 1.0 (mHook)\r\n");
        sb.append(wrap("SHA-256-Digest-Manifest: " + base64(sha256(manifest))))
                .append("\r\n\r\n");

        // 每个条目的段摘要（按名取段，重新拼该段做 sha256）
        for (String name : digests.keySet()) {
            StringBuilder sec = new StringBuilder();
            sec.append("Name: ").append(name).append("\r\n");
            sec.append(wrap("SHA-256-Digest: " + digests.get(name))).append("\r\n");
            sec.append("\r\n");
            sb.append("Name: ").append(name).append("\r\n");
            sb.append(wrap("SHA-256-Digest: " + base64(sha256(sec.toString().getBytes("UTF-8")))))
                    .append("\r\n\r\n");
        }
        return sb.toString().getBytes("UTF-8");
    }

    /** JAR 规范：单行不超过 72 字节，续行以「空格」开头。 */
    private static String wrap(String line) throws Exception {
        byte[] b = line.getBytes("UTF-8");
        if (b.length <= 70) {
            return line;
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        int limit = 70;
        while (i < b.length) {
            int n = Math.min(limit, b.length - i);
            out.append(new String(b, i, n, "UTF-8"));
            i += n;
            limit = 69;      // 续行前面要加一个空格
            if (i < b.length) {
                out.append("\r\n ");
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------------ PKCS#7

    /**
     * 最小可用的 PKCS#7 SignedData（无证书链、带 contentType + messageDigest 两个签名属性）。
     * Android 的 JarVerifier 和 apksigner 都认这个结构。
     */
    private static byte[] buildPkcs7(byte[] content, X509Certificate cert, PrivateKey key)
            throws Exception {
        String sigAlg = "EC".equalsIgnoreCase(key.getAlgorithm()) ? "SHA256withECDSA" : "SHA256withRSA";
        Signature signer = Signature.getInstance(sigAlg);
        signer.initSign(key);

        byte[] digest = sha256(content);

        // authenticatedAttributes：[0] IMPLICIT SET OF Attribute。
        // 注意 DER SET 要按编码字节序排序；签名是对「带 0x31 头的完整 SET」做的，
        // 写到 SignerInfo 里时把 0x31 换成 0xA0（IMPLICIT 只换标签，不套一层）。
        byte[] attr1 = derSequence(concat(oid("1.2.840.113549.1.9.3"),
                derSet(oid("1.2.840.113549.1.7.1"))));
        byte[] attr2 = derSequence(concat(oid("1.2.840.113549.1.9.4"),
                derSet(derOctet(digest))));
        byte[] attrsContent = compareUnsigned(attr1, attr2) <= 0
                ? concat(attr1, attr2) : concat(attr2, attr1);
        byte[] attrsSet = tlv(0x31, attrsContent);
        signer.update(attrsSet);
        byte[] signedAttrsSignature = signer.sign();

        byte[] issuerAndSerial = derSequence(concat(
                cert.getIssuerX500Principal().getEncoded(),
                derInteger(cert.getSerialNumber().toByteArray())
        ));

        byte[] signerInfo = derSequence(concat(
                derInteger(new byte[]{1}),
                issuerAndSerial,
                derSequence(oid("2.16.840.1.101.3.4.2.1")),                       // sha256
                tlv(0xA0, attrsContent),                                          // [0] IMPLICIT
                derSequence("EC".equalsIgnoreCase(key.getAlgorithm())
                        ? oid("1.2.840.10045.4.3.2") : oid("1.2.840.113549.1.1.1")),
                derOctet(signedAttrsSignature)
        ));

        byte[] signedData = derSequence(concat(
                derInteger(new byte[]{1}),
                derSet(derSequence(oid("2.16.840.1.101.3.4.2.1"))),               // digestAlgorithms
                derSequence(concat(                                                  // contentInfo
                        oid("1.2.840.113549.1.7.1"),
                        derTagged(0xA0, derOctet(content))
                )),
                derTagged(0xA0, cert.getEncoded()),                                  // certificates
                derSet(signerInfo)
        ));

        return derSequence(concat(
                oid("1.2.840.113549.1.7.2"),
                derTagged(0xA0, signedData)
        ));
    }

    // ------------------------------------------------------------------ DER 小工具

    private static byte[] oid(String dotted) {
        String[] parts = dotted.split("\\.");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(Integer.parseInt(parts[0]) * 40 + Integer.parseInt(parts[1]));
        for (int i = 2; i < parts.length; i++) {
            long v = Long.parseLong(parts[i]);
            if (v < 0x80) {
                body.write((int) v);
                continue;
            }
            int groups = 1;
            long t = v;
            while (t > 0x7F) {
                t >>= 7;
                groups++;
            }
            for (int g = groups - 1; g >= 0; g--) {
                int b = (int) ((v >> (7 * g)) & 0x7F);
                body.write(g == 0 ? b : (b | 0x80));
            }
        }
        return tlv(0x06, body.toByteArray());
    }

    private static byte[] derInteger(byte[] value) {
        return tlv(0x02, value);
    }

    private static byte[] derOctet(byte[] value) {
        return tlv(0x04, value);
    }

    private static byte[] derSequence(byte[] value) {
        return tlv(0x30, value);
    }

    private static byte[] derSet(byte[] value) {
        return tlv(0x31, value);
    }

    private static byte[] derTagged(int tag, byte[] value) {
        return tlv(tag, value);
    }

    private static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = value.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len < 0x100) {
            out.write(0x81);
            out.write(len);
        } else if (len < 0x10000) {
            out.write(0x82);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x83);
            out.write((len >> 16) & 0xFF);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(value, 0, value.length);
        return out.toByteArray();
    }

    private static int compareUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF;
            int y = b[i] & 0xFF;
            if (x != y) {
                return x - y;
            }
        }
        return a.length - b.length;
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] out = new byte[n];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    // ------------------------------------------------------------------ 杂项

    private static boolean isSignatureFile(String name) {
        String n = name.toUpperCase(java.util.Locale.US);
        if (!n.startsWith("META-INF/")) {
            return false;
        }
        return n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA")
                || n.endsWith(".EC") || n.equals("META-INF/MANIFEST.MF");
    }

    private static void putBytes(ZipOutputStream zout, String name, byte[] data) throws Exception {
        ZipEntry e = new ZipEntry(name);
        e.setMethod(ZipEntry.DEFLATED);
        zout.putNextEntry(e);
        zout.write(data);
        zout.closeEntry();
    }

    private static String base64(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        in.close();
        return bos.toByteArray();
    }

    private static void copy(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }
}
