package com.daymark.ui;

import com.sun.net.httpserver.HttpServer;
import javafx.scene.Scene;
import javafx.scene.control.MenuBar;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testfx.api.FxRobot;
import org.testfx.framework.junit5.ApplicationExtension;
import org.testfx.framework.junit5.Start;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@ExtendWith(ApplicationExtension.class)
class AccountControllerTest {
    private static final String PATH = "/api/v1/auth/github/device/sessions";
    private static final String SESSION_ID = "123e4567-e89b-12d3-a456-426614174000";
    private static final String SECRET = "example-proof-for-the-synthetic-test-server";
    private AccountController accounts;

    @Start
    void start(Stage stage) {
        accounts = new AccountController(uri -> fail("The browser should only open on explicit request."));
        stage.setScene(new Scene(new MenuBar(accounts.menu()), 320, 80));
        stage.show();
    }

    @AfterEach
    void close(FxRobot robot) {
        robot.interact(accounts::close);
    }

    @Test
    void closingTheDialogDuringStartCancelsTheAttemptWhenItsProofArrives(FxRobot robot) throws Exception {
        var receivedStart = new CountDownLatch(1);
        var releaseStart = new CountDownLatch(1);
        var receivedCancel = new CountDownLatch(1);
        var cancelProof = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, exchange -> {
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
                    var response = """
                            {"session_id":"%s","session_secret":"%s","user_code":"ABCD-1234",
                             "verification_uri":"https://github.com/login/device","expires_at":"%s","poll_after_seconds":5}
                            """.formatted(SESSION_ID, SECRET, Instant.now().plusSeconds(600)).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(201, response.length);
                    exchange.getResponseBody().write(response);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        String previousOrigin = System.getProperty("daymark.api-origin");
        System.setProperty("daymark.api-origin", "http://127.0.0.1:" + server.getAddress().getPort());
        server.start();
        try {
            robot.interact(() -> accounts.menu().getItems().get(2).fire());
            assertTrue(receivedStart.await(10, TimeUnit.SECONDS));
            robot.interact(() -> Window.getWindows().stream().filter(Stage.class::isInstance).map(Stage.class::cast)
                    .filter(stage -> "Sign in with GitHub".equals(stage.getTitle())).findFirst().orElseThrow().close());
            releaseStart.countDown();
            assertTrue(receivedCancel.await(10, TimeUnit.SECONDS));
            assertEquals("DeviceSession " + SECRET, cancelProof.get());
            robot.interact(() -> assertEquals("Not signed in", accounts.menu().getItems().getFirst().getText()));
        } finally {
            releaseStart.countDown();
            server.stop(0);
            if (previousOrigin == null) {
                System.clearProperty("daymark.api-origin");
            } else {
                System.setProperty("daymark.api-origin", previousOrigin);
            }
        }
    }
}
