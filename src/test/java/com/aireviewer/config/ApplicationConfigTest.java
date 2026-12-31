package com.aireviewer.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Checks security-relevant defaults in {@code application.yml} per profile. */
class ApplicationConfigTest {

    private static ApplicationContextRunner profile(String name) {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(Config.class)
                .withPropertyValues("spring.profiles.active=" + name);
    }

    @BeforeEach
    void requires_an_unset_key() {
        // A developer's own key overrides the defaults under test.
        assumeTrue(System.getenv("AUDIT_API_KEY") == null && Files.notExists(Path.of(".env")));
    }

    @Test
    void the_well_known_audit_key_works_only_in_the_local_profile() {
        profile("local").run(context ->
                assertThat(context.getBean(AuditProperties.class).accepts("local-dev-key")).isTrue());
        profile("prod").run(context ->
                assertThat(context.getBean(AuditProperties.class).accepts("local-dev-key")).isFalse());
    }

    @EnableConfigurationProperties(AuditProperties.class)
    static class Config {
    }
}
