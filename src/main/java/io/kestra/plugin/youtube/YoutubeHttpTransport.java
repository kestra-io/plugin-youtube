package io.kestra.plugin.youtube;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;

import org.apache.http.HttpHost;
import org.apache.http.HttpRequestInterceptor;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.ChallengeState;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.impl.auth.BasicScheme;
import org.apache.http.impl.client.BasicAuthCache;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.conn.DefaultProxyRoutePlanner;
import org.apache.http.impl.execchain.TunnelRefusedException;

import com.google.api.client.http.HttpResponseException;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.apache.v2.ApacheHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.services.youtube.YouTube;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.runners.RunContext;

final class YoutubeHttpTransport {
    private YoutubeHttpTransport() {
    }

    static HttpTransport create(RunContext runContext, ProxyConfiguration proxy) throws Exception {
        if (proxy == null) {
            return new NetHttpTransport();
        }

        var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        var rAddress = runContext.render(proxy.getAddress()).as(String.class).orElse(null);
        var rPort = runContext.render(proxy.getPort()).as(Integer.class).orElse(null);
        var rUsername = runContext.render(proxy.getUsername()).as(String.class).orElse(null);
        var rPassword = runContext.render(proxy.getPassword()).as(String.class).orElse(null);

        if (rType == Proxy.Type.DIRECT) {
            if (rAddress != null) {
                throw new IllegalArgumentException(
                    "A proxy address is set but the proxy type is DIRECT (the default): set `proxy.type: HTTP` (or SOCKS) to use the proxy."
                );
            }
            return new NetHttpTransport();
        }

        if (rAddress == null || rAddress.isBlank()) {
            throw new IllegalArgumentException("`proxy.address` is required when `proxy.type` is " + rType + ".");
        }
        if (rPort == null) {
            throw new IllegalArgumentException("`proxy.port` is required when `proxy.type` is " + rType + ".");
        }
        if ((rUsername == null) != (rPassword == null)) {
            throw new IllegalArgumentException("`proxy.username` and `proxy.password` must be set together.");
        }
        var authenticated = rUsername != null;

        if (rType == Proxy.Type.SOCKS) {
            if (authenticated) {
                throw new IllegalArgumentException(
                    "SOCKS proxy authentication is not supported by the YouTube plugin: remove `proxy.username` and `proxy.password`, or use `proxy.type: HTTP`."
                );
            }
            return new NetHttpTransport.Builder()
                .setProxy(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(rAddress, rPort)))
                .build();
        }

        var proxyHost = new HttpHost(rAddress, rPort);
        // The default builder installs a ProxySelector route planner that ignores setProxy(), so the route planner is set explicitly.
        var builder = ApacheHttpTransport.newDefaultHttpClientBuilder()
            .setRoutePlanner(new DefaultProxyRoutePlanner(proxyHost));

        if (authenticated) {
            var credentialsProvider = new BasicCredentialsProvider();
            credentialsProvider.setCredentials(new AuthScope(rAddress, rPort), new UsernamePasswordCredentials(rUsername, rPassword));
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

        var client = builder.build();
        return new ApacheHttpTransport(client);
    }

    /** Returns a short, credential-free exception when the proxy answered 407, the original exception otherwise. */
    static Exception translate(Exception e) {
        var proxyAuthRequired = switch (e) {
            case HttpResponseException r -> r.getStatusCode() == 407;
            case TunnelRefusedException t -> t.getResponse().getStatusLine().getStatusCode() == 407;
            default -> false;
        };
        return proxyAuthRequired
            ? new IllegalStateException("Proxy authentication failed (407): check proxy.username and proxy.password", e)
            : e;
    }

    static void shutdown(YouTube youTube) throws IOException {
        youTube.getRequestFactory().getTransport().shutdown();
    }
}
