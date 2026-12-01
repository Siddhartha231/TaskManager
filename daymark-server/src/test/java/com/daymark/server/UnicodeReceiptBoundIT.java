package com.daymark.server;

import com.daymark.domain.SyncLimits;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that escaped Unicode receipts for maximum-length titles and maximum-size descriptions
 * stay within {@link SyncLimits#maxReceiptBytes(int)} on both creation and idempotent replay.
 */
class UnicodeReceiptBoundIT extends PostgresHttpTestSupport {
    @Test
    void escapedUnicodeReceiptAndReplayStayWithinSyncLimits() throws Exception {
        UUID account = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();

        // 100 UTF-16 code units: 20 BMP non-ASCII chars + 40 supplementary chars (80 code units).
        String title = "é".repeat(20) + "\ud83d\ude00".repeat(40);
        String unit = "é\ud83d\ude00";
        int unitBytes = unit.getBytes(StandardCharsets.UTF_8).length;
        int pairs = (SyncLimits.MAX_REQUEST_BYTES - 512) / unitBytes;
        String description = unit.repeat(pairs);

        ObjectNode requestNode = json.createObjectNode();
        requestNode.put("id", taskId.toString());
        requestNode.put("created_at", "2026-02-28T09:00:00");
        requestNode.put("title", title);
        requestNode.put("description", description);
        requestNode.putNull("due_date");
        requestNode.put("priority", "MEDIUM");
        requestNode.put("recurrence", "NONE");
        requestNode.put("done", false);

        String requestBody = json.writeValueAsString(requestNode);
        int requestBytes = requestBody.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(requestBytes <= SyncLimits.MAX_REQUEST_BYTES, "Request exceeded MAX_REQUEST_BYTES: " + requestBytes);
        int expectedBound = SyncLimits.maxReceiptBytes(requestBytes);

        MvcResult created = create(account, operationId, requestBody);
        assertEquals(201, created.getResponse().getStatus(), body(created));
        byte[] createdBytes = created.getResponse().getContentAsByteArray();
        assertTrue(createdBytes.length <= expectedBound,
                "201 receipt length " + createdBytes.length + " exceeded bound " + expectedBound);

        JsonNode createdJson = json.readTree(createdBytes);
        assertEquals(title, createdJson.path("title").stringValue());
        assertEquals(description, createdJson.path("description").stringValue());

        MvcResult replayed = create(account, operationId, requestBody);
        assertEquals(201, replayed.getResponse().getStatus(), body(replayed));
        byte[] replayedBytes = replayed.getResponse().getContentAsByteArray();
        assertArrayEquals(createdBytes, replayedBytes);
        assertTrue(replayedBytes.length <= expectedBound,
                "Replay receipt length " + replayedBytes.length + " exceeded bound " + expectedBound);
    }
}
