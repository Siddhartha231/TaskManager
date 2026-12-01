package com.daymark.auth;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CredentialStoreTest {
    private static final UUID ACCOUNT_A = UUID.fromString("123e4567-e89b-12d3-a456-426614174001");
    private static final UUID ACCOUNT_B = UUID.fromString("123e4567-e89b-12d3-a456-426614174002");

    @Test
    void normalizesOriginAndFormatsKeyWithServiceNameConstant() {
        assertEquals("Daymark", CredentialStore.SERVICE_NAME);
        assertEquals("https://api.daymark.example|" + ACCOUNT_A,
                CredentialStore.credentialKey("HTTPS://API.Daymark.Example:443", ACCOUNT_A));
        assertEquals("http://127.0.0.1:8080|" + ACCOUNT_A,
                CredentialStore.credentialKey("HTTP://127.0.0.1:8080", ACCOUNT_A));
        assertEquals("http://127.0.0.1|" + ACCOUNT_A,
                CredentialStore.credentialKey("http://127.0.0.1:80", ACCOUNT_A));
        assertEquals("http://[::1]:8080|" + ACCOUNT_A,
                CredentialStore.credentialKey("http://[::1]:8080", ACCOUNT_A));

        assertThrows(IllegalArgumentException.class,
                () -> CredentialStore.credentialKey("http://localhost:8080", ACCOUNT_A));
        assertThrows(IllegalArgumentException.class,
                () -> CredentialStore.credentialKey("https://api.daymark.example/path", ACCOUNT_A));
    }

    @Test
    void inMemoryStoreSavesLoadsOverwritesAndDeletesPerOriginAndAccount() {
        InMemoryCredentialStore store = new InMemoryCredentialStore();
        String origin = "https://API.Daymark.Example";
        String normalized = "https://api.daymark.example:443";

        assertEquals(Optional.empty(), store.load(origin, ACCOUNT_A));

        store.save(origin, ACCOUNT_A, "grant-1");
        store.save(origin, ACCOUNT_B, "grant-b");
        assertEquals(Optional.of("grant-1"), store.load(normalized, ACCOUNT_A));
        assertEquals(Optional.of("grant-b"), store.load(normalized, ACCOUNT_B));

        store.save(normalized, ACCOUNT_A, "grant-2");
        assertEquals(Optional.of("grant-2"), store.load(origin, ACCOUNT_A));

        store.delete(origin, ACCOUNT_A);
        assertEquals(Optional.empty(), store.load(origin, ACCOUNT_A));
        assertTrue(store.load(origin, ACCOUNT_B).isPresent());

        // Deleting an absent entry is a no-op.
        store.delete(origin, ACCOUNT_A);
        assertTrue(store.deleteIfMatches(origin, ACCOUNT_A, "any"));

        // deleteIfMatches removes only when the stored grant matches.
        store.save(origin, ACCOUNT_A, "grant-3");
        assertFalse(store.deleteIfMatches(origin, ACCOUNT_A, "stale-grant"));
        assertEquals(Optional.of("grant-3"), store.load(origin, ACCOUNT_A));
        assertTrue(store.deleteIfMatches(origin, ACCOUNT_A, "grant-3"));
        assertEquals(Optional.empty(), store.load(origin, ACCOUNT_A));

        assertThrows(IllegalArgumentException.class, () -> store.save(origin, ACCOUNT_A, " "));
        assertThrows(IllegalArgumentException.class, () -> store.save(origin, ACCOUNT_A, null));
    }
}
