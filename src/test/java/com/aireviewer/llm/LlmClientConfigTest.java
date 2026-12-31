package com.aireviewer.llm;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.aireviewer.config.LlmConfig;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.client.HttpClientAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Sends a real HTTP request through the Spring AI client as {@code application.yml}
 * configures it, for both provider profiles.
 */
class LlmClientConfigTest {

    /** Both providers' base URLs end in a version prefix that must not be doubled. */
    private static final String BASE_PATH = "/openai/v1";
    private static final String COMPLETIONS = BASE_PATH + "/chat/completions";
    private static final String ANSWER = """
            {"id":"1","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,
             "message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}""";

    private WireMockServer provider;

    @BeforeEach
    void setUp() {
        provider = new WireMockServer(WireMockConfiguration.options().dynamicPort().http2PlainDisabled(true));
        provider.start();
    }

    @AfterEach
    void tearDown() {
        provider.stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "prod"})
    void a_rate_limited_call_is_retried(String profile) {
        provider.stubFor(post(urlPathEqualTo(COMPLETIONS)).inScenario("limit")
                .whenScenarioStateIs(Scenario.STARTED).willSetStateTo("free").willReturn(aResponse().withStatus(429)));
        provider.stubFor(post(urlPathEqualTo(COMPLETIONS)).inScenario("limit")
                .whenScenarioStateIs("free").willReturn(okJson(ANSWER)));

        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpClientAutoConfiguration.class, RestClientAutoConfiguration.class,
                        WebClientAutoConfiguration.class, SpringAiRetryAutoConfiguration.class,
                        ToolCallingAutoConfiguration.class, OpenAiChatAutoConfiguration.class,
                        ChatClientAutoConfiguration.class))
                .withUserConfiguration(LlmConfig.class)
                .withPropertyValues("spring.profiles.active=" + profile,
                        "spring.ai.openai.api-key=test",
                        "spring.ai.openai.base-url=" + provider.baseUrl() + BASE_PATH,
                        "spring.ai.retry.backoff.initial-interval=10ms")
                .run(context -> assertThat(context.getBean(ChatClient.class).prompt().user("hi").call().content())
                        .isEqualTo("hello"));

        provider.verify(2, postRequestedFor(urlPathEqualTo(COMPLETIONS)));
    }
}
