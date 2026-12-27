package cn.mhook.npatch;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.InputStream;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 读取 APK 的签名证书（v1 优先；v1 不存在时回落 v2/v3 签名块），并按原引擎用的两种格式编码：
 *  - structured=true：{@code Work.killSignature} —— 1 字节证书数 + 每张 writeInt(len)+DER，整体 Base64；
 *  - structured=false：{@code Work.getApkSignInfo} —— 每张证书 DER 单独 Base64，以 '\n' 连接。
 */
public class ApkSignatures {

    private ApkSignatures() {
    }

    public static byte[] encode(Context ctx, File apk, boolean structured) throws Exception {
        List<byte[]> ders = collect(apk);
        if (ders.isEmpty()) {
            return new byte[0];
        }
        if (structured) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(ders.size() & 0xFF);
            for (byte[] d : ders) {
                out.writeInt(d.length);
                out.write(d);
            }
            out.flush();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP).getBytes("UTF-8");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ders.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(Base64.encodeToString(ders.get(i), Base64.NO_WRAP));
        }
        return sb.toString().getBytes("UTF-8");
    }

    public static List<byte[]> collect(File apk) {
        List<byte[]> ders = collectV1(apk);
        if (ders.isEmpty()) {
            ders = collectV2V3(apk);
        }
        // 去重（v2/v3 两个块里往往是同一张证书）
        List<byte[]> uniq = new ArrayList<>();
        for (byte[] d : ders) {
            boolean dup = false;
            for (byte[] u : uniq) {
                if (java.util.Arrays.equals(u, d)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                uniq.add(d);
            }
        }
        return uniq;
    }

    /** v1：META-INF/*.RSA|DSA|EC。老包、以及带 JAR 签名的包走这里。 */
    private static List<byte[]> collectV1(File apk) {
        List<byte[]> ders = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry ze = e.nextElement();
                String n = ze.getName().toUpperCase(Locale.US);
                if (!n.startsWith("META-INF/")) {
                    continue;
                }
                if (!(n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC"))) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(ze)) {
                    Collection<? extends Certificate> certs = cf.generateCertificates(in);
                    for (Certificate c : certs) {
                        byte[] enc = c.getEncoded();
                        if (enc != null && enc.length > 0) {
                            ders.add(enc);
                        }
                    }
                } catch (Throwable ignored) {
                    // 单个签名块解析失败不影响其它
                }
            }
        } catch (Throwable ignored) {
            // 未签名 / 无法读取 → 返回空
        }
        return ders;
    }

    /**
     * v2/v3：解析 APK Signing Block。
     *
     * <p>现在大部分新包只做 v2/v3，没有 META-INF/**.RSA，只读 v1 会拿不到证书，
     * Fux 注入就会在「无法读取原包签名证书」这一步直接失败。
     *
     * <p>结构：{@code [uint64 size][pairs][uint64 size]["APK Sig Block 42"]}，
     * pair = {@code [uint64 len][uint32 id][value]}；v2 id=0x7109871a、v3=0xf05368c0、v3.1=0x1b93ad61。
     */
    private static List<byte[]> collectV2V3(File apk) {
        List<byte[]> out = new ArrayList<>();
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(apk, "r")) {
            long len = f.length();
            int tailLen = (int) Math.min(len, 0xFFFF + 22);
            byte[] tail = new byte[tailLen];
            f.seek(len - tailLen);
            f.readFully(tail);

            int eocd = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if ((tail[i] & 0xFF) == 0x50 && (tail[i + 1] & 0xFF) == 0x4B
                        && (tail[i + 2] & 0xFF) == 0x05 && (tail[i + 3] & 0xFF) == 0x06) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) {
                return out;
            }
            long cdOffset = u32(tail, eocd + 16);
            if (cdOffset < 32 || cdOffset > len) {
                return out;
            }

            byte[] hdr = new byte[24];
            f.seek(cdOffset - 24);
            f.readFully(hdr);
            if (!"APK Sig Block 42".equals(new String(hdr, 8, 16, "US-ASCII"))) {
                return out;
            }
            long blockSize = u64(hdr, 0);
            long start = cdOffset - 8 - blockSize;
            if (start < 0 || start + 8 > cdOffset - 24) {
                return out;
            }

            int regionLen = (int) (cdOffset - 8 - (start + 8));
            byte[] region = new byte[regionLen];
            f.seek(start + 8);
            f.readFully(region);

            int pos = 0;
            while (pos + 12 <= region.length) {
                long pairLen = u64(region, pos);
                if (pairLen < 4 || pairLen > region.length - pos - 8) {
                    break;
                }
                long id = u32(region, pos + 8);
                if (id == 0x7109871aL || id == 0xf05368c0L || id == 0x1b93ad61L) {
                    out.addAll(certsFromSchemeBlock(region, pos + 12, (int) pairLen - 4));
                }
                pos += 8 + (int) pairLen;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** scheme block：len 前缀的 signer 序列 → signed data → certificates 序列 → 每张 DER。 */
    private static List<byte[]> certsFromSchemeBlock(byte[] b, int off, int len) {
        List<byte[]> out = new ArrayList<>();
        int end = off + len;
        if (off + 4 > end) {
            return out;
        }
        int signersOff = off + 4;
        int signersEnd = (int) Math.min(end, signersOff + u32(b, off));
        int p = signersOff;
        while (p + 4 <= signersEnd) {
            int sOff = p + 4;
            int sEnd = (int) Math.min(signersEnd, sOff + u32(b, p));
            if (sOff + 4 > sEnd) {
                break;
            }
            int dOff = sOff + 4;
            int dEnd = (int) Math.min(sEnd, dOff + u32(b, sOff));
            if (dOff + 4 <= dEnd) {
                int certsOff = (int) (dOff + 4 + u32(b, dOff));
                if (certsOff + 4 <= dEnd) {
                    int cOff = certsOff + 4;
                    int cEnd = (int) Math.min(dEnd, cOff + u32(b, certsOff));
                    int q = cOff;
                    while (q + 4 <= cEnd) {
                        long cl = u32(b, q);
                        int cStart = q + 4;
                        if (cl <= 0 || cStart + cl > cEnd) {
                            break;
                        }
                        byte[] der = new byte[(int) cl];
                        System.arraycopy(b, cStart, der, 0, (int) cl);
                        out.add(der);
                        q = cStart + (int) cl;
                    }
                }
            }
            p = sEnd;
        }
        return out;
    }

    // 签名方案位标志
    public static final int SCHEME_V1 = 1;
    public static final int SCHEME_V2 = 1 << 1;
    public static final int SCHEME_V3 = 1 << 2;

    /**
     * 探测 APK 用了哪些签名方案（v1/v2/v3 位或）。
     *
     * <p>重签时按原包的方案来，避免「原包是 v2-only，我们却只给 v3」这类装不上的情况。
     */
    public static int schemes(File apk) {
        int mask = 0;
        try (ZipFile zip = new ZipFile(apk)) {
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                String n = e.nextElement().getName().toUpperCase(Locale.US);
                if (n.startsWith("META-INF/") && (n.endsWith(".RSA") || n.endsWith(".DSA")
                        || n.endsWith(".EC") || n.endsWith(".SF"))) {
                    mask |= SCHEME_V1;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(apk, "r")) {
            long len = f.length();
            int tailLen = (int) Math.min(len, 0xFFFF + 22);
            byte[] tail = new byte[tailLen];
            f.seek(len - tailLen);
            f.readFully(tail);
            int eocd = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if ((tail[i] & 0xFF) == 0x50 && (tail[i + 1] & 0xFF) == 0x4B
                        && (tail[i + 2] & 0xFF) == 0x05 && (tail[i + 3] & 0xFF) == 0x06) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) {
                return mask;
            }
            long cdOffset = u32(tail, eocd + 16);
            if (cdOffset < 32 || cdOffset > len) {
                return mask;
            }
            byte[] hdr = new byte[24];
            f.seek(cdOffset - 24);
            f.readFully(hdr);
            if (!"APK Sig Block 42".equals(new String(hdr, 8, 16, "US-ASCII"))) {
                return mask;
            }
            long blockSize = u64(hdr, 0);
            long start = cdOffset - 8 - blockSize;
            int regionLen = (int) (cdOffset - 8 - (start + 8));
            if (start < 0 || regionLen <= 0) {
                return mask;
            }
            byte[] region = new byte[regionLen];
            f.seek(start + 8);
            f.readFully(region);
            int pos = 0;
            while (pos + 12 <= region.length) {
                long pairLen = u64(region, pos);
                if (pairLen < 4 || pairLen > region.length - pos - 8) {
                    break;
                }
                long id = u32(region, pos + 8);
                if (id == 0x7109871aL) {
                    mask |= SCHEME_V2;
                } else if (id == 0xf05368c0L || id == 0x1b93ad61L) {
                    mask |= SCHEME_V3;
                }
                pos += 8 + (int) pairLen;
            }
        } catch (Throwable ignored) {
        }
        return mask;
    }

    private static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF)) | ((long) (b[o + 1] & 0xFF) << 8)
                | ((long) (b[o + 2] & 0xFF) << 16) | ((long) (b[o + 3] & 0xFF) << 24);
    }

    private static long u64(byte[] b, int o) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[o + i] & 0xFFL);
        }
        return v;
    }
}
