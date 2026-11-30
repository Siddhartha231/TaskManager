package com.daymark.server;

import org.springframework.boot.context.properties.ConfigurationProperties;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

final class PageTokens {
    private static final String VERSION = "v1";
    private static final String HMAC = "HmacSHA256";
    private static final int SIGNATURE_BYTES = 32;
    private static final int UUID_BYTES = 16;
    private static final int MAX_TOKEN_LENGTH = 101;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private final String active;
    private final Map<String, SecretKeySpec> keys;

    PageTokens(Keys configuration) {
        if (configuration == null || configuration.activeKeyId() == null || configuration.keys() == null) {
            throw new IllegalArgumentException("Configure the active Daymark cursor signing key and key ring.");
        }
        Map<String, SecretKeySpec> verified = new HashMap<>();
        for (var entry : configuration.keys().entrySet()) {
            String id = entry.getKey();
            if (!KEY_ID.matcher(id).matches()) {
                throw new IllegalArgumentException("Invalid Daymark cursor signing key ID.");
            }
            verified.put(id, new SecretKeySpec(readKey(entry.getValue()), HMAC));
        }
        active = configuration.activeKeyId();
        if (!verified.containsKey(active)) {
            throw new IllegalArgumentException("The active Daymark cursor signing key is missing.");
        }
        keys = Map.copyOf(verified);
    }

    String issue(UUID account, String endpoint, UUID last) {
        byte[] boundary = ByteBuffer.allocate(UUID_BYTES)
                .putLong(last.getMostSignificantBits()).putLong(last.getLeastSignificantBits()).array();
        return encode(account, endpoint, boundary);
    }

    UUID read(String token, UUID account, String endpoint) {
        ByteBuffer boundary = decode(token, account, endpoint, UUID_BYTES);
        return new UUID(boundary.getLong(), boundary.getLong());
    }

    String issueChange(UUID account, long version) {
        if (version < 0) {
            throw new IllegalArgumentException("Change version must be nonnegative.");
        }
        return encode(account, ChangeQueryService.CHANGES_PATH,
                ByteBuffer.allocate(Long.BYTES).putLong(version).array());
    }

    long readChange(String token, UUID account) {
        long version = decode(token, account, ChangeQueryService.CHANGES_PATH, Long.BYTES).getLong();
        if (version < 0) {
            throw new InvalidPageException();
        }
        return version;
    }

    private String encode(UUID account, String endpoint, byte[] boundary) {
        byte[] payload = ByteBuffer.allocate(boundary.length + SIGNATURE_BYTES)
                .put(boundary).put(sign(active, keys.get(active), account, endpoint, boundary)).array();
        return VERSION + "." + active + "." + ENCODER.encodeToString(payload);
    }

    private ByteBuffer decode(String token, UUID account, String endpoint, int boundaryBytes) {
        if (token == null || token.length() > MAX_TOKEN_LENGTH) {
            throw new InvalidPageException();
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !VERSION.equals(parts[0])) {
            throw new InvalidPageException();
        }
        SecretKeySpec key = keys.get(parts[1]);
        if (key == null) {
            throw new InvalidPageException();
        }
        byte[] bytes;
        try {
            bytes = DECODER.decode(parts[2]);
        } catch (IllegalArgumentException ex) {
            throw new InvalidPageException();
        }
        if (bytes.length != boundaryBytes + SIGNATURE_BYTES || !ENCODER.encodeToString(bytes).equals(parts[2])) {
            throw new InvalidPageException();
        }
        byte[] boundary = Arrays.copyOf(bytes, boundaryBytes);
        byte[] signature = Arrays.copyOfRange(bytes, boundaryBytes, bytes.length);
        if (!MessageDigest.isEqual(sign(parts[1], key, account, endpoint, boundary), signature)) {
            throw new InvalidPageException();
        }
        return ByteBuffer.wrap(boundary);
    }

    private static byte[] sign(String keyId, SecretKeySpec key, UUID account, String endpoint, byte[] boundary) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(key);
            mac.update((VERSION + "\n" + keyId + "\n" + endpoint + "\n" + account + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(boundary);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Could not sign a Daymark cursor", ex);
        }
    }

    private static byte[] readKey(String encoded) {
        if (encoded != null) {
            try {
                byte[] key = DECODER.decode(encoded);
                if (key.length >= 32 && ENCODER.encodeToString(key).equals(encoded)) {
                    return key;
                }
            } catch (IllegalArgumentException ignored) {
                // Do not expose configured secret values in startup errors.
            }
        }
        throw new IllegalArgumentException("Daymark cursor keys must be unpadded Base64URL with at least 32 bytes.");
    }

    @ConfigurationProperties(prefix = "daymark.cursors")
    record Keys(String activeKeyId, Map<String, String> keys) { }

    static final class InvalidPageException extends RuntimeException { }
}
