package com.daymark.ui;

import javafx.util.converter.LocalDateStringConverter;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.chrono.IsoChronology;
import java.time.format.DateTimeParseException;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class DueDateConverterTest {

    @Test
    void testRoundTripPreservesTheStoredYear() {
        List<LocalDate> dates = List.of(LocalDate.of(0, 1, 1), LocalDate.of(1, 1, 1),
                LocalDate.of(9999, 12, 31), LocalDate.of(2025, 3, 14),
                LocalDate.of(-1, 1, 1), LocalDate.of(10000, 1, 1));

        for (Locale locale : List.of(Locale.US, Locale.UK, Locale.FRANCE, Locale.JAPAN)) {
            DueDateConverter converter = new DueDateConverter(locale);
            for (LocalDate date : dates) {
                assertEquals(date, converter.fromString(converter.toString(date)), locale.toString());
            }

            LocalDate ordinary = LocalDate.of(2025, 3, 14);
            LocalDateStringConverter previous = new LocalDateStringConverter(FormatStyle.SHORT, locale, IsoChronology.INSTANCE);
            assertEquals(previous.toString(ordinary), converter.toString(ordinary));
        }
    }

    @Test
    void testBlankTextClearsTheDateAndInvalidTextIsRejected() {
        DueDateConverter converter = new DueDateConverter(Locale.US);

        assertNull(converter.fromString(" "));
        assertEquals(LocalDate.of(2026, 3, 14), converter.fromString("3/14/26"));
        assertThrows(DateTimeParseException.class, () -> converter.fromString("not a date"));
        assertThrows(DateTimeParseException.class, () -> converter.fromString("2/30/2025"));
    }
}
