package io.kestra.plugin.youtube;

import com.google.api.client.auth.oauth2.BearerToken;
import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.youtube.YouTube;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractYoutubeTask extends Task {

    @Schema(
        title = "Access token",
        description = "OAuth2 bearer token used for YouTube Data API calls"
    )
    @NotNull
    @PluginProperty(group = "main", secret = true)
    @ToString.Exclude
    protected Property<String> accessToken;

    @Schema(
        title = "Application name",
        description = "Application name sent with YouTube requests; defaults to kestra-yt-plugin"
    )
    @Builder.Default
    @PluginProperty(group = "advanced")
    protected Property<String> applicationName = Property.ofValue("kestra-yt-plugin");

    @Schema(
        title = "Proxy configuration",
        description = """
            Optional proxy used for every call to Google. `proxy.type` defaults to `DIRECT`, which means no proxy: set `type: HTTP` (or `SOCKS`) together with `address` and `port`.
            `username` and `password` enable Basic authentication on an HTTP proxy; SOCKS authentication is not supported."""
    )
    @PluginProperty(group = "connection")
    protected ProxyConfiguration proxy;

    protected YouTube createYoutubeService(RunContext runContext) throws Exception {
        String renderedAccessToken = runContext.render(this.accessToken).as(String.class).orElseThrow();
        String renderedApplicationName = runContext.render(this.applicationName).as(String.class).orElse("kestra-yt-plugin");

        Credential credential = new Credential(BearerToken.authorizationHeaderAccessMethod());
        credential.setAccessToken(renderedAccessToken);

        return new YouTube.Builder(
            YoutubeHttpTransport.create(runContext, proxy),
            new GsonFactory(),
            credential
        )
            .setApplicationName(renderedApplicationName)
            .build();
    }
}
