package com.daymark.server;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "daymark.auth.enabled", havingValue = "true")
@EnableScheduling
class DeviceLoginConfiguration {
    @Bean
    DaymarkTokens daymarkTokens(AuthSettings settings, Clock clock) {
        return new DaymarkTokens(settings, clock);
    }

    @Bean(destroyMethod = "close")
    HttpClient githubDeviceHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Bean
    GitHubDeviceClient githubDeviceClient(HttpClient githubDeviceHttpClient, JsonMapper json, AuthSettings settings) {
        return new GitHubDeviceClient(githubDeviceHttpClient, json, settings.githubClientId());
    }

    @Bean
    DeviceLoginService deviceLoginService(GitHubDeviceClient github, AccountRepository accounts, DaymarkTokens tokens,
                                          AuthSettings settings, Clock clock, SentryErrorReporter reporter) {
        return new DeviceLoginService(github, accounts, tokens, settings, clock, reporter);
    }

    @Bean
    @Order(1)
    SecurityFilterChain deviceLoginSecurity(HttpSecurity http) throws Exception {
        var paths = PathPatternRequestMatcher.withDefaults();
        var deviceRoutes = new OrRequestMatcher(
                paths.matcher(HttpMethod.POST, DeviceLoginController.SESSIONS),
                paths.matcher(HttpMethod.POST, DeviceLoginController.POLL),
                paths.matcher(HttpMethod.DELETE, DeviceLoginController.SESSION));
        return http.securityMatcher(deviceRoutes)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // These routes have no cookie authentication and poll/cancel require explicit possession proof.
                .csrf(csrf -> csrf.ignoringRequestMatchers(deviceRoutes))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
    }
}
