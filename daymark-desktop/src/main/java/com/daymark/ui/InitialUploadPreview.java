package com.daymark.ui;

import com.daymark.persistence.AccountWorkspaceService;
import javafx.geometry.Insets;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.beans.binding.Bindings;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.StringJoiner;

/** Presents device tasks and requires an explicit confirmation before they are linked. */
public final class InitialUploadPreview {
    private InitialUploadPreview() { }

    public static Optional<List<AccountWorkspaceService.Candidate>> showAndWait(
            Window owner, String destination, List<AccountWorkspaceService.Candidate> candidates) {
        Dialog<List<AccountWorkspaceService.Candidate>> dialog = new Dialog<>();
        dialog.setTitle("Review device tasks");
        dialog.setHeaderText("Link device tasks to " + destination);
        if (owner != null) dialog.initOwner(owner);
        ButtonType confirm = new ButtonType("Link selected", ButtonType.OK.getButtonData());
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.CANCEL, confirm);
        VBox rows = new VBox(9);
        rows.setPadding(new Insets(10));
        List<CheckBox> checks = new ArrayList<>();
        for (AccountWorkspaceService.Candidate candidate : candidates) {
            CheckBox check = new CheckBox(candidate.title() + (candidate.done() ? " (done)" : ""));
            boolean blocked = candidate.blockedReason() != null && !candidate.blockedReason().isBlank();
            check.setSelected(!blocked);
            checks.add(check);
            Label details = new Label(summary(candidate.snapshot()));
            details.setWrapText(true);
            details.setMaxWidth(620);
            HBox row = new HBox(10, check, details);
            if (blocked) {
                Label reason = new Label(candidate.blockedReason());
                reason.setWrapText(true);
                row.getChildren().add(reason);
            }
            rows.getChildren().add(row);
        }
        if (candidates.isEmpty()) rows.getChildren().add(new Label("There are no unlinked device tasks."));
        ScrollPane scroll = new ScrollPane(rows);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(Math.min(360, Math.max(60, candidates.size() * 44)));
        Label note = new Label("Review copies of the same legacy database before linking them. "
                + "Tasks with warnings stay local to this account workspace until their upload issue is resolved.");
        note.setWrapText(true);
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
        }, checks.stream().map(CheckBox::selectedProperty).toArray(javafx.beans.Observable[]::new)));
        dialog.getDialogPane().lookupButton(confirm).disableProperty().bind(Bindings.createBooleanBinding(
                () -> checks.stream().noneMatch(CheckBox::isSelected),
                checks.stream().map(CheckBox::selectedProperty).toArray(javafx.beans.Observable[]::new)));
        dialog.getDialogPane().setContent(new VBox(10, note, scroll, counts));
        dialog.setResultConverter(button -> {
            if (button.getButtonData() != ButtonType.OK.getButtonData()) return null;
            List<AccountWorkspaceService.Candidate> chosen = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                if (checks.get(i).isSelected()) chosen.add(candidates.get(i));
            }
            return List.copyOf(chosen);
        });
        Theme.apply(dialog);
        return dialog.showAndWait();
    }

    private static String summary(com.daymark.domain.Task task) {
        StringJoiner details = new StringJoiner(" · ");
        if (task.dueDate() != null) details.add("Due " + task.dueDate());
        details.add(task.priority().toString());
        if (task.recurrence() != com.daymark.domain.Recurrence.NONE) {
            details.add("Repeats " + task.recurrence());
        }
        if (task.description() != null && !task.description().isBlank()) details.add(task.description());
        return details.toString();
    }
}
