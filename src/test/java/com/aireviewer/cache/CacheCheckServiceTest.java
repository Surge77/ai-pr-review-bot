package com.aireviewer.cache;

import static com.aireviewer.TestData.event;
import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.ReviewFeedback;
import com.aireviewer.model.ReviewIssue;
import com.aireviewer.model.Severity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@ExtendWith(MockitoExtension.class)
class CacheCheckServiceTest {

    private static final ReviewFeedback FEEDBACK = new ReviewFeedback("adds a query",
            List.of(new ReviewIssue(2, Severity.CRITICAL, "SQL injection")), false);

    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOps;

    private final CacheKeyStrategy keys = new CacheKeyStrategy();
    private CacheCheckService service;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        service = new CacheCheckService(redisTemplate, keys, new ObjectMapper());
    }

    @Test
    void added_files_use_the_cache_like_any_other_file() {
        FileDiff added = file("New.java", "added", "@@ -0,0 +1 @@\n+x");
        when(redisTemplate.hasKey(keys.postedKey(event(), added))).thenReturn(true);

        assertThat(service.isPosted(event(), added)).isTrue();
    }

    @Test
    void is_not_posted_on_a_miss_or_when_redis_is_down() {
        when(redisTemplate.hasKey(anyString()))
                .thenReturn(false)
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThat(service.isPosted(event(), file("A.java"))).isFalse();
        assertThat(service.isPosted(event(), file("A.java"))).isFalse();
    }

    @Test
    void stored_feedback_can_be_read_back() {
        FileDiff file = file("A.java");
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);

        service.storeFeedback(event(), file, FEEDBACK);

        verify(valueOps).set(eq(keys.feedbackKey(event(), file)), json.capture(), eq(Duration.ofDays(7)));
        when(valueOps.get(keys.feedbackKey(event(), file))).thenReturn(json.getValue());
        assertThat(service.findFeedback(event(), file)).contains(FEEDBACK);
    }

    @Test
    void missing_or_unreadable_feedback_is_empty() {
        when(valueOps.get(anyString())).thenReturn(null, "not json");

        assertThat(service.findFeedback(event(), file("A.java"))).isEmpty();
        assertThat(service.findFeedback(event(), file("A.java"))).isEmpty();
    }

    @Test
    void mark_posted_stores_a_marker_per_file_with_seven_day_ttl() {
        FileDiff a = file("A.java");
        FileDiff b = file("B.java");

        service.markPosted(event(), List.of(a, b));

        verify(valueOps).set(keys.postedKey(event(), a), "1", Duration.ofDays(7));
        verify(valueOps).set(keys.postedKey(event(), b), "1", Duration.ofDays(7));
    }

    @Test
    void writes_fail_open_when_redis_is_down() {
        doThrow(new RedisConnectionFailureException("down"))
                .when(valueOps).set(anyString(), anyString(), any(Duration.class));

        assertThatCode(() -> {
            service.storeFeedback(event(), file("A.java"), FEEDBACK);
            service.markPosted(event(), List.of(file("A.java")));
        }).doesNotThrowAnyException();
    }
}
