package com.daymark.server;

import io.sentry.IScopes;
import io.sentry.spring7.SentryExceptionResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.ModelAndView;

import java.io.IOException;

@Configuration(proxyBeanMethods = false)
class SentryWebConfiguration {
    private static final String REPORTED = SentryWebConfiguration.class.getName() + ".reported";

    // Observe the original exception before MVC's order-zero resolvers map it to an HTTP response.
    // Returning null preserves ApiExceptionHandler and all of Spring's existing error handling.
    @Bean
    SentryExceptionResolver sentryExceptionObserver(IScopes scopes, SentryErrorReporter reporter) {
        return new ExceptionObserver(scopes, reporter);
    }

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> sentryUnhandledExceptions(SentryErrorReporter reporter) {
        OncePerRequestFilter filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                try {
                    chain.doFilter(request, response);
                } catch (ServletException | IOException | RuntimeException failure) {
                    reportOnce(request, failure, reporter);
                    throw failure;
                }
            }
        };
        var registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    private static void reportOnce(HttpServletRequest request, Throwable failure, SentryErrorReporter reporter) {
        if (reporter.enabled() && request.getAttribute(REPORTED) == null && !SentryErrorReporter.expected(failure)) {
            request.setAttribute(REPORTED, Boolean.TRUE);
            reporter.report(failure, SentryErrorReporter.Source.HTTP);
        }
    }

    private static final class ExceptionObserver extends SentryExceptionResolver {
        private final SentryErrorReporter reporter;

        private ExceptionObserver(IScopes scopes, SentryErrorReporter reporter) {
            super(scopes, request -> null, -1);
            this.reporter = reporter;
        }

        @Override
        public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response, Object handler,
                                             Exception failure) {
            reportOnce(request, failure, reporter);
            return null;
        }
    }
}
