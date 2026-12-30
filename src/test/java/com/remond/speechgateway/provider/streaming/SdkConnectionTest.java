package com.remond.speechgateway.provider.streaming;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SdkConnectionTest {
    @Test
    void rejectsAnUntrustedWebSocketCertificate(@TempDir Path directory) throws Exception {
        Path store = directory.resolve("test.p12");
        Path output = directory.resolve("keytool.log");
        String pass = "fixture-password";
        Process keytool = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-dname", "CN=localhost", "-ext", "SAN=ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", pass)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(keytool.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, keytool.exitValue(), () -> readKeytoolOutput(output));
        } finally {
            keytool.destroyForcibly();
        }
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, pass.toCharArray());
        }
        var manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        manager.init(keys, pass.toCharArray());
        var serverTls = SSLContext.getInstance("TLS");
        serverTls.init(manager.getKeyManagers(), null, null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverTls));
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(400, -1);
            }
        });
        server.start();
        var connection = new SdkConnection(false, () -> {}, text -> {}, audio -> {}, (code, reason) -> {});
        try {
            var uri = URI.create("wss://127.0.0.1:" + server.getAddress().getPort() + "/");
            var error = assertThrows(Exception.class, () -> connection.connect(HttpClient.newHttpClient(), uri, Map.of()));
            assertTrue(error.getCause() instanceof SSLHandshakeException, error::toString);
        } finally {
            connection.close();
            server.stop(0);
        }
    }

    private static String readKeytoolOutput(Path output) {
        try {
            return Files.readString(output);
        } catch (java.io.IOException error) {
            return error.toString();
        }
    }
}
