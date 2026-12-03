package com.onec.log.core.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Utility class for SSL/TLS related operations.
 *
 * <p>Provides common SSL functionality used across storage implementations.
 */
public final class SslUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(SslUtils.class);
    private static final AtomicBoolean INSECURE_WARNED = new AtomicBoolean(false);

    private SslUtils() {
        // Utility class, prevent instantiation
    }

    /**
     * Creates an insecure SSLContext that trusts all certificates and disables hostname verification.
     *
     * <p><strong>Warning:</strong> This method disables both certificate verification
     * and hostname verification (via {@link javax.net.ssl.X509ExtendedTrustManager})
     * and should only be used for development/testing purposes or when connecting
     * to servers with self-signed certificates in controlled environments.
     *
     * @return an SSLContext configured to trust all certificates
     * @throws NoSuchAlgorithmException if the TLS algorithm is not available
     * @throws KeyManagementException if the SSLContext initialization fails
     */
    @SuppressWarnings({"java:S4830", "java:S4424"}) // Intentionally trusting all certificates and disabling hostname verification
    public static SSLContext createInsecureSslContext() throws NoSuchAlgorithmException, KeyManagementException {
        if (INSECURE_WARNED.compareAndSet(false, true)) {
            LOGGER.warn("Insecure SSL context created: all certificates trusted, hostname verification disabled. "
                    + "This bypasses MITM protection — use only in trusted networks or for testing.");
        }
        TrustManager[] trustAllCerts = new TrustManager[]{
                new X509ExtendedTrustManager() {
                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }

                    @Override
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {
                        // Trust all client certificates
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {
                        // Trust all server certificates
                    }

                    @Override
                    public void checkClientTrusted(X509Certificate[] certs, String authType, Socket socket) {
                        // Trust all client certificates
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] certs, String authType, Socket socket) {
                        // Trust all server certificates (bypass hostname verification)
                    }

                    @Override
                    public void checkClientTrusted(X509Certificate[] certs, String authType, SSLEngine engine) {
                        // Trust all client certificates
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] certs, String authType, SSLEngine engine) {
                        // Trust all server certificates (bypass hostname verification)
                    }
                }
        };

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, trustAllCerts, new SecureRandom());
        return sslContext;
    }

    /**
     * Creates an SSLContext that trusts certificates from the given truststore file,
     * using default passwords (empty for PKCS12, "changeit" for JKS).
     *
     * @param truststorePath path to the truststore file
     * @return an SSLContext configured with the custom truststore
     * @throws IOException if the file cannot be read
     * @throws GeneralSecurityException if the truststore cannot be loaded or the SSLContext cannot be created
     * @see #createSslContext(Path, char[])
     */
    public static SSLContext createSslContext(Path truststorePath) throws IOException, GeneralSecurityException {
        return createSslContext(truststorePath, null);
    }

    /**
     * Creates an SSLContext that trusts certificates from the given truststore file.
     *
     * <p>Supported formats:
     * <ul>
     *   <li>PEM files ({@code .pem}, {@code .crt}, {@code .cer}) — loaded as X.509 certificates (password ignored)</li>
     *   <li>JKS files ({@code .jks}) — loaded with the given password, or "changeit" if {@code null} or empty</li>
     *   <li>PKCS12 files ({@code .p12}, {@code .pfx}) — loaded with the given password, or empty if {@code null} or empty</li>
     * </ul>
     *
     * @param truststorePath path to the truststore file; must not be null
     * @param password       truststore password, or {@code null}/empty to use format-specific defaults
     * @return an SSLContext configured with the custom truststore
     * @throws NoSuchFileException if the truststore file does not exist
     * @throws IOException if the file cannot be read
     * @throws GeneralSecurityException if the truststore cannot be loaded or the SSLContext cannot be created
     */
    public static SSLContext createSslContext(Path truststorePath, char[] password)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(truststorePath, "truststorePath must not be null");
        if (!Files.exists(truststorePath)) {
            throw new NoSuchFileException(truststorePath.toString(), null, "Truststore file not found");
        }
        KeyStore trustStore = loadTrustStore(truststorePath, password);

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, tmf.getTrustManagers(), new SecureRandom());
        return sslContext;
    }

    /**
     * Creates an SSLContext from a truststore path string and optional password string.
     *
     * <p>Unifies path validation, empty-password normalization, and cleanup of the temporary
     * {@code char[]} password buffer across all storage and server callers.
     *
     * @param truststorePath path to the truststore file; must not be null or blank
     * @param password       truststore password, or {@code null}/empty to use format-specific defaults
     * @return an SSLContext configured with the custom truststore
     * @throws IllegalArgumentException if {@code truststorePath} is null or blank
     * @throws NoSuchFileException if the truststore file does not exist
     * @throws IOException if the file cannot be read
     * @throws GeneralSecurityException if the truststore cannot be loaded or the SSLContext cannot be created
     */
    public static SSLContext createSslContext(String truststorePath, String password)
            throws IOException, GeneralSecurityException {
        if (truststorePath == null || truststorePath.isBlank()) {
            throw new IllegalArgumentException("truststorePath must not be null or blank");
        }
        char[] passwordChars = (password != null && !password.isEmpty()) ? password.toCharArray() : null;
        try {
            return createSslContext(Path.of(truststorePath), passwordChars);
        } finally {
            if (passwordChars != null) {
                Arrays.fill(passwordChars, '\0');
            }
        }
    }

    private static KeyStore loadTrustStore(Path path, char[] password) throws IOException, GeneralSecurityException {
        String fileName = path.getFileName().toString().toLowerCase(Locale.ROOT);

        if (fileName.endsWith(".pem") || fileName.endsWith(".crt") || fileName.endsWith(".cer")) {
            return loadPemTrustStore(path);
        }

        String storeType = fileName.endsWith(".p12") || fileName.endsWith(".pfx") ? "PKCS12" : "JKS";
        char[] defaultPassword = storeType.equals("JKS") ? "changeit".toCharArray() : null;
        char[] effectivePassword = (password != null && password.length > 0) ? password : defaultPassword;

        KeyStore ks = KeyStore.getInstance(storeType);
        try (InputStream is = Files.newInputStream(path)) {
            ks.load(is, effectivePassword);
        }
        return ks;
    }

    @SuppressWarnings("unchecked")
    private static KeyStore loadPemTrustStore(Path path) throws IOException, GeneralSecurityException {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<X509Certificate> certs;
        try (InputStream is = Files.newInputStream(path)) {
            certs = (Collection<X509Certificate>) (Collection<?>) cf.generateCertificates(is);
        }
        if (certs.isEmpty()) {
            throw new GeneralSecurityException("No certificates found in PEM file: " + path);
        }

        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        int i = 0;
        for (X509Certificate cert : certs) {
            ks.setCertificateEntry("cert-" + i++, cert);
        }
        return ks;
    }
}
