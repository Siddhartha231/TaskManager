package com.daymark.server;

import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.server.servlet.ConfigurableServletWebServerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({PageTokens.Keys.class, AuthSettings.class, ServerConfiguration.IngressSettings.class})
class ServerConfiguration {
    @ConfigurationProperties("daymark.ingress")
    record IngressSettings(@DefaultValue("0") int trustedHops) { }

    @Bean
    Clock serverClock() {
        return Clock.systemUTC();
    }

    @Bean
    PageTokens pageTokens(PageTokens.Keys keys) {
        return new PageTokens(keys);
    }

    @Bean
    @ConditionalOnProperty(name = "daymark.auth.enabled", havingValue = "true")
    WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> authSchemaGuard(
            ObjectProvider<FlywayMigrationInitializer> initializer, ObjectProvider<Flyway> flyway,
            ObjectProvider<JdbcClient> jdbc, @Value("${spring.flyway.enabled:true}") boolean migrate,
            @Value("${spring.flyway.validate-on-migrate:true}") boolean validateMigrations) {
        return factory -> {
            if (!migrate || !validateMigrations || initializer.getIfAvailable() == null) {
                throw new IllegalStateException("Daymark authentication requires validated Flyway migrations.");
            }
            AuthSchemaGuard.verify(flyway.getObject(), jdbc.getObject());
        };
    }

    @Bean
    WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> ingressGuard(
            AuthSettings settings, IngressSettings ingress, @Value("${server.address:}") String address,
            @Value("${server.forward-headers-strategy:}") String forwarding) {
        return factory -> {
            int trustedHops = ingress.trustedHops();
            if (trustedHops != 0 && trustedHops != 1) {
                throw new IllegalStateException("daymark.ingress.trusted-hops must be 0 or 1.");
            }
            if (trustedHops == 1 && settings.environment() != AuthSettings.Environment.DEPLOYED) {
                throw new IllegalStateException("daymark.ingress.trusted-hops=1 requires daymark.auth.environment=deployed.");
            }
            if (!"none".equalsIgnoreCase(forwarding)) {
                throw new IllegalStateException("Daymark requires server.forward-headers-strategy=none.");
            }
            if (trustedHops == 0 && !AuthSettings.loopback(address)) {
                throw new IllegalStateException("Daymark requires a loopback listener unless daymark.ingress.trusted-hops=1.");
            }
        };
    }

    @Bean
    JwtDecoder jwtDecoder(AuthSettings settings, ObjectProvider<DaymarkTokens> tokens) {
        if (settings.enabled()) {
            DaymarkTokens issuer = tokens.getIfAvailable();
            if (issuer == null) {
                throw new IllegalArgumentException("Set daymark.auth.enabled to true to enable Daymark authentication.");
            }
            return issuer.decoder();
        }
        return token -> {
            throw new BadJwtException("Token verification is not configured");
        };
    }

    @Bean
    AuthenticationEntryPoint authenticationEntryPoint(JsonMapper json) {
        return (request, response, exception) -> {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            json.writeValue(response.getOutputStream(), ApiError.UNAUTHORIZED);
        };
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, AuthenticationEntryPoint entryPoint) throws Exception {
        return http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // The API uses explicit bearer headers and does not authenticate with cookies.
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/v1/**"))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, OpenApiDocumentation.PUBLIC_RESOURCES).permitAll()
                        .requestMatchers(HttpMethod.GET, TaskController.TASKS_PATH, ChangeController.CHANGES_PATH)
                        .authenticated()
                        .requestMatchers(HttpMethod.POST, TaskController.TASKS_PATH).authenticated()
                        .requestMatchers(HttpMethod.PUT, TaskController.TASK_PATH).authenticated()
                        .requestMatchers(HttpMethod.DELETE, TaskController.TASK_PATH).authenticated()
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(entryPoint))
                .oauth2ResourceServer(oauth -> oauth
                        .authenticationEntryPoint(entryPoint)
                        .jwt(Customizer.withDefaults()))
                .build();
    }

    static UUID requireAccount(Jwt jwt) {
        if (jwt != null && jwt.getClaims().get(JwtClaimNames.SUB) instanceof String subject) {
            UUID account = TaskWrite.uuid(subject);
            if (account != null && account.toString().equals(subject)) {
                return account;
            }
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, ApiError.UNAUTHORIZED);
    }
}
