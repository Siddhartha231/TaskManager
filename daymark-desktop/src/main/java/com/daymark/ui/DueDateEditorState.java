package com.daymark.ui;

import java.time.LocalDate;

/** Holds the editor's date and text across display refreshes by the picker skin. */
final class DueDateEditorState {

    private final DueDateConverter converter;
    private LocalDate date;
    private String editedText;
    private boolean refreshingEditor;

    DueDateEditorState(DueDateConverter converter, LocalDate date) {
        this.converter = converter;
        this.date = date;
    }

    void pickerDateChanged(LocalDate date) {
        this.date = date;
        editedText = null;
    }

    void editorTextChanged(String text) {
        if (!refreshingEditor) {
            editedText = text == null ? "" : text;
        }
    }

    void beginPickerRefresh() {
        refreshingEditor = true;
    }

    void endPickerRefresh() {
        refreshingEditor = false;
    }

    String editorText() {
        return editedText == null ? converter.toString(date) : editedText;
    }

    LocalDate dateToSave() {
        return editedText == null ? date : converter.fromString(editedText);
    }
}
