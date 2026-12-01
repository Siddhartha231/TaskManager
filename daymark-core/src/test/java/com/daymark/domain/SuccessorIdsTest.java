package com.daymark.domain;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SuccessorIdsTest {

    @Test
    void matchesDocumentedUuidV5Vector() {
        UUID parent = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
        UUID expected = UUID.fromString("27c52644-98bc-5bcd-941c-6da63e68750a");

        UUID actual = SuccessorIds.forParent(parent);

        assertEquals(expected, actual);
        assertEquals(5, actual.version());
        assertEquals(2, actual.variant());
        assertEquals(actual, SuccessorIds.forParent(parent));
    }

    @Test
    void distinctParentsProduceDistinctSuccessorsAndRejectsNull() {
        UUID first = SuccessorIds.forParent(UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908"));
        UUID second = SuccessorIds.forParent(UUID.fromString("27c52644-98bc-5bcd-941c-6da63e68750a"));

        assertNotEquals(first, second);
        assertThrows(NullPointerException.class, () -> SuccessorIds.forParent(null));
    }
}
