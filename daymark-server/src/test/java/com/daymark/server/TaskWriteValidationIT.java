package com.daymark.server;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskWriteValidationIT extends PostgresHttpTestSupport {
    private static final String HISTORICAL_CREATED_AT = "2026-02-28T09:00:00.123456789";

    @Test
    void createAppliesAllDocumentedDefaultsAndServerAssignedFields() throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        String request = json.writeValueAsString(createNode(id, HISTORICAL_CREATED_AT, "  Minimal task  "));

        MvcResult created = create(account, UUID.randomUUID(), request);
        assertEquals(201, created.getResponse().getStatus(), body(created));

        String responseBody = body(created);
        JsonNode node = json.readTree(responseBody);
        assertEquals(id.toString(), node.get("id").stringValue());
        assertEquals("Minimal task", node.get("title").stringValue());
        assertTrue(node.has("description") && node.get("description").isNull(), responseBody);
        assertTrue(node.has("due_date") && node.get("due_date").isNull(), responseBody);
        assertEquals("MEDIUM", node.get("priority").stringValue());
        assertEquals("NONE", node.get("recurrence").stringValue());
        assertFalse(node.get("done").booleanValue());
        assertEquals(HISTORICAL_CREATED_AT, node.get("created_at").stringValue());
        assertEquals(NOW.toString(), node.get("updated_at").stringValue());
        assertTrue(node.has("deleted_at") && node.get("deleted_at").isNull(), responseBody);
        assertTrue(node.get("version").isString(), responseBody);
        assertEquals("1", node.get("version").stringValue());

        String listed = body(tasks(account, null, null));
        assertEquals(List.of(node), List.of(json.readTree(listed).get("items").get(0)));
    }

    @Test
    void fullPutUpdatesAllSixEditableFields() throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = seedTask(account, HISTORICAL_CREATED_AT);

        ObjectNode putBody = fullPutNode();
        putBody.put("title", "  Updated chapter  ");
        putBody.put("description", "  Revised notes  ");
        putBody.put("due_date", "2028-02-29");
        putBody.put("priority", "HIGH");
        putBody.put("recurrence", "WEEKLY");
        putBody.put("done", true);

        MvcResult updated = update(account, id, UUID.randomUUID(), json.writeValueAsString(putBody));
        assertEquals(200, updated.getResponse().getStatus(), body(updated));

        JsonNode node = json.readTree(body(updated));
        assertEquals(id.toString(), node.get("id").stringValue());
        assertEquals("Updated chapter", node.get("title").stringValue());
        assertEquals("Revised notes", node.get("description").stringValue());
        assertEquals("2028-02-29", node.get("due_date").stringValue());
        assertEquals("HIGH", node.get("priority").stringValue());
        assertEquals("WEEKLY", node.get("recurrence").stringValue());
        assertTrue(node.get("done").booleanValue());
        assertEquals(HISTORICAL_CREATED_AT, node.get("created_at").stringValue());
        assertTrue(node.has("deleted_at") && node.get("deleted_at").isNull(), body(updated));
        assertEquals("2", node.get("version").stringValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "description", "due_date", "priority", "recurrence", "done"})
    void putRequiresAllSixEditableFields(String omittedField) throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = seedTask(account, HISTORICAL_CREATED_AT);

        ObjectNode putBody = fullPutNode();
        putBody.remove(omittedField);

        assertRejectedPut(account, id, json.writeValueAsString(putBody), omittedField, "required");
    }

    @Test
    void createAcceptsNullableOptionalFieldsAndDefaultsNullEnums() throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        ObjectNode body = createNode(id, "2026-02-28T09:00:00", "Nullable defaults");
        body.putNull("description");
        body.putNull("due_date");
        body.putNull("priority");
        body.putNull("recurrence");

        MvcResult created = create(account, UUID.randomUUID(), json.writeValueAsString(body));
        assertEquals(201, created.getResponse().getStatus(), body(created));

        JsonNode node = json.readTree(body(created));
        assertTrue(node.get("description").isNull(), body(created));
        assertTrue(node.get("due_date").isNull(), body(created));
        assertEquals("MEDIUM", node.get("priority").stringValue());
        assertEquals("NONE", node.get("recurrence").stringValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "created_at", "title", "done"})
    void createRejectsNullForNonNullableFields(String nullField) throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        ObjectNode body = createNode(id, "2026-02-28T09:00:00", "Task");
        body.putNull(nullField);

        assertRejectedCreate(account, "id".equals(nullField) ? null : id,
                json.writeValueAsString(body), nullField, "invalid_type");
    }

    @Test
    void putClearsDescriptionAndDueDateWhenSetToNull() throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        ObjectNode seed = createNode(id, HISTORICAL_CREATED_AT, "With details");
        seed.put("description", "Temporary details");
        seed.put("due_date", "2028-02-29");
        seed.put("priority", "HIGH");
        seed.put("recurrence", "MONTHLY");
        assertEquals(201, create(account, UUID.randomUUID(), json.writeValueAsString(seed)).getResponse().getStatus());

        ObjectNode clearPut = fullPutNode();
        clearPut.putNull("description");
        clearPut.putNull("due_date");
        MvcResult updated = update(account, id, UUID.randomUUID(), json.writeValueAsString(clearPut));
        assertEquals(200, updated.getResponse().getStatus(), body(updated));

        JsonNode updatedNode = json.readTree(body(updated));
        assertTrue(updatedNode.has("description") && updatedNode.get("description").isNull(), body(updated));
        assertTrue(updatedNode.has("due_date") && updatedNode.get("due_date").isNull(), body(updated));

        JsonNode listedNode = json.readTree(body(tasks(account, null, null))).get("items").get(0);
        assertTrue(listedNode.has("description") && listedNode.get("description").isNull());
        assertTrue(listedNode.has("due_date") && listedNode.get("due_date").isNull());
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "priority", "recurrence", "done"})
    void putRejectsNullForNonNullableFields(String nullField) throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = seedTask(account, HISTORICAL_CREATED_AT);

        ObjectNode putBody = fullPutNode();
        putBody.putNull(nullField);

        assertRejectedPut(account, id, json.writeValueAsString(putBody), nullField, "invalid_type");
    }

    @Test
    void putPreservesImmutableIdAndNanosecondCreatedAt() throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = seedTask(account, HISTORICAL_CREATED_AT);

        ObjectNode putBody = fullPutNode();
        putBody.put("title", "Edited title");
        MvcResult updated = update(account, id, UUID.randomUUID(), json.writeValueAsString(putBody));
        assertEquals(200, updated.getResponse().getStatus(), body(updated));

        String updatedJson = body(updated);
        assertEquals(id.toString(), JsonPath.read(updatedJson, "$.id"));
        assertEquals(HISTORICAL_CREATED_AT, JsonPath.read(updatedJson, "$.created_at"));

        String listedJson = body(tasks(account, null, null));
        assertEquals(id.toString(), JsonPath.read(listedJson, "$.items[0].id"));
        assertEquals(HISTORICAL_CREATED_AT, JsonPath.read(listedJson, "$.items[0].created_at"));
    }

    @ParameterizedTest
    @MethodSource("invalidEnumCasingCases")
    void rejectsInvalidEnumCasingOnCreateAndPut(String field, String invalidValue) throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = seedTask(account, HISTORICAL_CREATED_AT);

        UUID createId = UUID.randomUUID();
        ObjectNode createBody = createNode(createId, HISTORICAL_CREATED_AT, "Enum test");
        createBody.put(field, invalidValue);
        assertRejectedCreate(account, createId, json.writeValueAsString(createBody), field, "invalid_value");

        ObjectNode putBody = fullPutNode();
        putBody.put(field, invalidValue);
        assertRejectedPut(account, id, json.writeValueAsString(putBody), field, "invalid_value");
    }

    private static Stream<Arguments> invalidEnumCasingCases() {
        return Stream.of(
                Arguments.of("priority", "high"),
                Arguments.of("priority", "Medium"),
                Arguments.of("recurrence", "Daily"),
                Arguments.of("recurrence", "none"),
                Arguments.of("recurrence", "MONTHLY ")
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"2028-02-29", "2000-02-29", "0001-01-01", "9999-12-31"})
    void acceptsValidLeapAndBoundaryDatesOnCreateAndPut(String validDate) throws Exception {
        UUID account = UUID.randomUUID();
        UUID createdId = UUID.randomUUID();
        ObjectNode createBody = createNode(createdId, HISTORICAL_CREATED_AT, "Valid date");
        createBody.put("due_date", validDate);

        MvcResult created = create(account, UUID.randomUUID(), json.writeValueAsString(createBody));
        assertEquals(201, created.getResponse().getStatus(), body(created));
        assertEquals(validDate, JsonPath.read(body(created), "$.due_date"));

        UUID updateTarget = seedTask(account, HISTORICAL_CREATED_AT);
        ObjectNode putBody = fullPutNode();
        putBody.put("due_date", validDate);
        MvcResult updated = update(account, updateTarget, UUID.randomUUID(), json.writeValueAsString(putBody));
        assertEquals(200, updated.getResponse().getStatus(), body(updated));
        assertEquals(validDate, JsonPath.read(body(updated), "$.due_date"));
    }

    @ParameterizedTest
    @MethodSource("invalidDueDateCases")
    void rejectsInvalidAndOutOfRangeDueDatesOnCreateAndPut(String dueDate, String expectedCode) throws Exception {
        UUID account = UUID.randomUUID();
        UUID existingId = seedTask(account, HISTORICAL_CREATED_AT);

        UUID rejectedCreateId = UUID.randomUUID();
        ObjectNode createBody = createNode(rejectedCreateId, HISTORICAL_CREATED_AT, "Bad date");
        createBody.put("due_date", dueDate);
        assertRejectedCreate(account, rejectedCreateId, json.writeValueAsString(createBody), "due_date", expectedCode);

        ObjectNode putBody = fullPutNode();
        putBody.put("due_date", dueDate);
        assertRejectedPut(account, existingId, json.writeValueAsString(putBody), "due_date", expectedCode);
    }

    private static Stream<Arguments> invalidDueDateCases() {
        return Stream.of(
                Arguments.of("2027-02-29", "invalid_date"),
                Arguments.of("1900-02-29", "invalid_date"),
                Arguments.of("0000-12-31", "out_of_range"),
                Arguments.of("10000-01-01", "invalid_date"),
                Arguments.of("+10000-01-01", "invalid_date")
        );
    }

    @ParameterizedTest
    @MethodSource("disallowedWriteFields")
    void rejectsUnknownOwnerAndServerFieldsOnCreateAndPut(String field, Object value) throws Exception {
        UUID account = UUID.randomUUID();
        UUID existingId = seedTask(account, HISTORICAL_CREATED_AT);

        UUID rejectedCreateId = UUID.randomUUID();
        ObjectNode createBody = createNode(rejectedCreateId, HISTORICAL_CREATED_AT, "Unknown field");
        putJsonField(createBody, field, value);
        assertRejectedCreate(account, rejectedCreateId, json.writeValueAsString(createBody), field, "unknown_field");

        ObjectNode putBody = fullPutNode();
        putJsonField(putBody, field, value);
        assertRejectedPut(account, existingId, json.writeValueAsString(putBody), field, "unknown_field");
    }

    private static Stream<Arguments> disallowedWriteFields() {
        return Stream.of(
                Arguments.of("owner", UUID.randomUUID().toString()),
                Arguments.of("account_id", UUID.randomUUID().toString()),
                Arguments.of("user_id", UUID.randomUUID().toString()),
                Arguments.of("foo", "bar"),
                Arguments.of("version", "99"),
                Arguments.of("updated_at", "2026-12-01T00:00:00Z"),
                Arguments.of("deleted_at", "2026-12-01T00:00:00Z")
        );
    }

    @ParameterizedTest
    @MethodSource("putIdentityFields")
    void rejectsIdentityFieldsOnPutWithoutModifyingStoredTask(String field, String value) throws Exception {
        UUID account = UUID.randomUUID();
        UUID existingId = seedTask(account, HISTORICAL_CREATED_AT);

        ObjectNode putBody = fullPutNode();
        putBody.put(field, value);
        assertRejectedPut(account, existingId, json.writeValueAsString(putBody), field, "unknown_field");
    }

    private static Stream<Arguments> putIdentityFields() {
        return Stream.of(
                Arguments.of("id", UUID.randomUUID().toString()),
                Arguments.of("created_at", "2026-01-01T00:00:00")
        );
    }

    @ParameterizedTest
    @MethodSource("createSyntaxAndTitleErrors")
    void rejectsInvalidIdentityCreatedAtAndTitleOnCreate(String field, String value, String expectedCode)
            throws Exception {
        UUID account = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        ObjectNode createBody = createNode(id, HISTORICAL_CREATED_AT, "Valid");
        createBody.put(field, value);

        assertRejectedCreate(account, "id".equals(field) ? null : id,
                json.writeValueAsString(createBody), field, expectedCode);
    }

    private static Stream<Arguments> createSyntaxAndTitleErrors() {
        return Stream.of(
                Arguments.of("id", "not-a-uuid", "invalid_uuid"),
                Arguments.of("created_at", "2026-02-28T09:00:00Z", "invalid_datetime"),
                Arguments.of("title", "   ", "blank"),
                Arguments.of("title", "a".repeat(101), "too_long")
        );
    }

    private UUID seedTask(UUID account, String createdAt) throws Exception {
        UUID id = UUID.randomUUID();
        MvcResult result = create(account, UUID.randomUUID(),
                json.writeValueAsString(createNode(id, createdAt, "Seed task")));
        assertEquals(201, result.getResponse().getStatus(), body(result));
        return id;
    }

    private ObjectNode createNode(UUID id, String createdAt, String title) {
        ObjectNode node = json.createObjectNode();
        node.put("id", id.toString());
        node.put("created_at", createdAt);
        node.put("title", title);
        return node;
    }

    private ObjectNode fullPutNode() {
        ObjectNode node = json.createObjectNode();
        node.put("title", "Full PUT title");
        node.put("description", "Full PUT description");
        node.put("due_date", "2026-12-15");
        node.put("priority", "MEDIUM");
        node.put("recurrence", "NONE");
        node.put("done", false);
        return node;
    }

    private static void putJsonField(ObjectNode node, String field, Object value) {
        if (value == null) {
            node.putNull(field);
        } else if (value instanceof String text) {
            node.put(field, text);
        } else {
            throw new IllegalArgumentException("Unsupported fixture value: " + value);
        }
    }

    private void assertRejectedCreate(UUID account, UUID idOrNull, String requestBody,
                                      String expectedField, String expectedCode) throws Exception {
        long[] beforeTotals = committedTotals(account);
        MvcResult result = create(account, UUID.randomUUID(), requestBody);
        assertValidationError(result, expectedField, expectedCode);
        assertArrayEquals(beforeTotals, committedTotals(account));
        if (idOrNull != null) {
            // No account filter: an injected owner must not have received the write under some other account.
            assertEquals(0L, committedCount("SELECT count(*) FROM tasks WHERE task_id = ?", idOrNull));
        }
    }

    private void assertRejectedPut(UUID account, UUID id, String requestBody,
                                   String expectedField, String expectedCode) throws Exception {
        long[] beforeTotals = committedTotals(account);
        String beforeListing = body(tasks(account, null, null));
        MvcResult result = update(account, id, UUID.randomUUID(), requestBody);
        assertValidationError(result, expectedField, expectedCode);
        assertArrayEquals(beforeTotals, committedTotals(account));
        assertEquals(beforeListing, body(tasks(account, null, null)));
    }

    private static void assertValidationError(MvcResult result, String expectedField, String expectedCode)
            throws Exception {
        code(result, 422, "validation_failed");
        String content = body(result);
        assertEquals(List.of(expectedField), JsonPath.read(content, "$.errors[*].field"), content);
        assertEquals(List.of(expectedCode), JsonPath.read(content, "$.errors[*].code"), content);
        List<String> messages = JsonPath.read(content, "$.errors[*].message");
        assertFalse(messages.get(0).isBlank(), content);
    }
}
