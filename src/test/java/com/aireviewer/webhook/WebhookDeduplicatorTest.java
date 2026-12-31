package com.aireviewer.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@ExtendWith(MockitoExtension.class)
class WebhookDeduplicatorTest {

    private static final String DELIVERY = "d-1";
    private static final String KEY = "webhook:delivery:" + DELIVERY;

    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOps;

    private WebhookDeduplicator deduplicator;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        deduplicator = new WebhookDeduplicator(redisTemplate);
    }

    @Test
    @DisplayName("first delivery gets a short claim, a duplicate is rejected")
    void claims_once() {
        when(valueOps.setIfAbsent(KEY, "1", Duration.ofMinutes(1))).thenReturn(true, false);

        assertThat(deduplicator.claim(DELIVERY)).isTrue();
        assertThat(deduplicator.claim(DELIVERY)).isFalse();
    }

    @Test
    @DisplayName("confirming blocks the id for a day, releasing frees it")
    void confirm_and_release() {
        deduplicator.confirm(DELIVERY);
        deduplicator.release(DELIVERY);

        verify(valueOps).set(KEY, "1", Duration.ofHours(24));
        verify(redisTemplate).delete(KEY);
    }

    @Test
    @DisplayName("blank delivery id is processed without touching Redis")
    void blank_delivery_is_first() {
        assertThat(deduplicator.claim("  ")).isTrue();
        assertThat(deduplicator.claim(null)).isTrue();
        deduplicator.confirm(null);
        deduplicator.release(null);

        verifyNoInteractions(redisTemplate);
    }

    @Test
    @DisplayName("fails open: Redis errors never block or break a delivery")
    void redis_error_fails_open() {
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new IllegalStateException("redis down"));
        lenient().when(redisTemplate.delete(eq(KEY))).thenThrow(new IllegalStateException("redis down"));

        assertThat(deduplicator.claim(DELIVERY)).isTrue();
        assertThatCode(() -> deduplicator.release(DELIVERY)).doesNotThrowAnyException();
    }
}
