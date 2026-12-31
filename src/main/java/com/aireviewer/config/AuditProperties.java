package com.aireviewer.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

/**
 * Typed binding for {@code app.audit.*}.
 *
 * @param apiKey shared secret that unlocks everything showing repository or file
 *               names: the audit API, the live dashboard, and the metrics. While it
 *               is unset, all of them are closed
 */
@ConfigurationProperties(prefix = "app.audit")
public record AuditProperties(String apiKey) {

    /** Request header (HTTP and STOMP) that carries the key. */
    public static final String API_KEY_HEADER = "X-API-Key";

    /**
     * Checks a key in constant time. Fails closed when no key is configured.
     *
     * @param provided the key sent by the client, or {@code null}
     * @return {@code true} only if a key is configured and matches
     */
    public boolean accepts(String provided) {
        return StringUtils.hasText(apiKey) && StringUtils.hasText(provided)
                && MessageDigest.isEqual(apiKey.getBytes(StandardCharsets.UTF_8),
                        provided.getBytes(StandardCharsets.UTF_8));
    }
}
