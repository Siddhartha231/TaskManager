package com.daymark.server;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.net.URI;
import java.security.KeyPair;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Binds the heroku profile against Heroku-style config vars, exactly as docs/HEROKU-STAGING.md names them. */
class HerokuProfileTest {
    private static final KeyPair KEYS = DaymarkTokensTest.rsaKeys();
    private static final String CURSOR_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    @Test
    void stagingConfigVarsBindToDeployedSettings() throws IOException {
        Binder binder = binder(configVars());

        assertEquals("0.0.0.0", binder.bind("server.address", String.class).get());
        assertEquals(43210, binder.bind("server.port", Integer.class).get());
        assertEquals("none", binder.bind("server.forward-headers-strategy", String.class).get());
        assertEquals(1, binder.bind("daymark.ingress", ServerConfiguration.IngressSettings.class).get().trustedHops());

        AuthSettings auth = binder.bind("daymark.auth", AuthSettings.class).get();
        assertTrue(auth.enabled());
        assertEquals(AuthSettings.Environment.DEPLOYED, auth.environment());
        assertEquals("Iv23StagingClient", auth.githubClientId());
        assertEquals(URI.create("https://daymark-staging.herokuapp.com"), auth.issuer());
        assertEquals(Set.of(176526665L, 42L), auth.allowedGithubIds());
        assertEquals("stg1", auth.activeKeyId());
        assertEquals(Set.of("stg1", "stg0"), auth.publicKeys().keySet());
        new DaymarkTokens(auth, java.time.Clock.systemUTC());

        PageTokens.Keys cursors = binder.bind("daymark.cursors", PageTokens.Keys.class).get();
        assertEquals("stg1", cursors.activeKeyId());
        UUID account = UUID.randomUUID();
        var tokens = new PageTokens(cursors);
        assertEquals(7L, tokens.readChange(tokens.issueChange(account, 7L), account));

        assertEquals(5, binder.bind("spring.datasource.hikari.maximum-pool-size", Integer.class).get());
        Map<String, String> driver = binder.bind("spring.datasource.hikari.data-source-properties",
                Bindable.mapOf(String.class, String.class)).get();
        assertEquals(Map.of("sslmode", "require", "connectTimeout", "5", "socketTimeout", "10"), driver);
    }

    @Test
    void missingAllowlistFailsClosed() throws IOException {
        Map<String, Object> vars = configVars();
        vars.remove("DAYMARK_AUTH_ALLOWEDGITHUBIDS");

        BindException failure = assertThrows(BindException.class,
                () -> binder(vars).bind("daymark.auth", AuthSettings.class));
        assertInstanceOf(IllegalArgumentException.class, rootCause(failure));
        assertEquals("Deployed Daymark requires enabled authentication and a GitHub ID allowlist.",
                rootCause(failure).getMessage());
    }

    @Test
    void plainHttpIssuerIsRejectedInDeployedMode() throws IOException {
        Map<String, Object> vars = configVars();
        vars.put("DAYMARK_AUTH_ISSUER", "http://daymark-staging.herokuapp.com");

        BindException failure = assertThrows(BindException.class,
                () -> binder(vars).bind("daymark.auth", AuthSettings.class));
        assertInstanceOf(IllegalArgumentException.class, rootCause(failure));
    }

    @Test
    void missingPortFailsStartup() throws IOException {
        Map<String, Object> vars = configVars();
        vars.remove("PORT");

        BindException failure = assertThrows(BindException.class, () -> binder(vars).bind("server.port", Integer.class));
        assertInstanceOf(IllegalArgumentException.class, rootCause(failure));
        assertTrue(rootCause(failure).getMessage().contains("PORT"));
    }

    private static Map<String, Object> configVars() {
        Base64.Encoder base64 = Base64.getEncoder();
        String publicKey = base64.encodeToString(KEYS.getPublic().getEncoded());
        Map<String, Object> vars = new HashMap<>();
        vars.put("PORT", "43210");
        vars.put("DAYMARK_AUTH_GITHUBCLIENTID", "Iv23StagingClient");
        vars.put("DAYMARK_AUTH_ISSUER", "https://daymark-staging.herokuapp.com");
        vars.put("DAYMARK_AUTH_ALLOWEDGITHUBIDS", "176526665,42");
        vars.put("DAYMARK_AUTH_ACTIVEKEYID", "stg1");
        vars.put("DAYMARK_AUTH_PRIVATEKEY", base64.encodeToString(KEYS.getPrivate().getEncoded()));
        vars.put("DAYMARK_AUTH_PUBLICKEYS_STG1", publicKey);
        vars.put("DAYMARK_AUTH_PUBLICKEYS_STG0", publicKey);
        vars.put("DAYMARK_CURSORS_ACTIVEKEYID", "stg1");
        vars.put("DAYMARK_CURSORS_KEYS_STG1", CURSOR_KEY);
        return vars;
    }

    private static Binder binder(Map<String, Object> configVars) throws IOException {
        var environment = new StandardEnvironment();
        MutablePropertySources sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, configVars));
        for (var source : new PropertiesPropertySourceLoader().load("heroku",
                new ClassPathResource("application-heroku.properties"))) {
            sources.addLast(source);
        }
        ConfigurationPropertySources.attach(environment);
        return Binder.get(environment);
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }
}
