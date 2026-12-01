package com.daymark.ui;

import com.daymark.domain.Recurrence;
import com.daymark.persistence.AccountWorkspaceService;
import javafx.beans.Observable;
import javafx.beans.binding.Bindings;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.StringJoiner;

/** Presents device tasks and requires an explicit confirmation before they are linked. */
public final class InitialUploadPreview {
    private InitialUploadPreview() { }

    public record Selection(List<AccountWorkspaceService.Candidate> candidates,
                            AccountWorkspaceService.RecurringPairChoice pairChoice) {}

    public static Optional<Selection> showAndWait(
            Window owner, String destination, List<AccountWorkspaceService.Candidate> candidates) {
        Dialog<List<AccountWorkspaceService.Candidate>> dialog = new Dialog<>();
        dialog.setTitle("Review device tasks");
        dialog.setHeaderText("Link device tasks to " + destination);
        if (owner != null) dialog.initOwner(owner);
        ButtonType confirm = new ButtonType("Link selected", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.CANCEL, confirm);

        GridPane grid = new GridPane();
        grid.setHgap(16);
        grid.setVgap(9);
        grid.setPadding(new Insets(10));
        ColumnConstraints taskColumn = new ColumnConstraints();
        taskColumn.setMinWidth(180);
        ColumnConstraints detailsColumn = new ColumnConstraints();
        detailsColumn.setHgrow(Priority.ALWAYS);
        ColumnConstraints repeatsColumn = new ColumnConstraints();
        repeatsColumn.setMinWidth(170);
        grid.getColumnConstraints().addAll(taskColumn, detailsColumn, repeatsColumn);

        List<CheckBox> checks = new ArrayList<>();
        if (candidates.isEmpty()) {
            grid.add(new Label("There are no unlinked device tasks."), 0, 0, 3, 1);
        } else {
            grid.add(headerLabel("Task"), 0, 0);
            grid.add(headerLabel("Details"), 1, 0);
            grid.add(headerLabel("Repeats"), 2, 0);
            for (int i = 0; i < candidates.size(); i++) {
                AccountWorkspaceService.Candidate candidate = candidates.get(i);
                int rowIndex = i + 1;
                CheckBox check = new CheckBox(candidate.title() + (candidate.done() ? " (done)" : ""));
                boolean blocked = candidate.blockedReason() != null && !candidate.blockedReason().isBlank();
                check.setSelected(!blocked);
                checks.add(check);

                Label details = new Label(summary(candidate));
                details.setWrapText(true);
                details.setMaxWidth(420);
                VBox detailCell = new VBox(2, details);
                if (blocked) {
                    Label reason = new Label(candidate.blockedReason());
                    reason.setWrapText(true);
                    reason.setMaxWidth(420);
                    detailCell.getChildren().add(reason);
                }

                Label repeats = new Label(repeatsText(candidate));
                repeats.setWrapText(true);

                grid.add(check, 0, rowIndex);
                grid.add(detailCell, 1, rowIndex);
                grid.add(repeats, 2, rowIndex);
            }
        }

        ScrollPane scroll = new ScrollPane(grid);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(Math.min(360, Math.max(80, (candidates.size() + 1) * 40)));
        Label note = new Label("Review copies of the same legacy database before linking them. "
                + "Tasks with warnings stay local to this account workspace until their upload issue is resolved.");
        note.setWrapText(true);

        Observable[] selectionProperties = checks.stream().map(CheckBox::selectedProperty).toArray(Observable[]::new);
        Label counts = new Label();
        counts.textProperty().bind(Bindings.createStringBinding(() -> {
            int eligible = 0;
            int blocked = 0;
            for (int i = 0; i < checks.size(); i++) {
                if (checks.get(i).isSelected()) {
                    if (candidates.get(i).blockedReason() == null) eligible++;
                    else blocked++;
                }
            }
            return eligible + " selected for upload · " + blocked + " selected with upload blocked";
        }, selectionProperties));

        Button excludeCompleted = new Button("Exclude completed");
        excludeCompleted.setOnAction(event -> {
            for (int i = 0; i < candidates.size(); i++) {
                if (candidates.get(i).done()) {
                    checks.get(i).setSelected(false);
                }
            }
        });
        excludeCompleted.disableProperty().bind(Bindings.createBooleanBinding(() -> {
            for (int i = 0; i < candidates.size(); i++) {
                if (candidates.get(i).done() && checks.get(i).isSelected()) {
                    return false;
                }
            }
            return true;
        }, selectionProperties));

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox footer = new HBox(10, counts, spacer, excludeCompleted);

        dialog.getDialogPane().lookupButton(confirm).disableProperty().bind(Bindings.createBooleanBinding(
                () -> checks.stream().noneMatch(CheckBox::isSelected), selectionProperties));
        dialog.getDialogPane().setContent(new VBox(10, note, scroll, footer));
        dialog.setResultConverter(button -> {
            if (button.getButtonData() != ButtonBar.ButtonData.OK_DONE) return null;
            List<AccountWorkspaceService.Candidate> chosen = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                if (checks.get(i).isSelected()) chosen.add(candidates.get(i));
            }
            return List.copyOf(chosen);
        });
        Theme.apply(dialog);
        Optional<List<AccountWorkspaceService.Candidate>> chosen = dialog.showAndWait();
        if (chosen.isEmpty()) {
            return Optional.empty();
        }
        List<AccountWorkspaceService.RecurringPair> pairs = AccountWorkspaceService.findRecurringPairs(chosen.get());
        if (pairs.isEmpty()) {
            return Optional.of(new Selection(chosen.get(), null));
        }
        Optional<AccountWorkspaceService.RecurringPairChoice> choice = showRecurringPairChoice(owner, pairs);
        return choice.map(selectedChoice -> new Selection(chosen.get(), selectedChoice));
    }

    private static Optional<AccountWorkspaceService.RecurringPairChoice> showRecurringPairChoice(
            Window owner, List<AccountWorkspaceService.RecurringPair> pairs) {
        Dialog<AccountWorkspaceService.RecurringPairChoice> dialog = new Dialog<>();
        dialog.setTitle("Recurring task pairs selected");
        dialog.setHeaderText("Choose how to link completed repeating tasks with their next occurrences");
        if (owner != null) dialog.initOwner(owner);

        ButtonType stopRepeating = new ButtonType("Stop repeating the completed task", ButtonBar.ButtonData.YES);
        ButtonType keepLocal = new ButtonType("Keep the completed task on this device", ButtonBar.ButtonData.NO);
        dialog.getDialogPane().getButtonTypes().addAll(stopRepeating, keepLocal, ButtonType.CANCEL);

        StringJoiner pairLines = new StringJoiner("\n");
        for (AccountWorkspaceService.RecurringPair pair : pairs) {
            pairLines.add("#" + pair.parent().id() + " \"" + pair.parent().title() + "\""
                    + " -> Next occurrence: #" + pair.nextOccurrence().id()
                    + " \"" + pair.nextOccurrence().title() + "\"");
        }
        Label explanation = new Label("If both tasks are uploaded while the completed task still repeats, "
                + "the server will create another next occurrence:\n\n" + pairLines);
        explanation.setWrapText(true);
        explanation.setMaxWidth(540);
        dialog.getDialogPane().setContent(explanation);
        dialog.setResultConverter(button -> {
            if (button == stopRepeating) return AccountWorkspaceService.RecurringPairChoice.STOP_REPEATING;
            if (button == keepLocal) return AccountWorkspaceService.RecurringPairChoice.KEEP_PARENT_LOCAL;
            return null;
        });
        Theme.apply(dialog);
        return dialog.showAndWait();
    }

    private static Label headerLabel(String text) {
        Label label = new Label(text);
        label.setStyle("-fx-font-weight: bold;");
        return label;
    }

    private static String summary(AccountWorkspaceService.Candidate candidate) {
        com.daymark.domain.Task task = candidate.snapshot();
        StringJoiner details = new StringJoiner(" · ");
        details.add("#" + candidate.id());
        if (task.dueDate() != null) details.add("Due " + task.dueDate());
        details.add(task.priority().toString());
        if (task.description() != null && !task.description().isBlank()) details.add(task.description());
        return details.toString();
    }

    private static String repeatsText(AccountWorkspaceService.Candidate candidate) {
        StringJoiner repeats = new StringJoiner(" · ");
        if (candidate.snapshot().recurrence() != Recurrence.NONE) {
            repeats.add(candidate.snapshot().recurrence().toString());
        }
        if (candidate.nextOccurrenceId() != null) {
            repeats.add("Next occurrence: #" + candidate.nextOccurrenceId());
        }
        if (candidate.parentId() != null) {
            repeats.add("Next occurrence of #" + candidate.parentId());
        }
        return repeats.toString();
    }
}
