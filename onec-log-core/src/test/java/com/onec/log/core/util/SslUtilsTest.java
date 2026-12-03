package com.onec.log.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.KeyStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SslUtilsTest {

    @Test
    void createInsecureSslContextReturnsNonNull() throws Exception {
        SSLContext sslContext = SslUtils.createInsecureSslContext();
        assertThat(sslContext).isNotNull();
        assertThat(sslContext.getProtocol()).isEqualTo("TLS");
    }

    @Test
    void createSslContextFromJksTruststore(@TempDir Path tempDir) throws Exception {
        Path jksPath = createEmptyTruststore(tempDir, "JKS", "test.jks", "changeit");

        SSLContext sslContext = SslUtils.createSslContext(jksPath);

        assertThat(sslContext).isNotNull();
        assertThat(sslContext.getProtocol()).isEqualTo("TLS");
    }

    @Test
    void createSslContextFromPkcs12Truststore(@TempDir Path tempDir) throws Exception {
        Path p12Path = createEmptyTruststore(tempDir, "PKCS12", "test.p12", "");

        SSLContext sslContext = SslUtils.createSslContext(p12Path);

        assertThat(sslContext).isNotNull();
        assertThat(sslContext.getProtocol()).isEqualTo("TLS");
    }

    @Test
    void createSslContextFromPkcs12WithPassword(@TempDir Path tempDir) throws Exception {
        Path p12Path = createEmptyTruststore(tempDir, "PKCS12", "test.p12", "mySecret");

        SSLContext sslContext = SslUtils.createSslContext(p12Path, "mySecret".toCharArray());

        assertThat(sslContext).isNotNull();
        assertThat(sslContext.getProtocol()).isEqualTo("TLS");
    }

    @Test
    void createSslContextFromPkcs12WithWrongPasswordThrows(@TempDir Path tempDir) throws Exception {
        Path p12Path = createEmptyTruststore(tempDir, "PKCS12", "test.p12", "correctPassword");

        assertThatThrownBy(() -> SslUtils.createSslContext(p12Path, "wrongPassword".toCharArray()))
                .isInstanceOf(IOException.class);
    }

    @Test
    void createSslContextFromJksWithCustomPassword(@TempDir Path tempDir) throws Exception {
        Path jksPath = createEmptyTruststore(tempDir, "JKS", "test.jks", "customPass");

        SSLContext sslContext = SslUtils.createSslContext(jksPath, "customPass".toCharArray());

        assertThat(sslContext).isNotNull();
        assertThat(sslContext.getProtocol()).isEqualTo("TLS");
    }

    @Test
    void createSslContextThrowsForNonExistentFile() {
        Path nonExistent = Path.of("/nonexistent/truststore.jks");

        assertThatThrownBy(() -> SslUtils.createSslContext(nonExistent))
                .isInstanceOf(NoSuchFileException.class)
                .hasMessageContaining("Truststore file not found");
    }

    @Test
    void createSslContextFromJksWithEmptyPasswordUsesDefault(@TempDir Path tempDir) throws Exception {
        Path jksPath = createEmptyTruststore(tempDir, "JKS", "test.jks", "changeit");

        assertThat(SslUtils.createSslContext(jksPath, new char[0])).isNotNull();
        assertThat(SslUtils.createSslContext(jksPath.toString(), "")).isNotNull();
        assertThat(SslUtils.createSslContext(jksPath.toString(), null)).isNotNull();
    }

    @Test
    void createSslContextFromStringPathWithBlankPathThrows() {
        assertThatThrownBy(() -> SslUtils.createSslContext((String) null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SslUtils.createSslContext("   ", "changeit"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void createSslContextFromPemFile(@TempDir Path tempDir) throws Exception {
        // Export a cert from JVM's default cacerts as PEM
        Path pemPath = tempDir.resolve("ca.pem");
        KeyStore cacerts = KeyStore.getInstance(KeyStore.getDefaultType());
        try (var is = Files.newInputStream(Path.of(
                System.getProperty("java.home"), "lib", "security", "cacerts"))) {
            cacerts.load(is, "changeit".toCharArray());
        }
        // Get first certificate from cacerts
        String alias = cacerts.aliases().nextElement();
        var cert = cacerts.getCertificate(alias);
        String pem = "-----BEGIN CERTIFICATE-----\n"
                + java.util.Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(cert.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
        Files.writeString(pemPath, pem);

        SSLContext sslContext = SslUtils.createSslContext(pemPath);

        assertThat(sslContext).isNotNull();
        assertThat(sslContext.getProtocol()).isEqualTo("TLS");
    }

    private static Path createEmptyTruststore(Path dir, String type, String fileName, String password) throws Exception {
        KeyStore ks = KeyStore.getInstance(type);
        ks.load(null, password.toCharArray());
        Path path = dir.resolve(fileName);
        try (OutputStream os = Files.newOutputStream(path)) {
            ks.store(os, password.toCharArray());
        }
        return path;
    }
}
