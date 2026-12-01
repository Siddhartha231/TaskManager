package com.daymark.ui;

import javafx.util.converter.LocalDateStringConverter;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.chrono.Chronology;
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
            Chronology chronology = Chronology.ofLocale(locale);
            DueDateConverter converter = new DueDateConverter(locale, chronology);
            for (LocalDate date : dates) {
                assertEquals(date, converter.fromString(converter.toString(date)), locale.toString());
            }

            LocalDate ordinary = LocalDate.of(2025, 3, 14);
            LocalDateStringConverter previous = new LocalDateStringConverter(FormatStyle.SHORT, locale, chronology);
            assertEquals(previous.toString(ordinary), converter.toString(ordinary));
        }
    }

    @Test
    void testThaiBuddhistDatesUseTheCalendarYearForDisplayAndInput() {
        Locale locale = Locale.forLanguageTag("th-TH-u-ca-buddhist");
        DueDateConverter converter = new DueDateConverter(locale, Chronology.ofLocale(locale));
        LocalDate ordinary = LocalDate.of(2026, 3, 14);
        LocalDate legacy = LocalDate.of(0, 1, 1);

        assertEquals(ordinary, converter.fromString("14/3/2569"));
        assertEquals("14/3/2569", converter.toString(ordinary));
        assertEquals("0000-01-01", converter.toString(legacy));
        assertEquals(legacy, converter.fromString(converter.toString(legacy)));
        for (LocalDate date : List.of(LocalDate.of(1, 1, 1), LocalDate.of(9999, 12, 31))) {
            assertEquals(date, converter.fromString(converter.toString(date)));
        }
    }

    @Test
    void testMissingLocalizedDatePatternStillPreservesTheCalendarDate() {
        Locale locale = Locale.forLanguageTag("es-DO-u-ca-buddhist");
        DueDateConverter converter = new DueDateConverter(locale, Chronology.ofLocale(locale));
        LocalDate date = LocalDate.of(2026, 3, 14);

        String text = converter.toString(date);

        assertTrue(text.contains("2569"), text);
        assertEquals(date, converter.fromString(text));
    }

    @Test
    void testJapaneseEraAndIsoFallbackBothRoundTrip() {
        Locale locale = Locale.forLanguageTag("ja-JP-u-ca-japanese");
        DueDateConverter converter = new DueDateConverter(locale, Chronology.ofLocale(locale));
        LocalDate heisei = LocalDate.of(1999, 1, 3);
        LocalDate beforeMeiji = LocalDate.of(1860, 1, 1);

        assertEquals(heisei, converter.fromString(converter.toString(heisei)));
        assertFalse(converter.canRepresent(beforeMeiji));
        assertEquals("1860-01-01", converter.toString(beforeMeiji));
        assertEquals(beforeMeiji, converter.fromString(converter.toString(beforeMeiji)));
    }

    @Test
    void testIsoFallbackPreservesDatesWhenTheLocalPatternOmitsTheirEra() {
        Locale locale = Locale.forLanguageTag("da-DK-u-ca-roc");
        DueDateConverter converter = new DueDateConverter(locale, Chronology.ofLocale(locale));
        LocalDate beforeMinguo = LocalDate.of(1860, 1, 1);
        LocalDate modern = LocalDate.of(2026, 3, 14);

        assertTrue(converter.canRepresent(beforeMinguo));
        assertEquals("1860-01-01", converter.toString(beforeMinguo));
        assertEquals(beforeMinguo, converter.fromString(converter.toString(beforeMinguo)));
        assertEquals(modern, converter.fromString(converter.toString(modern)));
    }

    @Test
    void testBlankTextClearsTheDateAndInvalidTextIsRejected() {
        DueDateConverter converter = new DueDateConverter(Locale.US, Chronology.ofLocale(Locale.US));

        assertNull(converter.fromString(" "));
        assertEquals(LocalDate.of(2026, 3, 14), converter.fromString("3/14/26"));
        assertThrows(DateTimeParseException.class, () -> converter.fromString("not a date"));
        assertThrows(DateTimeParseException.class, () -> converter.fromString("2/30/2025"));
    }
}
