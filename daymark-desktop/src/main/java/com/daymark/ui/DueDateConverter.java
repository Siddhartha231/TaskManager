package com.daymark.ui;

import javafx.util.StringConverter;

import java.time.LocalDate;
import java.time.chrono.IsoChronology;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DecimalStyle;
import java.time.format.FormatStyle;
import java.time.format.ResolverStyle;
import java.util.Locale;

import static java.time.temporal.ChronoField.YEAR;

final class DueDateConverter extends StringConverter<LocalDate> {

    private final DateTimeFormatter display;
    private final DateTimeFormatter parser;

    DueDateConverter(Locale locale) {
        String pattern = DateTimeFormatterBuilder.getLocalizedDateTimePattern(
                FormatStyle.SHORT, null, IsoChronology.INSTANCE, locale);
        String fullYearPattern = pattern.replaceAll("y+", "uuuu");
        display = DateTimeFormatter.ofPattern(fullYearPattern, locale).withDecimalStyle(DecimalStyle.of(locale));

        // Accept unpadded fields and the locale's two-digit shorthand, while checking the actual date.
        DateTimeFormatterBuilder input = new DateTimeFormatterBuilder().parseLenient();
        int yearStart = pattern.indexOf("yy");
        if (yearStart >= 0 && !pattern.contains("yyy")) {
            input.appendPattern(pattern.substring(0, yearStart))
                    .appendValueReduced(YEAR, 2, 9, 2000)
                    .appendPattern(pattern.substring(yearStart + 2));
        } else {
            input.appendPattern(fullYearPattern);
        }
        parser = input.toFormatter(locale).withDecimalStyle(display.getDecimalStyle())
                .withResolverStyle(ResolverStyle.STRICT);
    }

    @Override
    public String toString(LocalDate date) {
        return date == null ? "" : display.format(date);
    }

    @Override
    public LocalDate fromString(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        return LocalDate.parse(text.strip(), parser);
    }
}
