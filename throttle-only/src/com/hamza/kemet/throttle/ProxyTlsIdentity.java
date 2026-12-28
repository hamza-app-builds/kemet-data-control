package com.hamza.kemet.throttle;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.InetAddress;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** TLS 1.2+ transport for hotspot proxy credentials, pinned to an AndroidKeyStore certificate. */
public final class ProxyTlsIdentity {
    private static final String KEY_ALIAS = "mahbas_hotspot_proxy_tls_v2";
    private static final int CONNECT_TIMEOUT_MS = 7000;
    private static final int SOCKET_TIMEOUT_MS = 15000;

    private ProxyTlsIdentity() {}

    private static synchronized KeyStore loadIdentity(Context context) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            long now = System.currentTimeMillis();
            KeyPairGenerator generator = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .setCertificateSubject(new javax.security.auth.x500.X500Principal(
                            "CN=Mahbas ElData Hotspot Proxy"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotBefore(new Date(now - 86400000L))
                    .setCertificateNotAfter(new Date(now + 10L * 365L * 86400000L))
                    .build();
            generator.initialize(spec);
            generator.generateKeyPair();
            keyStore.load(null);
        }
        Certificate certificate = keyStore.getCertificate(KEY_ALIAS);
        if (!(certificate instanceof X509Certificate)) {
            throw new CertificateException("AndroidKeyStore TLS certificate is missing");
        }
        ((X509Certificate) certificate).checkValidity();
        return keyStore;
    }

    public static X509Certificate certificate(Context context) throws Exception {
        return (X509Certificate) loadIdentity(context).getCertificate(KEY_ALIAS);
    }

    public static String fingerprint(Context context) throws Exception {
        return fingerprint(certificate(context));
    }

    public static String fingerprintOrUnavailable(Context context) {
        try { return fingerprint(context); }
        catch (Exception ignored) { return "غير متاح"; }
    }

    public static String fingerprint(X509Certificate certificate) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        StringBuilder out = new StringBuilder(95);
        for (int i = 0; i < digest.length; i++) {
            if (i > 0) out.append(':');
            out.append(String.format(java.util.Locale.US, "%02X", digest[i] & 0xFF));
        }
        return out.toString();
    }

    public static SSLServerSocket createServerSocket(Context context, InetAddress bindAddress,
                                                      int port) throws Exception {
        KeyStore keyStore = loadIdentity(context);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, null);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, new SecureRandom());
        SSLServerSocket server = (SSLServerSocket) ssl.getServerSocketFactory()
                .createServerSocket(port, 16, bindAddress);
        server.setEnabledProtocols(enabledProtocols(server.getSupportedProtocols()));
        server.setNeedClientAuth(false);
        return server;
    }

    /** Connects a proxy client only when the presented leaf certificate matches the supplied SHA-256 pin. */
    public static SSLSocket connectPinned(String host, int port, String expectedFingerprint)
            throws Exception {
        final String expected = normalizeFingerprint(expectedFingerprint);
        if (expected.length() != 64) throw new CertificateException("Invalid SHA-256 certificate pin");
        TrustManager[] managers = new TrustManager[] { new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("Client certificates are not accepted by this proxy client");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0 || chain[0] == null) {
                    throw new CertificateException("Proxy server did not present a certificate");
                }
                try {
                    chain[0].checkValidity();
                    if (!verifyFingerprint(expected, fingerprint(chain[0]))) {
                        throw new CertificateException("Proxy TLS certificate fingerprint mismatch");
                    }
                } catch (CertificateException e) {
                    throw e;
                } catch (Exception e) {
                    throw new CertificateException("Unable to verify proxy TLS certificate", e);
                }
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, managers, new SecureRandom());
        SSLSocket socket = (SSLSocket) ssl.getSocketFactory().createSocket();
        try {
            socket.setEnabledProtocols(enabledProtocols(socket.getSupportedProtocols()));
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            socket.startHandshake();
            return socket;
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    private static String[] enabledProtocols(String[] supported) {
        java.util.ArrayList<String> selected = new java.util.ArrayList<>();
        for (String p : supported) {
            if ("TLSv1.3".equals(p) || "TLSv1.2".equals(p)) selected.add(p);
        }
        if (selected.isEmpty()) throw new IllegalStateException("TLS 1.2 or newer is unavailable");
        return selected.toArray(new String[0]);
    }

    /** Constant-time pin check shared by the TLS client and JVM tests. */
    public static boolean verifyFingerprint(String expected, String actual) {
        String e = normalizeFingerprint(expected);
        String a = normalizeFingerprint(actual);
        if (e.length() != 64 || a.length() != 64) return false;
        return MessageDigest.isEqual(
                a.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                e.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static String normalizeFingerprint(String value) {
        if (value == null) return "";
        return value.replace(":", "").replace(" ", "").trim().toUpperCase(java.util.Locale.US);
    }
}
