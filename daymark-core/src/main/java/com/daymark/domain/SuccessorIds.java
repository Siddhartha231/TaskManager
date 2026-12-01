package com.daymark.domain;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.UUID;

/** Derives deterministic RFC 9562 UUIDv5 successor identifiers for recurring tasks. */
public final class SuccessorIds {
    public static final UUID NAMESPACE = UUID.fromString("06b42873-705a-5326-9736-67e185f60337");

    private SuccessorIds() { }

    public static UUID forParent(UUID parent) {
        Objects.requireNonNull(parent, "parent");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(ByteBuffer.allocate(16).putLong(NAMESPACE.getMostSignificantBits())
                    .putLong(NAMESPACE.getLeastSignificantBits()).array());
            byte[] bytes = digest.digest(parent.toString().getBytes(StandardCharsets.UTF_8));
            bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x50);
            bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
            ByteBuffer uuid = ByteBuffer.wrap(bytes);
            return new UUID(uuid.getLong(), uuid.getLong());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("RFC 9562 UUIDv5 requires SHA-1", ex);
        }
    }
}
