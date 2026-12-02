package io.kestra.plugin.youtube;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;

import org.apache.http.HttpHost;
import org.apache.http.HttpRequestInterceptor;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.ChallengeState;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.HttpClient;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.impl.auth.BasicScheme;
import org.apache.http.impl.client.BasicAuthCache;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.conn.DefaultProxyRoutePlanner;

import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.apache.v2.ApacheHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.services.youtube.YouTube;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.runners.RunContext;

/**
 * Builds the Google HTTP transport used by every YouTube call, honouring an optional proxy.
 */
final class YoutubeHttpTransport {
    private YoutubeHttpTransport() {
    }

    static HttpTransport create(RunContext runContext, ProxyConfiguration proxy) throws Exception {
        if (proxy == null) {
            return new NetHttpTransport();
        }

        var type = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        var address = runContext.render(proxy.getAddress()).as(String.class).orElse(null);
        var port = runContext.render(proxy.getPort()).as(Integer.class).orElse(null);
        var username = runContext.render(proxy.getUsername()).as(String.class).orElse(null);
        var password = runContext.render(proxy.getPassword()).as(String.class).orElse(null);

        if (type == Proxy.Type.DIRECT) {
            if (address != null) {
                throw new IllegalArgumentException(
                    "A proxy address is set but the proxy type is DIRECT (the default): set `proxy.type: HTTP` (or SOCKS) to use the proxy."
                );
            }
            return new NetHttpTransport();
        }

        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("`proxy.address` is required when `proxy.type` is " + type + ".");
        }
        if (port == null) {
            throw new IllegalArgumentException("`proxy.port` is required when `proxy.type` is " + type + ".");
        }
        if ((username == null) != (password == null)) {
            throw new IllegalArgumentException("`proxy.username` and `proxy.password` must be set together.");
        }
        var authenticated = username != null;

        if (type == Proxy.Type.SOCKS) {
            if (authenticated) {
                throw new IllegalArgumentException(
                    "SOCKS proxy authentication is not supported by the YouTube plugin: remove `proxy.username` and `proxy.password`, or use `proxy.type: HTTP`."
                );
            }
            return new NetHttpTransport.Builder()
                .setProxy(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(address, port)))
                .build();
        }

        var proxyHost = new HttpHost(address, port);
        // The default builder installs a ProxySelector route planner that ignores setProxy(), so the route planner is set explicitly.
        var builder = ApacheHttpTransport.newDefaultHttpClientBuilder()
            .setProxy(proxyHost)
            .setRoutePlanner(new DefaultProxyRoutePlanner(proxyHost));

        if (authenticated) {
            var credentialsProvider = new BasicCredentialsProvider();
            credentialsProvider.setCredentials(new AuthScope(address, port), new UsernamePasswordCredentials(username, password));
            builder.setDefaultCredentialsProvider(credentialsProvider);

            // Pre-emptive: the request body is not repeatable, so a 407 challenge on a plain-HTTP POST could not be retried.
            HttpRequestInterceptor preemptiveProxyAuth = (request, context) ->
            {
                var authCache = new BasicAuthCache();
                authCache.put(proxyHost, new BasicScheme(ChallengeState.PROXY));
                HttpClientContext.adapt(context).setAuthCache(authCache);
            };
            builder.addInterceptorFirst(preemptiveProxyAuth);
        }

        HttpClient client = builder.build();
        return new ApacheHttpTransport(client);
    }

    static void shutdown(YouTube youTube) throws IOException {
        youTube.getRequestFactory().getTransport().shutdown();
    }
}
