package io.kestra.plugin.youtube;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.google.api.client.http.apache.v2.ApacheHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class YoutubeProxyTest {
    private static final String USERNAME = "proxy-user";
    private static final String PASSWORD = "proxy-pass";
    private static final String BASIC = "Basic " + Base64.getEncoder().encodeToString((USERNAME + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));

    @Inject
    private RunContextFactory runContextFactory;

    private static ProxyConfiguration httpProxy(int port, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(port))
            .username(Property.ofValue(USERNAME))
            .password(Property.ofValue(password))
            .build();
    }

    private OAuth2 oauth(String tokenUrl, ProxyConfiguration proxy) {
        return OAuth2.builder()
            .id("oauth-" + UUID.randomUUID())
            .type(OAuth2.class.getName())
            .clientId(Property.ofValue("client-id"))
            .clientSecret(Property.ofValue("client-secret"))
            .refreshToken(Property.ofValue("refresh-token"))
            .tokenUrl(Property.ofValue(tokenUrl))
            .proxy(proxy)
            .build();
    }

    @Test
    void oauth2PlainHttpPostThroughAuthenticatedProxy() throws Exception {
        var proxyAuthHeaders = new CopyOnWriteArrayList<String>();
        var bodies = new CopyOnWriteArrayList<String>();

        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange ->
        {
            var auth = exchange.getRequestHeaders().getFirst("Proxy-Authorization");
            proxyAuthHeaders.add(String.valueOf(auth));
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            if (!BASIC.equals(auth)) {
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"proxy\"");
                exchange.sendResponseHeaders(407, -1);
            } else {
                bodies.add(body);
                var payload = "{\"access_token\":\"proxied-token\",\"token_type\":\"Bearer\",\"expires_in\":3600}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
            exchange.close();
        });
        server.start();

        try {
            var task = oauth("http://token.example.test/token", httpProxy(server.getAddress().getPort(), PASSWORD));
            var output = task.run(runContextFactory.of());

            assertThat(output.getAccessToken(), is("proxied-token"));
            assertThat(proxyAuthHeaders.getFirst(), is(BASIC));
            assertThat(bodies.size(), is(1));
            assertThat(bodies.getFirst(), containsString("refresh_token=refresh-token"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oauth2WrongPasswordFailsWith407() throws Exception {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange ->
        {
            exchange.getRequestBody().readAllBytes();
            if (!BASIC.equals(exchange.getRequestHeaders().getFirst("Proxy-Authorization"))) {
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"proxy\"");
                exchange.sendResponseHeaders(407, -1);
            } else {
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });
        server.start();

        try {
            var task = oauth("http://token.example.test/token", httpProxy(server.getAddress().getPort(), "wrong"));
            var exception = assertThrows(RuntimeException.class, () -> task.run(runContextFactory.of()));

            assertThat(exception.getMessage(), containsString("Proxy authentication failed (407)"));
        } finally {
            server.stop(0);
        }
    }

    private void assertConnectThroughProxy(String expectedTarget, ThrowingTask task) throws Exception {
        var requestHead = new CompletableFuture<List<String>>();

        try (var serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var acceptor = Thread.ofVirtual().start(() ->
            {
                try (var socket = serverSocket.accept()) {
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    var lines = new CopyOnWriteArrayList<String>();
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        lines.add(line);
                    }
                    requestHead.complete(lines);
                    socket.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                } catch (Exception e) {
                    requestHead.completeExceptionally(e);
                }
            });

            // No TLS endpoint behind the proxy, so the call is expected to fail once the CONNECT is refused.
            assertThrows(Exception.class, () -> task.run(serverSocket.getLocalPort()));

            var lines = requestHead.get(10, TimeUnit.SECONDS);
            assertThat(lines.getFirst(), containsString("CONNECT " + expectedTarget));
            assertThat(lines.stream().anyMatch(l -> l.equalsIgnoreCase("Proxy-Authorization: " + BASIC)), is(true));
            acceptor.join();
        }
    }

    @FunctionalInterface
    private interface ThrowingTask {
        void run(int proxyPort) throws Exception;
    }

    @Test
    void oauth2HttpsGoesThroughAuthenticatedConnect() throws Exception {
        assertConnectThroughProxy("token.example.test:443", port -> oauth("https://token.example.test/token", httpProxy(port, PASSWORD)).run(runContextFactory.of()));
    }

    @Test
    void videoStatsGoesThroughAuthenticatedConnect() throws Exception {
        assertConnectThroughProxy(
            "youtube.googleapis.com:443", port -> VideoStats.builder()
                .id("stats-" + UUID.randomUUID())
                .type(VideoStats.class.getName())
                .accessToken(Property.ofValue("token"))
                .videoIds(Property.ofValue(List.of("dQw4w9WgXcQ")))
                .proxy(httpProxy(port, PASSWORD))
                .build()
                .run(runContextFactory.of())
        );
    }

    @Test
    void videoStatsWrongPasswordOnConnectGivesCleanMessage() throws Exception {
        try (var serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var acceptor = Thread.ofVirtual().start(() ->
            {
                try (var socket = serverSocket.accept()) {
                    var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        // drain the request head
                    }
                    socket.getOutputStream().write(
                        "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"proxy\"\r\nContent-Length: 0\r\n\r\n"
                            .getBytes(StandardCharsets.UTF_8)
                    );
                    socket.getOutputStream().flush();
                } catch (Exception e) {
                    // the client may close the connection first
                }
            });

            var task = VideoStats.builder()
                .id("stats-" + UUID.randomUUID())
                .type(VideoStats.class.getName())
                .accessToken(Property.ofValue("token"))
                .videoIds(Property.ofValue(List.of("dQw4w9WgXcQ")))
                .proxy(httpProxy(serverSocket.getLocalPort(), "wrong"))
                .build();

            var exception = assertThrows(Exception.class, () -> task.run(runContextFactory.of()));
            assertThat(exception.getMessage(), containsString("Proxy authentication failed (407)"));
            acceptor.join();
        }
    }

    @Test
    void nullProxyUsesNetHttpTransport() throws Exception {
        assertThat(YoutubeHttpTransport.create(runContextFactory.of(), null), instanceOf(NetHttpTransport.class));
    }

    @Test
    void httpProxyUsesApacheTransport() throws Exception {
        var transport = YoutubeHttpTransport.create(runContextFactory.of(), httpProxy(3128, PASSWORD));
        try {
            assertThat(transport, instanceOf(ApacheHttpTransport.class));
        } finally {
            transport.shutdown();
        }
    }

    @Test
    void directWithAddressIsRejected() {
        var proxy = ProxyConfiguration.builder().address(Property.ofValue("127.0.0.1")).port(Property.ofValue(3128)).build();

        var exception = assertThrows(IllegalArgumentException.class, () -> YoutubeHttpTransport.create(runContextFactory.of(), proxy));
        assertThat(exception.getMessage(), containsString("type: HTTP"));
    }

    @Test
    void socksWithCredentialsIsRejected() {
        var proxy = ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.SOCKS))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(1080))
            .username(Property.ofValue(USERNAME))
            .password(Property.ofValue(PASSWORD))
            .build();

        var exception = assertThrows(IllegalArgumentException.class, () -> YoutubeHttpTransport.create(runContextFactory.of(), proxy));
        assertThat(exception.getMessage(), containsString("SOCKS"));
    }
}
