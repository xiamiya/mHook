package cn.mhook.npatch;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;

import bin.mt.apksign.key.SignatureKey;

/** 从 DER 证书 + PKCS8 私钥直接加载（Android 不支持 JKS KeyStore）。 */
public class DerSignatureKey implements SignatureKey {

    private final File certFile;
    private final File keyFile;

    public DerSignatureKey(File certFile, File keyFile) {
        this.certFile = certFile;
        this.keyFile = keyFile;
    }

    @Override
    public X509Certificate getCertificate() throws Exception {
        byte[] der = Files.readAllBytes(certFile.toPath());
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
    }

    @Override
    public PrivateKey getPrivateKey() throws Exception {
        byte[] der = Files.readAllBytes(keyFile.toPath());
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        KeyFactory kf = KeyFactory.getInstance("RSA");
        return kf.generatePrivate(spec);
    }
}