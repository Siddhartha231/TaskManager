package com.daymark.server;

import io.sentry.KeyValueCollectionBehavior;
import io.sentry.SentryClient;
import io.sentry.SentryOptions;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;
import java.util.regex.Pattern;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SentryMonitoring.Settings.class)
class SentryMonitoring {
    private static final Pattern ENVIRONMENT = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern RELEASE = Pattern.compile("[A-Za-z0-9_.+@-]{1,200}");

    @ConfigurationProperties("daymark.monitoring")
    record Settings(boolean enabled, String dsn, String environment, String release) { }

    @Bean(destroyMethod = "close")
    SentryErrorReporter sentryErrorReporter(Settings settings) {
        if (!settings.enabled() || Boolean.getBoolean("daymark.test.disable-sentry")) {
            return new SentryErrorReporter(null);
        }
        if (!valid(settings.environment(), ENVIRONMENT) || "None".equals(settings.environment())
                || !valid(settings.release(), RELEASE) || ".".equals(settings.release())
                || "..".equals(settings.release())) {
            throw new IllegalStateException("Configure valid Sentry environment and release identifiers.");
        }
        if (settings.dsn() == null || !settings.dsn().startsWith("https://")) {
            throw new IllegalStateException("Configure a valid HTTPS Sentry DSN.");
        }
        try {
            return new SentryErrorReporter(new SentryClient(options(settings)));
        } catch (IllegalArgumentException invalidDsn) {
            // SDK parse errors can contain DSN fragments. Do not expose them during startup.
            throw new IllegalStateException("Configure a valid HTTPS Sentry DSN.");
        }
    }

    static SentryOptions options(Settings settings) {
        var options = new SentryOptions();
        options.setDsn(settings.dsn());
        options.setEnvironment(settings.environment());
        options.setRelease(settings.release());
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
        options.setAttachThreads(false);
        options.setAttachServerName(false);
        options.setSendModules(false);
        options.setEnableAutoSessionTracking(false);
        options.setSendClientReports(false);
        options.getLogs().setEnabled(false);
        options.getMetrics().setEnabled(false);
        options.setConnectionTimeoutMillis(3_000);
        options.setReadTimeoutMillis(3_000);
        options.setShutdownTimeoutMillis(7_000);
        options.setBeforeSend((event, hint) -> SentryErrorReporter.sanitize(event, hint, settings));
        return options;
    }

    private static boolean valid(String value, Pattern pattern) {
        return value != null && pattern.matcher(value).matches();
    }
}
