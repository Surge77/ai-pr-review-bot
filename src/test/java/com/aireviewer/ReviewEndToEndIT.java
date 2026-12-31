package com.aireviewer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.aireviewer.config.AuditProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.redis.testcontainers.RedisContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The whole application, from a signed webhook to the review posted on GitHub, with
 * real Kafka, Redis, and PostgreSQL. Only GitHub and the LLM provider are stubbed, at
 * the HTTP level. Requires Docker.
 */
@Tag("integration")
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.webhook.secret=" + ReviewEndToEndIT.SECRET, "app.audit.api-key=" + ReviewEndToEndIT.KEY,
        "app.github.token=test-token", "app.kafka.retry-interval=100ms", "spring.ai.openai.api-key=test-key"})
class ReviewEndToEndIT {

    static final String SECRET = "webhook-secret";
    static final String KEY = "dashboard-key";
    private static final String COMPLETIONS = "/llm/chat/completions";
    private static final Duration PATIENCE = Duration.ofSeconds(30);

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:15-alpine"));

    @Container
    @ServiceConnection
    static KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:3.8.1"));

    @Container
    static RedisContainer redis = new RedisContainer(DockerImageName.parse("redis:7-alpine"));

    private static final WireMockServer INTERNET =
            new WireMockServer(WireMockConfiguration.options().dynamicPort().http2PlainDisabled(true));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        INTERNET.start();
        registry.add("app.github.api-base-url", INTERNET::baseUrl);
        registry.add("spring.ai.openai.base-url", () -> INTERNET.baseUrl() + "/llm");
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @LocalServerPort private int port;
    @Autowired private TestRestTemplate http;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void resetInternet() {
        INTERNET.resetAll();
    }

    @AfterAll
    static void stopInternet() {
        INTERNET.stop();
    }

    @Test
    void a_webhook_leads_to_one_review_even_if_github_fails_first_and_an_unchanged_push_to_none() throws Exception {
        pullRequest(1);
        modelFinds(42, "SQL injection");
        String reviews = "/repos/octo/repo/pulls/1/reviews";
        INTERNET.stubFor(post(urlPathEqualTo(reviews)).inScenario("outage")
                .whenScenarioStateIs(Scenario.STARTED).willSetStateTo("over").willReturn(aResponse().withStatus(502)));
        INTERNET.stubFor(post(urlPathEqualTo(reviews)).inScenario("outage")
                .whenScenarioStateIs("over").willReturn(okJson("{}")));

        assertThat(deliver(1, "delivery-1")).isEqualTo("accepted");
        await().atMost(PATIENCE).until(() -> count(reviews) == 2); // the failed attempt and its retry
        assertThat(count(COMPLETIONS)).isEqualTo(1);
        JsonNode comment = objectMapper.readTree(INTERNET.findAll(postRequestedFor(urlPathEqualTo(reviews)))
                .getLast().getBodyAsString()).at("/comments/0");
        assertThat(comment.get("path").asText()).isEqualTo("src/UserDao.java");
        assertThat(comment.get("line").asInt()).isEqualTo(42);
        assertThat(comment.get("body").asText()).contains("SQL injection");

        assertThat(deliver(1, "delivery-1")).isEqualTo("duplicate");
        assertThat(deliver(1, "delivery-2")).isEqualTo("accepted");
        await().atMost(PATIENCE).until(() -> statuses(1).contains("SKIPPED"));

        assertThat(count(reviews)).isEqualTo(2);
        assertThat(count(COMPLETIONS)).isEqualTo(1);
        assertThat(statuses(1)).containsExactlyInAnyOrder("REVIEWED", "SKIPPED");
    }

