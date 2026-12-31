package com.aireviewer.config;

import com.aireviewer.audit.AuditApiKeyFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the {@link AuditApiKeyFilter} for the audit API and the metrics. The
 * webhook has its own signature check, health is public, and the dashboard's data
 * is guarded on the WebSocket connection.
 */
@Configuration
public class AuditSecurityConfig {

    private static final String[] GUARDED_PATHS = {"/api/audit/*", "/actuator/metrics/*"};

    @Bean
    public FilterRegistrationBean<AuditApiKeyFilter> auditApiKeyFilter(AuditProperties properties) {
        FilterRegistrationBean<AuditApiKeyFilter> registration =
                new FilterRegistrationBean<>(new AuditApiKeyFilter(properties));
        registration.addUrlPatterns(GUARDED_PATHS);
        return registration;
    }
}
