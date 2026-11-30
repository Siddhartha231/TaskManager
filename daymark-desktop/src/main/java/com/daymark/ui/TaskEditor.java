package com.daymark.ui;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;

/**
 * Dialog for adding or editing a task. Returns a Task object with whatever
 * the user typed - validation happens in TaskService, not here. The one
 * exception is a due date outside the shared range: the dialog keeps itself
 * open and explains, so the user can fix the date instead of losing the form.
 */
public class TaskEditor extends Dialog<Task> {

    private final TextField titleField = new TextField();
    private final TextArea descriptionArea = new TextArea();
    private final DatePicker dueDatePicker = new DatePicker();
    private final Label dueDateError = new Label();
    private final ComboBox<Priority> priorityBox = new ComboBox<>();
    private final ComboBox<Recurrence> repeatBox = new ComboBox<>();

    // pass null to create a new task
    public TaskEditor(Task existing) {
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

        // shown under the date when the picked date is outside the shared range
        dueDateError.setId("dueDateError");
        dueDateError.getStyleClass().add("field-error");
        dueDateError.setWrapText(true);
        dueDateError.setVisible(false);
        dueDateError.setManaged(false);
        dueDatePicker.valueProperty().addListener((obs, oldDate, newDate) -> hideDueDateError());

        if (existing != null) {
            titleField.setText(existing.title());
            descriptionArea.setText(existing.description());
            dueDatePicker.setValue(existing.dueDate());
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
        Node okButton = getDialogPane().lookupButton(ButtonType.OK);
        okButton.addEventFilter(ActionEvent.ACTION, event -> {
            String problem = dueDateProblem();
            if (problem != null) {
                event.consume();
                dueDateError.setText(problem + " Clear the date or pick one in that range.");
                dueDateError.setVisible(true);
                dueDateError.setManaged(true);
            }
        });

        setResultConverter(button -> {
            if (button != ButtonType.OK) {
                return null;
            }
            if (existing == null) {
                return new Task(titleField.getText(), descriptionArea.getText(),
                        dueDatePicker.getValue(), priorityBox.getValue())
                        .withRecurrence(repeatBox.getValue());
            }
            // tasks are immutable, so hand back an edited copy
            return existing.withTitle(titleField.getText())
                    .withDescription(descriptionArea.getText())
                    .withDueDate(dueDatePicker.getValue())
                    .withPriority(priorityBox.getValue())
                    .withRecurrence(repeatBox.getValue());
        });
    }

    // null when there is no date or it is inside the shared range, otherwise the shared message
    private String dueDateProblem() {
        try {
            TaskValidation.checkDueDate(dueDatePicker.getValue());
            return null;
        } catch (IllegalArgumentException ex) {
            return ex.getMessage();
        }
    }

    private void hideDueDateError() {
        dueDateError.setVisible(false);
        dueDateError.setManaged(false);
    }
}
