package com.aireviewer.github;

import static com.aireviewer.TestData.event;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import com.aireviewer.model.FileDiff;
import com.aireviewer.model.PrReview;
import com.aireviewer.model.PrReviewComment;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

/** Exercises {@link GitHubApiClient} against a WireMock-stubbed GitHub API. */
class GitHubApiClientWireMockTest {

    private static final Instant NOW = Instant.parse("2026-05-29T12:00:00Z");
    private static final String FILES_PATH = "/repos/octo/repo/pulls/7/files";
    private static final String REVIEWS_PATH = "/repos/octo/repo/pulls/7/reviews";
    private static final PrReview REVIEW = new PrReview("## review body",
            List.of(new PrReviewComment("src/Main.java", 12, "fix this")));
    private static final String FILES_JSON = """
            [
              {
                "filename": "src/Main.java",
                "status": "modified",
                "patch": "@@ -1 +1 @@\\n-old\\n+new",
                "sha": "abc123",
                "additions": 1,
                "deletions": 1,
                "blob_url": "https://github.com/octo/repo/blob/abc/src/Main.java"
              },
              {"filename": "logo.png", "status": "added", "sha": "def456", "additions": 0, "deletions": 0}
            ]
            """;

    private final List<Long> sleeps = new ArrayList<>();
    private WireMockServer server;
    private GitHubApiClient client;

    @BeforeEach
    void setUp() {
        // The JDK client would try to upgrade to HTTP/2, which WireMock's plain port mishandles.
        server = new WireMockServer(WireMockConfiguration.options().dynamicPort().http2PlainDisabled(true));
        server.start();
        client = new GitHubApiClient(RestClient.create(server.baseUrl()),
                new GitHubRateLimitGuard(sleeps::add, Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    @AfterEach
    void tearDown() {
        server.stop();
    }

    private void stubFiles(ResponseDefinitionBuilder response) {
        server.stubFor(get(urlPathEqualTo(FILES_PATH)).willReturn(response));
    }

    private void stubReviewPosts(ResponseDefinitionBuilder first, ResponseDefinitionBuilder second) {
        server.stubFor(post(urlPathEqualTo(REVIEWS_PATH)).inScenario("post")
                .whenScenarioStateIs(Scenario.STARTED).willSetStateTo("second").willReturn(first));
        server.stubFor(post(urlPathEqualTo(REVIEWS_PATH)).inScenario("post")
                .whenScenarioStateIs("second").willReturn(second));
    }

    @Test
    void fetches_and_maps_changed_files_ignoring_unknown_fields() {
        stubFiles(okJson(FILES_JSON).withHeader("X-RateLimit-Remaining", "5000"));

        List<FileDiff> files = client.fetchChangedFiles(event());

        assertThat(files).hasSize(2);
        assertThat(files.getFirst())
                .isEqualTo(new FileDiff("src/Main.java", "modified", "@@ -1 +1 @@\n-old\n+new", "abc123", 1, 1));
        assertThat(files.get(1).patch()).isNull(); // binary file, no patch
        assertThat(sleeps).isEmpty();
    }

    @Test
    void follows_pagination_until_the_last_page() {
        server.stubFor(get(urlPathEqualTo(FILES_PATH)).withQueryParam("page", equalTo("1"))
                .willReturn(okJson("[{\"filename\":\"a\"}]")
                        .withHeader("Link", "<https://api.github.com/x?page=2>; rel=\"next\"")));
        server.stubFor(get(urlPathEqualTo(FILES_PATH)).withQueryParam("page", equalTo("2"))
                .willReturn(okJson("[{\"filename\":\"b\"}]")
                        .withHeader("Link", "<https://api.github.com/x?page=1>; rel=\"prev\"")));

        assertThat(client.fetchChangedFiles(event())).extracting(FileDiff::filename).containsExactly("a", "b");
    }

    @Test
    void waits_for_the_reset_when_quota_is_low() {
        stubFiles(okJson(FILES_JSON).withHeader("X-RateLimit-Remaining", "5")
                .withHeader("X-RateLimit-Reset", String.valueOf(NOW.getEpochSecond() + 2)));

        client.fetchChangedFiles(event());

        assertThat(sleeps).containsExactly(2_000L);
    }

    @Test
    void retries_after_the_advised_wait_when_rate_limited() {
        stubReviewPosts(aResponse().withStatus(403).withHeader("Retry-After", "7"), okJson("{}"));

        client.postReview(event(), REVIEW);

        assertThat(sleeps).containsExactly(7_000L);
        server.verify(2, postRequestedFor(urlPathEqualTo(REVIEWS_PATH)));
    }

    @Test
    void gives_up_at_once_when_the_rate_limit_lasts_too_long() {
        stubFiles(aResponse().withStatus(429).withHeader("Retry-After", "3600"));

        assertThatThrownBy(() -> client.fetchChangedFiles(event()))
                .isInstanceOf(HttpClientErrorException.TooManyRequests.class);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void does_not_retry_a_403_that_is_a_permission_problem() {
        stubFiles(aResponse().withStatus(403).withBody("Resource not accessible by personal access token"));

        assertThatThrownBy(() -> client.fetchChangedFiles(event()))
                .isInstanceOf(HttpClientErrorException.Forbidden.class);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void posts_review_anchored_to_the_head_commit() {
        server.stubFor(post(urlPathEqualTo(REVIEWS_PATH)).willReturn(okJson("{\"id\": 1}")));

        client.postReview(event(), REVIEW);

        server.verify(postRequestedFor(urlPathEqualTo(REVIEWS_PATH))
                .withRequestBody(matchingJsonPath("$.commit_id", equalTo("headsha")))
                .withRequestBody(matchingJsonPath("$.event", equalTo("COMMENT")))
                .withRequestBody(matchingJsonPath("$.comments[0].path", equalTo("src/Main.java")))
                .withRequestBody(matchingJsonPath("$.comments[0].line", equalTo("12")))
                .withRequestBody(matchingJsonPath("$.comments[0].side", equalTo("RIGHT"))));
    }

    @Test
    void rejected_inline_comments_are_posted_in_the_body_instead() {
        stubReviewPosts(aResponse().withStatus(422), okJson("{}"));

        client.postReview(event(), REVIEW);

        server.verify(postRequestedFor(urlPathEqualTo(REVIEWS_PATH))
                .withRequestBody(matchingJsonPath("$.commit_id", absent()))
                .withRequestBody(matchingJsonPath("$[?(@.comments.size() == 0)]"))
                .withRequestBody(matchingJsonPath("$.body", containing("`src/Main.java:12` fix this"))));
    }

    @Test
    void a_failed_post_is_reported_to_the_caller() {
        server.stubFor(post(urlPathEqualTo(REVIEWS_PATH)).willReturn(aResponse().withStatus(502)));

        assertThatThrownBy(() -> client.postReview(event(), REVIEW))
                .isInstanceOf(HttpServerErrorException.BadGateway.class);
    }

    @Test
    void finds_a_marker_in_existing_reviews() {
        server.stubFor(get(urlPathEqualTo(REVIEWS_PATH))
                .willReturn(okJson("[{\"body\":null},{\"body\":\"<!-- marker-1 -->\\nreview\"}]")));

        assertThat(client.hasReviewContaining(event(), "marker-1")).isTrue();
        assertThat(client.hasReviewContaining(event(), "marker-2")).isFalse();
    }
}
