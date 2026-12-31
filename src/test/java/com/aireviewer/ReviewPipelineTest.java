package com.aireviewer;

import static com.aireviewer.TestData.REVIEW_PROPERTIES;
import static com.aireviewer.TestData.event;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

import com.aireviewer.audit.AuditLogService;
import com.aireviewer.audit.ReviewAuditLogRepository;
import com.aireviewer.cache.CacheCheckService;
import com.aireviewer.cache.CacheKeyStrategy;
import com.aireviewer.config.GitHubProperties;
import com.aireviewer.config.LlmProperties;
import com.aireviewer.diff.DiffLineMapper;
import com.aireviewer.diff.DiffParserService;
import com.aireviewer.github.GitHubApiClient;
import com.aireviewer.github.GitHubRateLimitGuard;
import com.aireviewer.github.ReviewCommentAssembler;
import com.aireviewer.github.ReviewPublisher;
import com.aireviewer.llm.FileReviewer;
import com.aireviewer.llm.LLMReviewService;
import com.aireviewer.llm.PromptTemplateLoader;
import com.aireviewer.llm.RequestPacer;
import com.aireviewer.llm.ReviewFeedbackParser;
import com.aireviewer.llm.ReviewMetrics;
import com.aireviewer.llm.ReviewOrchestrator;
import com.aireviewer.model.FileDiff;
import com.aireviewer.model.ReviewAuditLog;
import com.aireviewer.websocket.ReviewProgressPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

/**
 * Runs the review pipeline with its real classes; only GitHub (WireMock), the model,
 * Redis, PostgreSQL, and the dashboard are stand-ins. Each test covers a failure
 * that per-class tests with mocked neighbours did not catch.
 */
class ReviewPipelineTest {

    private static final String FILES = "/repos/octo/repo/pulls/7/files";
    private static final String REVIEWS = "/repos/octo/repo/pulls/7/reviews";
    private static final String CLEAN = "{\"summary\":\"fine\",\"issues\":[],\"approved\":true}";
    private static final String CRITICAL =
            "{\"summary\":\"bad\",\"issues\":[{\"line\":2,\"severity\":\"CRITICAL\",\"comment\":\"SQL injection\"}]}";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, String> redis = new ConcurrentHashMap<>();
    private final List<String> audit = new CopyOnWriteArrayList<>();
    private final List<String> prompts = new CopyOnWriteArrayList<>();
    private WireMockServer github;

    @BeforeEach
    void startGitHub() {
        github = new WireMockServer(WireMockConfiguration.options().dynamicPort().http2PlainDisabled(true));
        github.start();
        github.stubFor(get(urlPathEqualTo(REVIEWS)).willReturn(okJson("[]")));
        githubAnswersReviewsWith(200);
    }

    @AfterEach
    void stopGitHub() {
        github.stop();
    }

    @Test
    void an_unusable_answer_is_not_reported_as_a_clean_review_and_is_retried_on_the_next_push() throws Exception {
        pullRequestContains(TestData.file("A.java"));

        pipeline(prompt -> "Sorry, I cannot help with that.").process(event("d-1"));

        assertThat(postedBodies()).singleElement().asString().doesNotContain("No issues").contains("Not reviewed");
        assertThat(audit).containsExactly("A.java=FAILED");

        pipeline(prompt -> CLEAN).process(event("d-2"));

        assertThat(postedBodies()).hasSize(2).last().asString().contains("No issues found");
    }

    @Test
    void a_partly_failed_review_names_the_files_it_did_not_cover() throws Exception {
        pullRequestContains(TestData.file("Auth.java"), TestData.file("Ok.java"));

        pipeline(prompt -> {
            if (prompt.contains("Auth.java")) {
                throw new IllegalStateException("rate limited");
            }
            return CLEAN;
        }).process(event());

        assertThat(postedBodies()).singleElement().asString().doesNotContain("✅").contains("Auth.java");
    }

    @Test
    void a_review_github_did_not_accept_is_posted_on_retry_without_a_second_llm_call() throws Exception {
        pullRequestContains(TestData.file("A.java"));
        ReviewOrchestrator pipeline = pipeline(prompt -> CRITICAL);

        githubAnswersReviewsWith(502);
        assertThatThrownBy(() -> pipeline.process(event())).isInstanceOf(HttpServerErrorException.class);
        github.resetRequests();
        githubAnswersReviewsWith(200);
        pipeline.process(event());

        assertThat(postedBodies()).hasSize(1);
        assertThat(prompts).hasSize(1);
        assertThat(audit).containsExactly("A.java=REVIEWED");
    }

