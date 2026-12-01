package com.daymark.ui;

import com.daymark.domain.TaskValidation;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.chrono.Chronology;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class DueDateEditorStateTest {

    private final Locale locale = Locale.forLanguageTag("ja-JP-u-ca-japanese");
    private final DueDateConverter converter = new DueDateConverter(locale, Chronology.ofLocale(locale));

    @Test
    void testPopupRefreshKeepsADateOutsideThePickersChronology() {
        LocalDate date = LocalDate.of(1860, 1, 1);
        assertFalse(converter.canRepresent(date));
        DueDateEditorState state = new DueDateEditorState(converter, date);

        state.beginPickerRefresh();
        state.editorTextChanged("");
        assertEquals(date, state.dateToSave());
        assertEquals("1860-01-01", state.editorText());
        state.endPickerRefresh();

        assertEquals(date, TaskValidation.checkDueDate(state.dateToSave()));
    }

    @Test
    void testOutOfRangeInputSurvivesRefreshButCanBeClearedExplicitly() {
        DueDateEditorState state = new DueDateEditorState(converter, null);
        state.editorTextChanged("0000-01-01");

        state.beginPickerRefresh();
        state.editorTextChanged("");
        state.endPickerRefresh();

        assertEquals(LocalDate.of(0, 1, 1), state.dateToSave());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TaskValidation.checkDueDate(state.dateToSave()));
        assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, error.getMessage());

        state.editorTextChanged("");
        state.beginPickerRefresh();
        state.editorTextChanged("0000-01-01");
        state.endPickerRefresh();

        assertEquals("", state.editorText());
        assertNull(state.dateToSave());
    }

    @Test
    void testChoosingADayReplacesTheOriginalDateDuringRefresh() {
        LocalDate selected = LocalDate.of(2026, 3, 14);
        DueDateEditorState state = new DueDateEditorState(converter, LocalDate.of(1860, 1, 1));

        state.beginPickerRefresh();
        state.pickerDateChanged(selected);
        state.editorTextChanged("");
        state.endPickerRefresh();

        assertEquals(converter.toString(selected), state.editorText());
        assertEquals(selected, state.dateToSave());
    }
}
