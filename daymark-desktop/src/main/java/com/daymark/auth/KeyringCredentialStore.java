package com.daymark.auth;

import com.github.javakeyring.BackendNotSupportedException;
import com.github.javakeyring.Keyring;
import com.github.javakeyring.PasswordAccessException;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** OS-backed CredentialStore using java-keyring (Windows Credential Manager, macOS Keychain, Secret Service). */
public final class KeyringCredentialStore implements CredentialStore {
    @FunctionalInterface
    interface KeyringFactory {
        Keyring create() throws BackendNotSupportedException;
    }

    private final KeyringFactory keyringFactory;

    public KeyringCredentialStore() {
        this(Keyring::create);
    }

    KeyringCredentialStore(KeyringFactory keyringFactory) {
        this.keyringFactory = Objects.requireNonNull(keyringFactory);
    }

    @Override
    public Optional<String> load(String origin, UUID accountId) {
        String key = CredentialStore.credentialKey(origin, accountId);
        try (Keyring keyring = open()) {
            String value = keyring.getPassword(SERVICE_NAME, key);
            return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
        } catch (PasswordAccessException accessFailure) {
            if (isNotFound(accessFailure)) {
                return Optional.empty();
            }
            throw new CredentialStoreException("Could not read credential from the OS credential store.", accessFailure);
        } catch (CredentialStoreException failure) {
            throw failure;
        } catch (Exception closeFailure) {
            throw new CredentialStoreException("Could not close the OS credential store.", closeFailure);
        }
    }

    @Override
    public void save(String origin, UUID accountId, String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new IllegalArgumentException("Refresh token must not be blank.");
        }
        String key = CredentialStore.credentialKey(origin, accountId);
        try (Keyring keyring = open()) {
            keyring.setPassword(SERVICE_NAME, key, refreshToken);
        } catch (PasswordAccessException accessFailure) {
            throw new CredentialStoreException("Could not save credential to the OS credential store.", accessFailure);
        } catch (CredentialStoreException failure) {
            throw failure;
        } catch (Exception closeFailure) {
            throw new CredentialStoreException("Could not close the OS credential store.", closeFailure);
        }
    }

    @Override
    public void delete(String origin, UUID accountId) {
        String key = CredentialStore.credentialKey(origin, accountId);
        try (Keyring keyring = open()) {
            keyring.deletePassword(SERVICE_NAME, key);
        } catch (PasswordAccessException accessFailure) {
            if (!isNotFound(accessFailure)) {
                throw new CredentialStoreException("Could not delete credential from the OS credential store.", accessFailure);
            }
        } catch (CredentialStoreException failure) {
            throw failure;
        } catch (Exception closeFailure) {
            throw new CredentialStoreException("Could not close the OS credential store.", closeFailure);
        }
    }

    private Keyring open() {
        try {
            return keyringFactory.create();
        } catch (BackendNotSupportedException unsupported) {
            throw new CredentialStoreException("OS credential store is not supported on this platform.", unsupported);
        }
    }

    private static boolean isNotFound(PasswordAccessException exception) {
        String message = exception.getMessage();
        if (message == null) {
            return false;
        }
        return "Error code 1168".equals(message)
                || "Password not Found".equals(message)
                || message.startsWith("No stored credentials match ")
                || message.startsWith("No password to delete.");
    }
}
