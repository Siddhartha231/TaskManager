package com.daymark.ui;

import com.daymark.domain.TaskValidation;
import javafx.util.StringConverter;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.chrono.ChronoLocalDate;
import java.time.chrono.Chronology;
import java.time.chrono.Era;
import java.time.chrono.IsoChronology;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.DecimalStyle;
import java.time.format.FormatStyle;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.regex.Pattern;

import static java.time.temporal.ChronoField.ERA;

final class DueDateConverter extends StringConverter<LocalDate> {

    private static final Pattern ISO_DATE = Pattern.compile("[+-]?\\d{4,}-\\d{2}-\\d{2}");

    private final Chronology chronology;
    private final Era defaultEra;
    private final DateTimeFormatter display;
    private final DateTimeFormatter parser;

    DueDateConverter(Locale locale, Chronology chronology) {
        this.chronology = chronology;
        String pattern = DateTimeFormatterBuilder.getLocalizedDateTimePattern(
                FormatStyle.SHORT, null, chronology, locale);
        if (pattern.isBlank()) {
            pattern = DateTimeFormatterBuilder.getLocalizedDateTimePattern(
                    FormatStyle.SHORT, null, chronology, Locale.ROOT);
        }
        if (chronology == IsoChronology.INSTANCE) {
            pattern = pattern.replace('y', 'u');
        }
        defaultEra = chronology == IsoChronology.INSTANCE || pattern.contains("G")
                ? null : chronology.eras().getLast();
        String fullYearPattern = pattern.replaceAll("(?<!y)yy(?!y)", "yyyy").replaceAll("(?<!u)uu(?!u)", "uuuu");
        display = formatter(new DateTimeFormatterBuilder().appendPattern(fullYearPattern), locale);
        parser = formatter(new DateTimeFormatterBuilder().parseLenient().appendPattern(pattern), locale);
    }

    private DateTimeFormatter formatter(DateTimeFormatterBuilder builder, Locale locale) {
        if (defaultEra != null) {
            builder.parseDefaulting(ERA, defaultEra.getValue());
        }
        return builder.toFormatter(locale).withChronology(chronology).withDecimalStyle(DecimalStyle.of(locale))
                .withResolverStyle(ResolverStyle.STRICT);
    }

    @Override
    public String toString(LocalDate date) {
        if (date == null) {
            return "";
        }
        return needsIsoFallback(date) ? date.toString() : display.format(date);
    }

    @Override
    public LocalDate fromString(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String dateText = text.strip();
        LocalDate iso = parseIsoDate(dateText);
        if (iso != null && needsIsoFallback(iso)) {
            return iso;
        }
        try {
            // Check the displayed form first, including narrow era names such as Japanese R and H.
            return LocalDate.parse(dateText, display);
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDate.parse(dateText, parser);
            } catch (DateTimeParseException ex) {
                if (iso != null) {
                    return iso;
                }
                throw ex;
            }
        }
    }

    private static LocalDate parseIsoDate(String text) {
        if (ISO_DATE.matcher(text).matches()) {
            try {
                return LocalDate.parse(text);
            } catch (DateTimeParseException ignored) {
                // The same shape may be valid in the locale's calendar.
            }
        }
        return null;
    }

    private boolean needsIsoFallback(LocalDate date) {
        if (!TaskValidation.isSupportedDueDate(date)) {
            return true;
        }
        ChronoLocalDate localized = localizedDate(date);
        // A short pattern without an era would read a date from an earlier era as a different year.
        return localized == null || (defaultEra != null && !defaultEra.equals(localized.getEra()));
    }

    boolean canRepresent(LocalDate date) {
        return date == null || localizedDate(date) != null;
    }

    private ChronoLocalDate localizedDate(LocalDate date) {
        try {
            return chronology.date(date);
        } catch (DateTimeException ex) {
            return null;
        }
    }
}
