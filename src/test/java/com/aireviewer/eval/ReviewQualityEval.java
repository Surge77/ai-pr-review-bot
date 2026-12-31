package com.aireviewer.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import com.aireviewer.TestData;
import com.aireviewer.config.LlmConfig;
import com.aireviewer.config.LlmProperties;
import com.aireviewer.diff.DiffLineMapper;
import com.aireviewer.diff.DiffParserService;
import com.aireviewer.llm.LLMReviewService;
import com.aireviewer.llm.PromptTemplateLoader;
import com.aireviewer.llm.RequestPacer;
import com.aireviewer.llm.ReviewFeedbackParser;
import com.aireviewer.llm.ReviewMetrics;
import com.aireviewer.model.ReviewFeedback;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.client.HttpClientAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Measures how good the reviews are, using the real model, prompt, and parser on the
 * diffs in {@code src/test/resources/eval}. Costs LLM calls and varies between runs,
 * so it is not named {@code *Test} and only runs on demand:
 *
 * <pre>GROQ_API_KEY=... ./mvnw test -Dtest=ReviewQualityEval</pre>
 *
 * The report is written to {@code target/eval/report.md}.
 */
@SpringBootTest(classes = ReviewQualityEval.Config.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ReviewQualityEval {

    @Autowired private LLMReviewService reviewService;
    @Value("${spring.ai.openai.chat.options.model}") private String model;

    @Test
    void measure() throws Exception {
        List<EvalCase> cases = loadCases();
        DiffParserService parser = new DiffParserService(new DiffLineMapper(), TestData.REVIEW_PROPERTIES);
        List<Future<Optional<ReviewFeedback>>> answers = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (EvalCase evalCase : cases) {
                String diff = parser.toChunks(evalCase.file()).getFirst().content();
                answers.add(executor.submit(() -> reviewService.review(evalCase.file().filename(), diff)));
            }
        }

        EvalReport report = new EvalReport();
        for (int i = 0; i < cases.size(); i++) {
            report.add(cases.get(i), answers.get(i).resultNow());
        }
        Path file = Path.of("target", "eval", "report.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, report.markdown(model));
        System.out.println(Files.readString(file));
        assertThat(answers).as("the model answered at least once").anyMatch(answer -> answer.resultNow().isPresent());
    }

    private static List<EvalCase> loadCases() throws Exception {
        List<EvalCase> cases = new ArrayList<>();
        try (Stream<Path> files = Files.list(Path.of("src", "test", "resources", "eval"))) {
            for (Path file : files.sorted().toList()) {
                cases.add(EvalCase.parse(file.getFileName().toString().replace(".diff", ""), Files.readString(file)));
            }
        }
        return cases;
    }

    @Import({LlmConfig.class, LLMReviewService.class, PromptTemplateLoader.class, ReviewFeedbackParser.class,
            ReviewMetrics.class, RequestPacer.class, SimpleMeterRegistry.class})
    @EnableConfigurationProperties(LlmProperties.class)
    @ImportAutoConfiguration({JacksonAutoConfiguration.class, HttpClientAutoConfiguration.class,
            RestClientAutoConfiguration.class, WebClientAutoConfiguration.class, SpringAiRetryAutoConfiguration.class,
            ToolCallingAutoConfiguration.class, OpenAiChatAutoConfiguration.class, ChatClientAutoConfiguration.class})
    static class Config {
    }
}
