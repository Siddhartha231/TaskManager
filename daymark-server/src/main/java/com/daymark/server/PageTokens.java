package com.daymark.server;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

/** Tokens are valid only for this server process. */
@Component
class PageTokens {
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int UUID_BYTES = 2 * Long.BYTES;
    private static final int SIGNATURE_BYTES = 32;
    private static final int TOKEN_BYTES = UUID_BYTES + SIGNATURE_BYTES;
    private static final int TOKEN_LENGTH = TOKEN_BYTES * 4 / 3;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final byte[] key = new byte[32];

    PageTokens() {
        new SecureRandom().nextBytes(key);
    }

    String issue(UUID account, String endpoint, UUID last) {
        byte[] boundary = ByteBuffer.allocate(UUID_BYTES)
                .putLong(last.getMostSignificantBits())
                .putLong(last.getLeastSignificantBits())
                .array();
        byte[] token = ByteBuffer.allocate(TOKEN_BYTES)
                .put(boundary)
                .put(sign(account, endpoint, boundary))
                .array();
        return ENCODER.encodeToString(token);
    }

    UUID read(String token, UUID account, String endpoint) {
        if (token.length() != TOKEN_LENGTH) {
            throw new InvalidPageException();
        }
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(token);
        } catch (IllegalArgumentException ex) {
            throw new InvalidPageException();
        }
        if (bytes.length != TOKEN_BYTES || !ENCODER.encodeToString(bytes).equals(token)) {
            throw new InvalidPageException();
        }
        byte[] boundary = Arrays.copyOf(bytes, UUID_BYTES);
        byte[] signature = Arrays.copyOfRange(bytes, UUID_BYTES, TOKEN_BYTES);
        if (!MessageDigest.isEqual(sign(account, endpoint, boundary), signature)) {
            throw new InvalidPageException();
        }
        ByteBuffer uuid = ByteBuffer.wrap(boundary);
        return new UUID(uuid.getLong(), uuid.getLong());
    }

    private byte[] sign(UUID account, String endpoint, byte[] boundary) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
            mac.update(("v1\n" + endpoint + "\n" + account + "\n").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(boundary);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Could not sign task page token", ex);
        }
    }

    static final class InvalidPageException extends RuntimeException { }
}
