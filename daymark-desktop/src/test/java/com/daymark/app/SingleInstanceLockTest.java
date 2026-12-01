package com.daymark.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SingleInstanceLockTest {
    private static final String HOLD_MODE = "hold-lock";
    private static final String TRY_MODE = "try-lock";

    @TempDir Path temp;

    @Test
    void rejectsSecondAcquireWhileHeldAndCleansUpOnClose() throws Exception {
        Path appData = temp.resolve("app-data");
        try (SingleInstanceLock first = SingleInstanceLock.tryAcquire(appData).orElseThrow()) {
            assertTrue(Files.exists(appData.resolve(SingleInstanceLock.LOCK_FILE_NAME)));
            assertTrue(SingleInstanceLock.tryAcquire(appData).isEmpty());
        }
        assertFalse(Files.exists(appData.resolve(SingleInstanceLock.LOCK_FILE_NAME)));
        try (SingleInstanceLock reacquired = SingleInstanceLock.tryAcquire(appData).orElseThrow()) {
            assertTrue(Files.exists(appData.resolve(SingleInstanceLock.LOCK_FILE_NAME)));
        }
    }

    @Test
    void rejectsSecondProcessWithoutTouchingDatabaseOrCredentials() throws Exception {
        Path appData = Files.createDirectory(temp.resolve("shared-profile"));
        Path dbFile = appData.resolve("daymark.db");

        // Parent holds lock; second JVM must fail to acquire and leave the profile untouched.
        try (SingleInstanceLock held = SingleInstanceLock.tryAcquire(appData).orElseThrow()) {
            assertEquals("locked", runTryChild(appData));
            assertFalse(Files.exists(dbFile));
        }

        // Now launch a first JVM that holds the lock while this JVM acts as the second launch.
        Process holder = startChild(HOLD_MODE, appData);
        try {
            try (BufferedReader stdout = new BufferedReader(
                    new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8))) {
                assertEquals("acquired", stdout.readLine());
                assertEquals(Optional.empty(), SingleInstanceLock.tryAcquire(appData));
                assertFalse(Files.exists(dbFile));
            }
            holder.getOutputStream().write('\n');
            holder.getOutputStream().flush();
            assertTrue(holder.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, holder.exitValue());
        } finally {
            if (holder.isAlive()) {
                holder.destroyForcibly();
                holder.waitFor(5, TimeUnit.SECONDS);
            }
        }

        // After the first JVM exits cleanly, acquiring succeeds again.
        assertEquals("acquired", runTryChild(appData));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected mode and app-data directory");
        }
        String mode = args[0];
        Path appData = Path.of(args[1]);
        Optional<SingleInstanceLock> lock = SingleInstanceLock.tryAcquire(appData);
        if (TRY_MODE.equals(mode)) {
            if (lock.isEmpty()) {
                System.out.println("locked");
                return;
            }
            lock.get().close();
            System.out.println("acquired");
            return;
        }
        if (HOLD_MODE.equals(mode)) {
            try (SingleInstanceLock held = lock.orElseThrow()) {
                System.out.println("acquired");
                System.out.flush();
                System.in.read();
            }
            return;
        }
        throw new IllegalArgumentException("Unknown mode: " + mode);
    }

    private static String runTryChild(Path appData) throws Exception {
        Process child = startChild(TRY_MODE, appData);
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            assertEquals(0, child.exitValue(), output);
            return output;
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static Process startChild(String mode, Path appData) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().startsWith("windows") ? "java.exe" : "java")
                .toString();
        ProcessBuilder builder = new ProcessBuilder(
                java, "-cp", absoluteClassPath(), SingleInstanceLockTest.class.getName(), mode, appData.toString());
        builder.redirectErrorStream(true);
        return builder.start();
    }

    private static String absoluteClassPath() {
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return Arrays.stream(classPath.split(Pattern.quote(File.pathSeparator)))
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString())
                .collect(Collectors.joining(File.pathSeparator));
    }
}
