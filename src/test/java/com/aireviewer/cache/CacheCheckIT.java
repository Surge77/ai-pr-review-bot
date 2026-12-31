package com.aireviewer.cache;

import static com.aireviewer.TestData.event;
import static com.aireviewer.TestData.file;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.ReviewFeedback;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.redis.testcontainers.RedisContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.utility.DockerImageName;

/**
 * Cache behavior against a real Redis (Testcontainers): what is stored can be read
 * back, and only posted files count as posted. Requires Docker.
 */
@Tag("integration")
class CacheCheckIT {

    private static RedisContainer redis;
    private static LettuceConnectionFactory connectionFactory;
    private static CacheCheckService service;

    @BeforeAll
    static void startRedis() {
        redis = new RedisContainer(DockerImageName.parse("redis:7-alpine"));
        redis.start();

        connectionFactory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(connectionFactory);
        template.afterPropertiesSet();
        service = new CacheCheckService(template, new CacheKeyStrategy(), new ObjectMapper());
    }

    @AfterAll
    static void stopRedis() {
        connectionFactory.destroy();
        redis.stop();
    }

    @Test
    void a_file_is_posted_only_after_being_marked() {
        FileDiff modified = file("src/A.java");
        FileDiff added = file("src/New.java", "added", "@@ -0,0 +1 @@\n+new");

        assertThat(service.isPosted(event(), modified)).isFalse();
        service.markPosted(event(), List.of(modified, added));

        assertThat(service.isPosted(event(), modified)).isTrue();
        assertThat(service.isPosted(event(), added)).isTrue();
    }

    @Test
    void stored_feedback_does_not_count_as_posted() {
        FileDiff file = file("src/B.java");
        ReviewFeedback feedback = new ReviewFeedback("ok", List.of(), true);

        service.storeFeedback(event(), file, feedback);

        assertThat(service.findFeedback(event(), file)).contains(feedback);
        assertThat(service.isPosted(event(), file)).isFalse();
    }
}
