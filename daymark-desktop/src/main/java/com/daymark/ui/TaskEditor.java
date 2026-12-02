package com.daymark.ui;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.GridPane;
import javafx.util.StringConverter;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Dialog for adding or editing a task. Returns a Task object with whatever
 * the user typed - validation happens in TaskService, not here. The one
 * exception is an invalid due date: the dialog stays open so the user can fix the date.
 */
public class TaskEditor extends Dialog<Task> {

    private static final String INVALID_DATE_MESSAGE = "Enter a valid due date, pick one from the calendar, or clear the field.";

    private final TextField titleField = new TextField();
    private final TextArea descriptionArea = new TextArea();
    private final DatePicker dueDatePicker = new DatePicker();
    private final DueDateConverter dueDateConverter =
            new DueDateConverter(Locale.getDefault(Locale.Category.FORMAT), dueDatePicker.getChronology());
    private final DueDateEditorState dueDateState;
    private final Label dueDateError = new Label();
    private final ComboBox<Priority> priorityBox = new ComboBox<>();
    private final ComboBox<Recurrence> repeatBox = new ComboBox<>();
    private LocalDate validatedDueDate;

    // pass null to create a new task
    public TaskEditor(Task existing) {
        this(existing, LocalDate::now);
    }

    /**
     * {@code today} is the date in the device's chosen time zone. A new or changed due date before it
     * asks whether this is a past task before the dialog closes (issue #29).
     */
    public TaskEditor(Task existing, Supplier<LocalDate> today) {
        LocalDate initialDueDate = existing == null ? null : existing.dueDate();
        dueDateState = new DueDateEditorState(dueDateConverter, initialDueDate);
        setTitle(existing == null ? "Add Task" : "Edit Task");
        setHeaderText(existing == null ? "Add a new task" : "Edit task");

        priorityBox.getItems().addAll(Priority.values());
        priorityBox.setValue(Priority.MEDIUM);
        repeatBox.getItems().addAll(Recurrence.values());
        repeatBox.setValue(Recurrence.NONE);
        descriptionArea.setPrefRowCount(3);

        // ids so the UI tests can find the fields
        titleField.setId("titleField");
        descriptionArea.setId("descriptionArea");
        dueDatePicker.setId("dueDatePicker");
        priorityBox.setId("priorityBox");
        repeatBox.setId("repeatBox");
        titleField.setPrefWidth(300);

        // shown under the date when the text is invalid or the date is outside the shared range
        dueDateError.setId("dueDateError");
        dueDateError.getStyleClass().add("field-error");
        dueDateError.setWrapText(true);
        dueDateError.setVisible(false);
        dueDateError.setManaged(false);
        // JavaFX rewrites the text from the picker value during setup and when the calendar closes.
        // That value can be null even when the task has a date outside the calendar's chronology.
        dueDateState.beginPickerRefresh();
        setOnShown(event -> restoreDueDateText());
        dueDatePicker.setOnHiding(event -> dueDateState.beginPickerRefresh());
        dueDatePicker.setOnHidden(event -> restoreDueDateText());
        dueDatePicker.valueProperty().addListener(obs -> {
            dueDateState.pickerDateChanged(dueDatePicker.getValue());
            hideDueDateError();
        });
        dueDatePicker.getEditor().textProperty().addListener((obs, oldText, newText) -> {
            dueDateState.editorTextChanged(newText);
            hideDueDateError();
        });
        dueDatePicker.setConverter(new StringConverter<>() {
            @Override
            public String toString(LocalDate date) {
                return dueDateConverter.toString(date);
            }

            @Override
            public LocalDate fromString(String text) {
                try {
                    LocalDate date = dueDateState.dateToSave();
                    return dueDateConverter.canRepresent(date) ? date : dueDatePicker.getValue();
                } catch (DateTimeParseException ex) {
                    // DatePicker calls the converter on focus loss. Keep the old value and the user's text.
                    showDueDateError(INVALID_DATE_MESSAGE);
                    return dueDatePicker.getValue();
                }
            }
        });

        if (existing != null) {
            titleField.setText(existing.title());
            descriptionArea.setText(existing.description());
            if (dueDateConverter.canRepresent(initialDueDate)) {
                dueDatePicker.setValue(initialDueDate);
            }
            priorityBox.setValue(existing.priority());
            repeatBox.setValue(existing.recurrence());
        }

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.setPadding(new Insets(15));

        grid.add(new Label("Title:"), 0, 0);
        grid.add(titleField, 1, 0);
        grid.add(new Label("Description:"), 0, 1);
        grid.add(descriptionArea, 1, 1);
        grid.add(new Label("Due date:"), 0, 2);
        grid.add(dueDatePicker, 1, 2);
        grid.add(dueDateError, 1, 3);
        grid.add(new Label("Priority:"), 0, 4);
        grid.add(priorityBox, 1, 4);
        grid.add(new Label("Repeats:"), 0, 5);
        grid.add(repeatBox, 1, 5);

        getDialogPane().setContent(grid);
        getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        // The same rule TaskService applies, checked before the dialog closes so the
        // user keeps what they typed and can simply change or clear the date.
        Button okButton = (Button) getDialogPane().lookupButton(ButtonType.OK);
        okButton.addEventFilter(ActionEvent.ACTION, event -> {
            if (!commitDueDate()) {
                event.consume();
            } else if (validatedDueDate != null && !validatedDueDate.equals(initialDueDate)
                    && validatedDueDate.isBefore(today.get()) && !confirmPastDate(validatedDueDate)) {
                event.consume();
                showDueDateError("Change the due date, or clear it, then press OK.");
                dueDatePicker.getEditor().requestFocus();
            }
        });
        dueDatePicker.addEventFilter(KeyEvent.ANY, event -> {
            if (event.getCode() != KeyCode.ENTER) {
                return;
            }
            // The skin would replace anything it can't commit with the last valid picker value.
            if (!commitDueDate()) {
                event.consume();
            } else if (!dueDateConverter.canRepresent(validatedDueDate)) {
                event.consume();
                if (event.getEventType() == KeyEvent.KEY_RELEASED) {
                    okButton.fire();
                }
            }
        });

        setResultConverter(button -> {
            if (button != ButtonType.OK) {
                return null;
            }
            if (existing == null) {
                return new Task(titleField.getText(), descriptionArea.getText(),
                        validatedDueDate, priorityBox.getValue())
                        .withRecurrence(repeatBox.getValue());
            }
            // tasks are immutable, so hand back an edited copy
            return existing.withTitle(titleField.getText())
                    .withDescription(descriptionArea.getText())
                    .withDueDate(validatedDueDate)
                    .withPriority(priorityBox.getValue())
                    .withRecurrence(repeatBox.getValue());
        });
    }

