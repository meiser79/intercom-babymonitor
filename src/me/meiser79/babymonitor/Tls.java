package me.meiser79.babymonitor;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.math.BigInteger;
import java.net.Socket;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Date;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

/**
 * TLS as Kiosk Satellite's intercom uses it with Encrypt communications: a self-signed certificate
 * of this kiosk's own, and any certificate taken from the other side, as kiosks take each other's.
 * It keeps the room from being overheard; the intercom key's token decides who may listen.
 */
final class Tls {
    private static final String ALIAS = "intercom-babymonitor-tls";

    private Tls() {}

    /** This kiosk's certificate, made in Android Keystore the first time. */
    static SSLServerSocketFactory server() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            long now = System.currentTimeMillis();
            KeyPairGenerator gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            // The TLS stack signs handshakes with raw RSA (it pads itself, PSS for TLS 1.3), which
            // needs digest NONE and padding NONE.
            gen.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                // Raw RSA isn't randomized encryption; it only ever signs here.
                .setRandomizedEncryptionRequired(false)
                .setCertificateSubject(new X500Principal("CN=Intercom Baby Monitor"))
                .setCertificateSerialNumber(BigInteger.valueOf(now))
                .setCertificateNotBefore(new Date(now - 86400000L))
                .setCertificateNotAfter(new Date(now + 10L * 365 * 86400000L))
                .build());
            gen.generateKeyPair();
        }
        final PrivateKey key = (PrivateKey) store.getKey(ALIAS, null);
        final X509Certificate cert = (X509Certificate) store.getCertificate(ALIAS);
        KeyManager km = new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String t, Principal[] i) { return null; }
            @Override public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return null; }
            @Override public String[] getServerAliases(String t, Principal[] i) { return "RSA".equals(t) ? new String[] {ALIAS} : null; }
            @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return "RSA".equals(t) ? ALIAS : null; }
            @Override public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[] {cert}; }
            @Override public PrivateKey getPrivateKey(String a) { return key; }
        };
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(new KeyManager[] {km}, null, new SecureRandom());
        return ssl.getServerSocketFactory();
    }

    /** For listening: any certificate is taken, as kiosks take each other's. */
    static SSLSocketFactory anyCertificate() throws Exception {
        TrustManager tm = new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException {
                throw new CertificateException("client");
            }
            @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
        };
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[] {tm}, new SecureRandom());
        return ssl.getSocketFactory();
    }
}
