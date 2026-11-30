package com.daymark.server;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

final class DaymarkTokens {
    static final Duration LIFETIME = Duration.ofMinutes(15);
    private static final Duration SKEW = Duration.ofSeconds(30);
    private static final SignatureAlgorithm ALGORITHM = SignatureAlgorithm.RS256;
    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private final Clock clock;
    private final String issuer;
    private final String audience;
    private final String activeKey;
    private final JwtDecoder decoder;
    private final JwtEncoder encoder;

    DaymarkTokens(AuthSettings settings, Clock clock) {
        this.clock = clock;
        issuer = settings.issuer().toString();
        audience = issuer + "/api/v1";
        activeKey = settings.activeKeyId();
        var verificationKeys = new HashMap<String, RSAKey>();
        try {
            var factory = KeyFactory.getInstance("RSA");
            for (var configuredKey : settings.publicKeys().entrySet()) {
                String id = configuredKey.getKey();
                var spec = new X509EncodedKeySpec(Base64.getDecoder().decode(configuredKey.getValue()));
                var key = factory.generatePublic(spec);
                if (!KEY_ID.matcher(id).matches() || !(key instanceof RSAPublicKey rsa)
                        || rsa.getModulus().bitLength() < 2048) {
                    throw invalidKeys();
                }
                verificationKeys.put(id, new RSAKey.Builder(rsa).keyID(id).build());
            }
            RSAKey active = verificationKeys.get(activeKey);
            if (active == null || settings.privateKey() == null) {
                throw invalidKeys();
            }
            var spec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(settings.privateKey()));
            if (!(factory.generatePrivate(spec) instanceof RSAPrivateCrtKey signingKey)
                    || !signingKey.getModulus().equals(active.getModulus().decodeToBigInteger())
                    || !signingKey.getPublicExponent().equals(active.getPublicExponent().decodeToBigInteger())) {
                throw invalidKeys();
            }
            var signer = new RSAKey.Builder(active).privateKey(signingKey).build();
            encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(signer)));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            // Parsing errors can contain fragments of sensitive configuration values.
            throw invalidKeys();
        }

        var trustedKeys = new ImmutableJWKSet<>(new JWKSet(List.copyOf(verificationKeys.values())));
        var verifier = NimbusJwtDecoder.withJwkSource(trustedKeys).jwsAlgorithm(ALGORITHM).build();
        verifier.setJwtValidator(jwt -> {
            if (jwt.getHeaders().get("kid") instanceof String id && verificationKeys.containsKey(id)
                    && validClaims(jwt)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        });
        decoder = verifier;
        // Verify a sign/verify round trip before accepting any requests.
        decoder.decode(issue(new UUID(0, 0)));
    }

    JwtDecoder decoder() {
        return decoder;
    }

    String issue(UUID account) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var claims = JwtClaimsSet.builder().issuer(issuer).audience(List.of(audience)).subject(account.toString())
                .issuedAt(now).notBefore(now).expiresAt(now.plus(LIFETIME)).build();
        var header = JwsHeader.with(ALGORITHM).type("JWT").keyId(activeKey).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    private boolean validClaims(Jwt jwt) {
        if (!issuer.equals(jwt.getClaims().get("iss")) || !List.of(audience).equals(jwt.getAudience())
                || !(jwt.getClaims().get("sub") instanceof String subject)) {
            return false;
        }
        UUID account = TaskWrite.uuid(subject);
        Instant issued = jwt.getIssuedAt();
        Instant before = jwt.getNotBefore();
        Instant expires = jwt.getExpiresAt();
        Instant now = clock.instant();
        return account != null && account.toString().equals(subject)
                && issued != null && before != null && expires != null
                && !issued.isAfter(before) && before.isBefore(expires)
                && !issued.isAfter(now.plus(SKEW)) && !before.isAfter(now.plus(SKEW))
                && expires.isAfter(now.minus(SKEW)) && Duration.between(issued, expires).compareTo(LIFETIME) <= 0;
    }

    private static IllegalArgumentException invalidKeys() {
        return new IllegalArgumentException("Configure a matching Daymark RSA signing key and verification key ring.");
    }
}