    private boolean confirmPastDate(LocalDate dueDate) {
        javafx.scene.control.Alert question = PastDateQuestion.dialog(dueDate);
        if (getDialogPane().getScene() != null && getDialogPane().getScene().getWindow() != null) {
            question.initOwner(getDialogPane().getScene().getWindow());
        }
        Theme.apply(question);
        return PastDateQuestion.confirmed(question.showAndWait());
    }

    private boolean commitDueDate() {
        try {
            LocalDate date = dueDateState.dateToSave();
            validatedDueDate = TaskValidation.checkDueDate(date);
            if (dueDateConverter.canRepresent(date)) {
                dueDatePicker.setValue(date);
            }
            return true;
        } catch (DateTimeParseException ex) {
            showDueDateError(INVALID_DATE_MESSAGE);
        } catch (IllegalArgumentException ex) {
            showDueDateError(ex.getMessage() + " Clear the date or pick one in that range.");
        }
        return false;
    }

    private void restoreDueDateText() {
        TextField editor = dueDatePicker.getEditor();
        String text = dueDateState.editorText();
        if (!text.equals(editor.getText())) {
            editor.setText(text);
        }
        dueDateState.endPickerRefresh();
    }

    private void showDueDateError(String message) {
        dueDateError.setText(message);
        dueDateError.setVisible(true);
        dueDateError.setManaged(true);
    }

    private void hideDueDateError() {
        dueDateError.setVisible(false);
        dueDateError.setManaged(false);
    }
}
