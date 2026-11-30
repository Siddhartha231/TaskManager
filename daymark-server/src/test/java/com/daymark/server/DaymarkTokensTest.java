package com.daymark.server;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DaymarkTokensTest {
    private static final String ISSUER = "https://staging.daymark.example";
    private static final Instant NOW = Instant.parse("2026-11-30T15:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final KeyPair OLD = rsaKeys();
    private static final KeyPair NEW = rsaKeys();
    private static final String SUBJECT = "c165687a-b7c8-4212-baf1-bed585a635ec";

    @Test
    void rotationAcceptsOnlyUsableTokensFromConfiguredKeysAndIssuers() {
        var old = new DaymarkTokens(settings("old", OLD, Map.of("old", encoded(OLD.getPublic()))), CLOCK);
        var overlap = new DaymarkTokens(settings("next", NEW, Map.of("old", encoded(OLD.getPublic()),
                "next", encoded(NEW.getPublic()))), CLOCK);
        var rotated = new DaymarkTokens(settings("next", NEW, Map.of("next", encoded(NEW.getPublic()))), CLOCK);
        String oldToken = old.issue(UUID.fromString(SUBJECT));
        String nextToken = overlap.issue(UUID.fromString(SUBJECT));
        assertEquals("next", overlap.decoder().decode(nextToken).getHeaders().get("kid"));
        assertEquals(SUBJECT, overlap.decoder().decode(oldToken).getSubject());
        assertEquals(SUBJECT, rotated.decoder().decode(nextToken).getSubject());
        assertThrows(JwtException.class, () -> rotated.decoder().decode(oldToken));

        var wrongEnvironment = new DaymarkTokens(new AuthSettings(true, AuthSettings.Environment.DEPLOYED,
                "client", URI.create("https://production.daymark.example"), "old", encoded(OLD.getPrivate()),
                Map.of("old", encoded(OLD.getPublic())), Set.of(101L)), CLOCK);
        assertThrows(JwtException.class, () -> wrongEnvironment.decoder().decode(oldToken));
        String[] segments = oldToken.split("\\.");
        char initial = segments[2].charAt(0);
        segments[2] = (initial == 'A' ? "B" : "A") + segments[2].substring(1);
        assertThrows(JwtException.class, () -> old.decoder().decode(String.join(".", segments)));
    }

    @Test
    void rejectsSignedTokensWithWrongClaimsOrAlgorithm() {
        var tokens = new DaymarkTokens(settings("old", OLD, Map.of("old", encoded(OLD.getPublic()))), CLOCK);
        var rsa = new RSAKey.Builder((RSAPublicKey) OLD.getPublic()).privateKey(OLD.getPrivate()).keyID("old").build();
        var signer = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(rsa)));
        var rs256 = JwsHeader.with(SignatureAlgorithm.RS256).type("JWT").keyId("old").build();
        var rs512 = JwsHeader.with(SignatureAlgorithm.RS512).type("JWT").keyId("old").build();
        assertEquals(SUBJECT, tokens.decoder().decode(sign(signer, rs256, claims().build())).getSubject());
        assertThrows(JwtException.class, () -> tokens.decoder().decode(sign(signer, rs512, claims().build())));
        for (var invalid : List.of(
                claims().issuer("https://github.com").build(),
                claims().audience(List.of(ISSUER)).build(),
                claims().audience(List.of(ISSUER + "/api/v1", "other-api")).build(),
                claims().subject("octocat").build(),
                claims().subject(SUBJECT.toUpperCase(java.util.Locale.ROOT)).build(),
                claims().notBefore(NOW.plusSeconds(31)).build(),
                claims().expiresAt(NOW.plusSeconds(901)).build(),
                claims().claims(map -> map.remove("exp")).build(),
                claims().claims(map -> map.remove("iat")).build(),
                claims().claims(map -> map.remove("nbf")).build())) {
            assertThrows(JwtException.class, () -> tokens.decoder().decode(sign(signer, rs256, invalid)));
        }
        var expired = claims().issuedAt(NOW.minusSeconds(930)).notBefore(NOW.minusSeconds(930))
                .expiresAt(NOW.minusSeconds(30)).build();
        assertThrows(JwtException.class, () -> tokens.decoder().decode(sign(signer, rs256, expired)));
    }

    @Test
    void refusesUnsafeSettingsAndInconsistentKeys() {
        assertThrows(IllegalArgumentException.class, () -> new AuthSettings(false, AuthSettings.Environment.DEPLOYED,
                null, null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new AuthSettings(true, AuthSettings.Environment.DEPLOYED,
                "client", URI.create("http://127.0.0.1:8080"), "old", null, null, Set.of(101L)));
        assertThrows(IllegalArgumentException.class, () -> new DaymarkTokens(settings("missing", OLD,
                Map.of("old", encoded(OLD.getPublic()))), CLOCK));
        assertThrows(IllegalArgumentException.class, () -> new DaymarkTokens(settings("old", NEW,
                Map.of("old", encoded(OLD.getPublic()))), CLOCK));
    }

    private static JwtClaimsSet.Builder claims() {
        return JwtClaimsSet.builder().issuer(ISSUER).audience(List.of(ISSUER + "/api/v1")).subject(SUBJECT)
                .issuedAt(NOW).notBefore(NOW).expiresAt(NOW.plusSeconds(900));
    }

    private static String sign(NimbusJwtEncoder encoder, JwsHeader headers, JwtClaimsSet claims) {
        return encoder.encode(JwtEncoderParameters.from(headers, claims)).getTokenValue();
    }

    private static AuthSettings settings(String keyId, KeyPair signer, Map<String, String> verificationKeys) {
        return new AuthSettings(true, AuthSettings.Environment.DEPLOYED, "client", URI.create(ISSUER), keyId,
                encoded(signer.getPrivate()), verificationKeys, Set.of(101L));
    }

    static KeyPair rsaKeys() {
        try {
            var rsa = KeyPairGenerator.getInstance("RSA");
            rsa.initialize(2048);
            return rsa.generateKeyPair();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static String encoded(Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }
}