    @Test
    void an_unchanged_new_file_is_reviewed_once_across_pushes() throws Exception {
        pullRequestContains(TestData.file("New.java", "added", TestData.PATCH));
        ReviewOrchestrator pipeline = pipeline(prompt -> CRITICAL);

        pipeline.process(event("d-1"));
        pipeline.process(event("d-2"));
        pipeline.process(event("d-3"));

        assertThat(postedBodies()).hasSize(1);
        assertThat(prompts).hasSize(1);
        assertThat(audit).containsExactly("New.java=REVIEWED", "New.java=SKIPPED", "New.java=SKIPPED");
    }

    @Test
    void the_model_sees_the_line_numbers_that_github_accepts() throws Exception {
        pullRequestContains(TestData.file("A.java", "modified", "@@ -40,2 +40,3 @@\n context\n+injected\n context"));

        pipeline(prompt -> prompt.contains("    41 | +injected")
                ? CRITICAL.replace("\"line\":2", "\"line\":41") : CLEAN).process(event());

        assertThat(github.findAll(postRequestedFor(urlPathEqualTo(REVIEWS))).getFirst().getBodyAsString())
                .contains("\"path\":\"A.java\",\"line\":41,\"side\":\"RIGHT\"");
    }

    private void pullRequestContains(FileDiff... files) throws Exception {
        github.stubFor(get(urlPathEqualTo(FILES)).willReturn(okJson(objectMapper.writeValueAsString(files))));
    }

    private void githubAnswersReviewsWith(int status) {
        github.stubFor(post(urlPathEqualTo(REVIEWS)).willReturn(aResponse().withStatus(status)));
    }

    private List<String> postedBodies() {
        return github.findAll(postRequestedFor(urlPathEqualTo(REVIEWS))).stream()
                .map(request -> {
                    try {
                        return objectMapper.readTree(request.getBodyAsString()).get("body").asText();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }).toList();
    }

    private ReviewOrchestrator pipeline(UnaryOperator<String> model) {
        PromptTemplateLoader promptLoader = new PromptTemplateLoader();
        ReflectionTestUtils.invokeMethod(promptLoader, "load");
        GitHubApiClient client = new GitHubApiClient(RestClient.create(github.baseUrl()),
                new GitHubRateLimitGuard(millis -> { }, Clock.systemUTC()));
        CacheCheckService cache = new CacheCheckService(inMemoryRedis(), new CacheKeyStrategy(), objectMapper);
        AuditLogService auditLog = new AuditLogService(inMemoryAudit(), objectMapper, Clock.systemUTC());
        DiffLineMapper lineMapper = new DiffLineMapper();
        DiffParserService parser = new DiffParserService(lineMapper, REVIEW_PROPERTIES);
        ReviewMetrics metrics = new ReviewMetrics(new SimpleMeterRegistry());
        LlmProperties properties = new LlmProperties(5, 4, 0);
        LLMReviewService llm = new LLMReviewService(chatClient(model), promptLoader,
                new ReviewFeedbackParser(objectMapper), properties, metrics, new RequestPacer(properties));
        return new ReviewOrchestrator(client, parser, cache, new FileReviewer(parser, llm, cache, auditLog),
                new ReviewPublisher(new ReviewCommentAssembler(lineMapper), client, cache,
                        new GitHubProperties(github.baseUrl(), "token", true)),
                auditLog, new ReviewProgressPublisher(mock(SimpMessagingTemplate.class), Clock.systemUTC()),
                REVIEW_PROPERTIES, metrics);
    }

    private ChatClient chatClient(UnaryOperator<String> model) {
        ChatClient chatClient = mock(ChatClient.class);
        when(chatClient.prompt()).thenAnswer(prompt -> {
            var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_DEEP_STUBS);
            when(request.user(anyString())).thenAnswer(user -> {
                String text = user.getArgument(0);
                prompts.add(text);
                when(request.call().content()).thenAnswer(call -> model.apply(text));
                return request;
            });
            return request;
        });
        return chatClient;
    }

    @SuppressWarnings("unchecked")
    private StringRedisTemplate inMemoryRedis() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(values.get(anyString())).thenAnswer(call -> redis.get(call.<String>getArgument(0)));
        doAnswer(call -> redis.put(call.getArgument(0), call.getArgument(1)))
                .when(values).set(anyString(), anyString(), any(Duration.class));
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        when(template.opsForValue()).thenReturn(values);
        when(template.hasKey(anyString())).thenAnswer(call -> redis.containsKey(call.<String>getArgument(0)));
        return template;
    }

    private ReviewAuditLogRepository inMemoryAudit() {
        ReviewAuditLogRepository repository = mock(ReviewAuditLogRepository.class);
        when(repository.save(any())).thenAnswer(call -> {
            ReviewAuditLog row = call.getArgument(0);
            audit.add(row.getFilePath() + "=" + row.getStatus());
            return row;
        });
        return repository;
    }
}