    @Test
    void the_dashboard_streams_progress_only_to_clients_with_the_key() throws Exception {
        pullRequest(2);
        modelFinds(42, "SQL injection");
        INTERNET.stubFor(post(urlPathEqualTo("/repos/octo/repo/pulls/2/reviews")).willReturn(okJson("{}")));

        try (DashboardClient stranger = new DashboardClient(port, "wrong");
                DashboardClient owner = new DashboardClient(port, KEY)) {
            await().atMost(PATIENCE).until(stranger::isRefused);
            await().atMost(PATIENCE).until(owner::isSubscribed);

            deliver(2, "delivery-3");

            await().atMost(PATIENCE).until(() -> owner.stages().contains("COMPLETED"));
            assertThat(owner.stages()).contains("STARTED", "FILE_REVIEWED");
            assertThat(stranger.stages()).isEmpty();
        }
    }

    @Test
    void token_usage_and_review_outcomes_are_available_as_metrics() throws Exception {
        pullRequest(3);
        modelFinds(42, "SQL injection");
        INTERNET.stubFor(post(urlPathEqualTo("/repos/octo/repo/pulls/3/reviews")).willReturn(okJson("{}")));

        deliver(3, "delivery-4");
        await().atMost(PATIENCE).until(() -> !statuses(3).isEmpty() && count("/repos/octo/repo/pulls/3/reviews") == 1);

        await().atMost(PATIENCE).untilAsserted(() -> {
            assertThat(metric("review.files?tag=outcome:reviewed")).isPositive();
            assertThat(metric("review.duration")).isPositive();
            assertThat(metric("gen_ai.client.token.usage?tag=gen_ai.token.type:total")).isPositive();
        });
    }

    private void pullRequest(int number) throws Exception {
        String pull = "/repos/octo/repo/pulls/" + number;
        INTERNET.stubFor(get(urlPathEqualTo(pull + "/files")).willReturn(okJson(objectMapper.writeValueAsString(
                List.of(Map.of("filename", "src/UserDao.java", "status", "added", "sha", "blob-" + number,
                        "additions", 1, "deletions", 0, "patch", "@@ -41,2 +41,3 @@\n class\n+query\n end"))))));
        INTERNET.stubFor(get(urlPathEqualTo(pull + "/reviews")).willReturn(okJson("[]")));
    }

    private void modelFinds(int line, String comment) throws Exception {
        String feedback = objectMapper.writeValueAsString(Map.of("summary", "Adds a query", "approved", false,
                "issues", List.of(Map.of("line", line, "severity", "CRITICAL", "comment", comment))));
        INTERNET.stubFor(post(urlPathEqualTo(COMPLETIONS)).willReturn(okJson(objectMapper.writeValueAsString(Map.of(
                "id", "1", "object", "chat.completion", "created", 1, "model", "test-model",
                "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                        "message", Map.of("role", "assistant", "content", feedback))),
                "usage", Map.of("prompt_tokens", 100, "completion_tokens", 20, "total_tokens", 120))))));
    }

    private String deliver(int number, String deliveryId) throws Exception {
        String payload = objectMapper.writeValueAsString(Map.of("action", "opened", "number", number,
                "pull_request", Map.of("number", number, "html_url", "https://example.test/" + number,
                        "head", Map.of("sha", "head"), "base", Map.of("sha", "base"), "user", Map.of("login", "octo")),
                "repository", Map.of("name", "repo", "full_name", "octo/repo", "owner", Map.of("login", "octo")),
                "sender", Map.of("login", "octo")));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-GitHub-Event", "pull_request");
        headers.set("X-GitHub-Delivery", deliveryId);
        headers.set("X-Hub-Signature-256", "sha256="
                + HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8))));
        return http.postForObject("/api/webhooks/github", new HttpEntity<>(payload, headers), JsonNode.class)
                .path("status").asText();
    }

    private static int count(String path) {
        return INTERNET.findAll(postRequestedFor(urlPathEqualTo(path))).size();
    }

    private List<String> statuses(int number) {
        return getWithKey("/api/audit/reviews?repo=octo/repo&pr=" + number).findValuesAsText("status");
    }

    private double metric(String nameAndTag) {
        return getWithKey("/actuator/metrics/" + nameAndTag).at("/measurements/0/value").asDouble();
    }

    private JsonNode getWithKey(String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(AuditProperties.API_KEY_HEADER, KEY);
        return http.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class).getBody();
    }
}
