package com.daymark.ui;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import javafx.application.Platform;
import com.daymark.auth.DeviceAuthClient;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.MenuBar;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testfx.api.FxRobot;
import org.testfx.framework.junit5.ApplicationExtension;
import org.testfx.framework.junit5.Start;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ApplicationExtension.class)
class AccountControllerTest {
    private static final String PATH = "/api/v1/auth/github/device/sessions";
    private static final String SESSION_ID = "123e4567-e89b-12d3-a456-426614174000";
    private static final String SECRET = "example-proof-for-the-synthetic-test-server";
    private static final String VERIFICATION_URI = "https://github.com/login/device";
    private static final String API_ORIGIN = "daymark.api-origin";
    private final AtomicReference<String> openedUri = new AtomicReference<>();
    private final AtomicReference<Boolean> factoryOnFxThread = new AtomicReference<>();
    private AccountController accounts;
    private HttpServer server;
    private String previousOrigin;

    @Start
    void start(Stage stage) {
        accounts = new AccountController(openedUri::set, origin -> {
            factoryOnFxThread.set(Platform.isFxApplicationThread());
            return new DeviceAuthClient(origin);
        });
        stage.setScene(new Scene(new MenuBar(accounts.menu()), 320, 80));
        stage.show();
    }

    @AfterEach
    void close(FxRobot robot) {
        try {
            robot.interact(accounts::close);
        } finally {
            if (server != null) {
                server.stop(0);
                if (previousOrigin == null) {
                    System.clearProperty(API_ORIGIN);
                } else {
                    System.setProperty(API_ORIGIN, previousOrigin);
                }
            }
        }
    }

    @Test
    void closingTheDialogDuringStartCancelsTheAttemptWhenItsProofArrives(FxRobot robot) throws Exception {
        var receivedStart = new CountDownLatch(1);
        var releaseStart = new CountDownLatch(1);
        var receivedCancel = new CountDownLatch(1);
        var cancelProof = new AtomicReference<String>();
        serve(exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (exchange.getRequestMethod().equals("DELETE") && path.equals(PATH + "/" + SESSION_ID)) {
                    cancelProof.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    exchange.sendResponseHeaders(204, -1);
                    receivedCancel.countDown();
                } else if (exchange.getRequestMethod().equals("POST") && path.equals(PATH)) {
                    receivedStart.countDown();
                    try {
                        if (!releaseStart.await(10, TimeUnit.SECONDS)) {
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    respondWithChallenge(exchange);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        try {
            robot.interact(() -> accounts.menu().getItems().get(2).fire());
            assertTrue(receivedStart.await(10, TimeUnit.SECONDS));
            assertEquals(Boolean.FALSE, factoryOnFxThread.get());
            robot.interact(() -> signInDialog().close());
            releaseStart.countDown();
            assertTrue(receivedCancel.await(10, TimeUnit.SECONDS));
            assertEquals("DeviceSession " + SECRET, cancelProof.get());
            robot.interact(() -> assertEquals("Not signed in", accounts.menu().getItems().getFirst().getText()));
            assertNull(openedUri.get());
        } finally {
            releaseStart.countDown();
        }
    }

    @Test
    void showsTheTrustedAddressAndCodeThenDisplaysTheVerifiedIdentityUntilSignOut(FxRobot robot) throws Exception {
        var challengeVisible = new CountDownLatch(1);
        var approved = new CountDownLatch(1);
        var signedIn = new CountDownLatch(1);
        var challengeSentAt = new AtomicLong();
        var pollAt = new AtomicLong();
        serve(exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (path.equals(PATH)) {
                    challengeSentAt.set(System.nanoTime());
                    respondWithChallenge(exchange);
                } else if (path.equals(PATH + "/" + SESSION_ID + "/poll")) {
                    pollAt.set(System.nanoTime());
                    try {
                        if (!approved.await(10, TimeUnit.SECONDS)) {
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    respond(exchange, 200, """
                            {"access_token":"synthetic-daymark-token","token_type":"Bearer","expires_in":900,
                             "account":{"id":"123e4567-e89b-12d3-a456-426614174001","github_login":"fixture-user"}}
                            """);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        robot.interact(() -> {
            accounts.menu().getItems().getFirst().textProperty().addListener((observable, before, after) -> {
                if ("Signed in as fixture-user".equals(after)) {
                    signedIn.countDown();
                }
            });
            accounts.menu().getItems().get(2).fire();
            signInMessage().textProperty().addListener((observable, before, after) -> {
                if (after.contains("ABCD-1234")) {
                    challengeVisible.countDown();
                }
            });
        });
        try {
            assertTrue(challengeVisible.await(15, TimeUnit.SECONDS));
            assertNull(openedUri.get());
            robot.interact(() -> {
                assertTrue(signInMessage().getText().contains(VERIFICATION_URI));
                ((Button) signInDialog().getScene().lookup("#device-open-browser")).fire();
            });
            assertEquals(VERIFICATION_URI, openedUri.get());
            approved.countDown();
            assertTrue(signedIn.await(15, TimeUnit.SECONDS));
            assertTrue(pollAt.get() - challengeSentAt.get() >= TimeUnit.SECONDS.toNanos(5));
            robot.interact(() -> {
                accounts.menu().getItems().get(3).fire();
                assertEquals("Not signed in", accounts.menu().getItems().getFirst().getText());
            });
        } finally {
            approved.countDown();
        }
    }

    private void serve(HttpHandler handler) throws IOException {
        previousOrigin = System.getProperty(API_ORIGIN);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, handler);
        System.setProperty(API_ORIGIN, "http://127.0.0.1:" + server.getAddress().getPort());
        server.start();
    }

    private static Stage signInDialog() {
        return Window.getWindows().stream().filter(Stage.class::isInstance).map(Stage.class::cast)
                .filter(stage -> "Sign in with GitHub".equals(stage.getTitle())).findFirst().orElseThrow();
    }

    private static Label signInMessage() {
        return (Label) signInDialog().getScene().lookup("#device-sign-in-message");
    }

    private static void respondWithChallenge(HttpExchange exchange) throws IOException {
        respond(exchange, 201, """
                {"session_id":"%s","session_secret":"%s","user_code":"ABCD-1234",
                 "verification_uri":"%s","expires_at":"%s","poll_after_seconds":5}
                """.formatted(SESSION_ID, SECRET, VERIFICATION_URI, Instant.now().plusSeconds(600)));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
