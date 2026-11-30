package com.daymark.server;

import io.sentry.IScopes;
import io.sentry.KeyValueCollectionBehavior;
import io.sentry.NoOpLogger;
import io.sentry.Sentry;
import io.sentry.SentryOptions;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SentryMonitoring.Settings.class)
class SentryMonitoring {
    private static final Pattern ENVIRONMENT = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern RELEASE = Pattern.compile("[A-Za-z0-9_.+@-]{1,200}");

    @ConfigurationProperties("daymark.monitoring")
    record Settings(boolean enabled, String dsn, String environment, String release) { }

    @Bean(destroyMethod = "")
    SentryErrorReporter sentryErrorReporter(IScopes scopes) {
        return new SentryErrorReporter(scopes.getGlobalScope().getClient());
    }

    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    Sentry.OptionsConfiguration<SentryOptions> daymarkSentryOptions(Settings settings) {
        return options -> {
            // Prevent the SDK from merging its own environment settings over Spring's configuration.
            options.setEnableExternalConfiguration(false);
            boolean enabled = settings.enabled() && settings.dsn() != null && !settings.dsn().isBlank()
                    && !Boolean.getBoolean("daymark.test.disable-sentry");
            options.setEnabled(enabled);
            if (enabled) {
                validate(settings);
                configure(options, settings);
            } else {
                options.setDsn("");
            }
        };
    }

    // Daymark's observers send without a request scope. Prevent the starter from creating one
    // or importing incoming trace baggage, even when no traces are sampled.
    @Bean
    FilterRegistrationBean<?> sentrySpringFilter() {
        return disabledFilter("sentrySpringFilter");
    }

    @Bean
    FilterRegistrationBean<?> sentryTracingFilter() {
        return disabledFilter("sentryTracingFilter");
    }

    private static FilterRegistrationBean<?> disabledFilter(String name) {
        var registration = new FilterRegistrationBean<>((request, response, chain) -> chain.doFilter(request, response));
        registration.setName(name);
        registration.setEnabled(false);
        return registration;
    }

    private static void validate(Settings settings) {
        if (!valid(settings.environment(), ENVIRONMENT) || "None".equals(settings.environment())
                || !valid(settings.release(), RELEASE) || ".".equals(settings.release())
                || "..".equals(settings.release())) {
            throw new IllegalStateException("Configure valid Sentry environment and release identifiers.");
        }
        try {
            URI dsn = URI.create(settings.dsn());
            if ("https".equals(dsn.getScheme()) && dsn.getHost() != null && dsn.getUserInfo() != null
                    && dsn.getUserInfo().matches("[A-Za-z0-9_-]+") && dsn.getQuery() == null && dsn.getFragment() == null
                    && dsn.getRawPath().matches("/(?:[A-Za-z0-9._-]+/)*[0-9]+/?")) {
                return;
            }
        } catch (IllegalArgumentException invalidDsn) {
            // URI parse errors can contain DSN fragments. Keep them out of startup logs.
        }
        throw new IllegalStateException("Configure a valid HTTPS Sentry DSN.");
    }

    static void configure(SentryOptions options, Settings settings) {
        options.setDsn(settings.dsn());
        options.setEnvironment(settings.environment());
        options.setRelease(settings.release());
        options.setLogger(NoOpLogger.getInstance());
        options.setDebug(false);
        options.setEnableUncaughtExceptionHandler(false);
        var collection = options.getDataCollection();
        collection.setUserInfo(false);
        collection.setCookies(KeyValueCollectionBehavior.off());
        collection.setUrlQueryParams(KeyValueCollectionBehavior.off());
        collection.getHttpHeaders().setRequest(KeyValueCollectionBehavior.off());
        collection.getHttpHeaders().setResponse(KeyValueCollectionBehavior.off());
        collection.setHttpBodies(Set.of());
        collection.setDatabaseQueryData(false);
        collection.setFilePaths(false);
        options.setMaxRequestBodySize(SentryOptions.RequestSize.NONE);
        options.setMaxBreadcrumbs(0);
        options.setBeforeBreadcrumb((breadcrumb, hint) -> null);
        options.setAttachThreads(false);
        options.setAttachServerName(false);
        options.setSendModules(false);
        options.setEnableAutoSessionTracking(false);
        options.setSendClientReports(false);
        options.getLogs().setEnabled(false);
        options.getMetrics().setEnabled(false);
        options.setTracesSampleRate(null);
        options.setTracesSampler(null);
        options.setTracePropagationTargets(List.of());
        options.setBeforeSendTransaction((transaction, hint) -> null);
        options.setBeforeSendFeedback((event, hint) -> null);
        options.setBeforeSendReplay((event, hint) -> null);
        options.setProfilesSampleRate(null);
        options.setProfilesSampler(null);
        options.setProfileSessionSampleRate(null);
        options.setStartProfilerOnAppStart(false);
        options.setEnableAppStartProfiling(false);
        options.setEnableSpotlight(false);
        options.setCacheDirPath(null);
        options.setConnectionTimeoutMillis(3_000);
        options.setReadTimeoutMillis(3_000);
        options.setShutdownTimeoutMillis(7_000);
        options.setBeforeSend((event, hint) -> SentryErrorReporter.isDaymarkCapture(hint)
                ? SentryErrorReporter.sanitize(event, hint, settings) : null);
    }

    private static boolean valid(String value, Pattern pattern) {
        return value != null && pattern.matcher(value).matches();
    }
}
