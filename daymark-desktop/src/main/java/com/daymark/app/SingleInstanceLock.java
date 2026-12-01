package com.daymark.app;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Holds an OS file lock in the app-data directory so only one desktop instance runs per profile. */
public final class SingleInstanceLock implements AutoCloseable {
    public static final String LOCK_FILE_NAME = "daymark.lock";

    private final Path lockFile;
    private final FileChannel channel;
    private final FileLock lock;
    private final AtomicBoolean closed = new AtomicBoolean();

    private SingleInstanceLock(Path lockFile, FileChannel channel, FileLock lock) {
        this.lockFile = lockFile;
        this.channel = channel;
        this.lock = lock;
    }

    public static Optional<SingleInstanceLock> tryAcquire(Path appDataDirectory) throws IOException {
        Objects.requireNonNull(appDataDirectory, "appDataDirectory");
        Path dir = appDataDirectory.toAbsolutePath().normalize();
        Files.createDirectories(dir);
        Path lockFile = dir.resolve(LOCK_FILE_NAME);
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException alreadyHeldInJvm) {
            closeQuietly(channel);
            return Optional.empty();
        } catch (IOException | RuntimeException failure) {
            closeQuietly(channel, failure);
            throw failure;
        }
        if (lock == null) {
            closeQuietly(channel);
            return Optional.empty();
        }
        return Optional.of(new SingleInstanceLock(lockFile, channel, lock));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } catch (IOException ignored) {
            // Closing the channel below releases the lock as well.
        } finally {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Best effort on shutdown.
            }
            try {
                Files.deleteIfExists(lockFile);
            } catch (IOException ignored) {
                // Another process may already hold or recreate the lock file.
            }
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // Best effort when lock was not acquired.
        }
    }

    private static void closeQuietly(FileChannel channel, Throwable primary) {
        try {
            channel.close();
        } catch (IOException closeFailure) {
            primary.addSuppressed(closeFailure);
        }
    }
}
