package com.aireviewer.webhook;

import java.time.Duration;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Deduplicates GitHub webhook deliveries by their {@code X-GitHub-Delivery} id, so a
 * redelivered event is not reviewed twice.
 *
 * <p>A redelivery carries the id of the original, so an id may only be blocked for
 * good once its event is safely queued. {@link #claim} therefore reserves it briefly
 * (Redis {@code SETNX}), {@link #confirm} makes that permanent after queueing, and
 * {@link #release} undoes it if queueing failed. If the process dies in between, the
 * short claim simply expires.
 *
 * <p><strong>Fail-open</strong> (consistent with the review cache): if Redis is
 * unavailable, the delivery is processed — availability is preferred over strict
 * once-only delivery.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookDeduplicator {

    private static final String KEY_PREFIX = "webhook:delivery:";
    private static final String MARKER_VALUE = "1";
    private static final Duration CLAIM_TTL = Duration.ofMinutes(1);
    private static final Duration CONFIRMED_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redisTemplate;

    /**
     * Reserves a delivery id while its event is being queued.
     *
     * @param deliveryId the {@code X-GitHub-Delivery} id (may be null/blank)
     * @return {@code true} if the caller should queue the event (first time seen, no
     *         id, or Redis unavailable); {@code false} if it is a duplicate
     */
    public boolean claim(String deliveryId) {
        if (!StringUtils.hasText(deliveryId)) {
            return true;
        }
        try {
            Boolean acquired = redisTemplate.opsForValue()
                    .setIfAbsent(KEY_PREFIX + deliveryId, MARKER_VALUE, CLAIM_TTL);
            return !Boolean.FALSE.equals(acquired);
        } catch (Exception e) {
            log.warn("Redis unavailable during delivery dedup for {} ({}); processing anyway",
                    deliveryId, e.getMessage());
            return true;
        }
    }

    /**
     * Blocks redeliveries of an id whose event has been queued.
     *
     * @param deliveryId the claimed delivery id (may be null/blank)
     */
    public void confirm(String deliveryId) {
        if (!StringUtils.hasText(deliveryId)) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + deliveryId, MARKER_VALUE, CONFIRMED_TTL);
        } catch (Exception e) {
            log.warn("Could not confirm delivery {} ({})", deliveryId, e.getMessage());
        }
    }

    /**
     * Gives up a claim, so the delivery can be sent again.
     *
     * @param deliveryId the claimed delivery id (may be null/blank)
     */
    public void release(String deliveryId) {
        if (!StringUtils.hasText(deliveryId)) {
            return;
        }
        try {
            redisTemplate.delete(KEY_PREFIX + deliveryId);
        } catch (Exception e) {
            log.warn("Could not release delivery {} ({}); its claim expires in {}",
                    deliveryId, e.getMessage(), CLAIM_TTL);
        }
    }
}
