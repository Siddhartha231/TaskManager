package com.daymark.ui;

import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SQLiteTaskRepository;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.List;
import java.util.Optional;

/**
 * One-time confirmation dialog shown after sign-in when unowned tasks from earlier
 * versions exist on this computer.
 */
public final class LegacyLinkDialog {
    private LegacyLinkDialog() { }

    public static boolean showAndWait(
            Window owner,
            String login,
            String origin,
            AccountWorkspaceService workspace,
            long accountId,
            DatabaseManager db) {
        SQLiteTaskRepository unownedRepo = new SQLiteTaskRepository(db);
        Dialog<Boolean> dialog = new Dialog<>();
        dialog.setTitle("Add existing tasks");
        if (owner != null) {
            dialog.initOwner(owner);
        }
        ButtonType confirmType = new ButtonType("Confirm", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.CANCEL, confirmType);

        Label recurringNote = new Label(
                "Completed repeating tasks that already have a next occurrence here will stop repeating "
                        + "when added so the server does not create a duplicate.");
        recurringNote.setWrapText(true);
        recurringNote.setMaxWidth(540);

        Label brokenHeading = new Label("Fix or delete the tasks below before adding them to your account:");
        brokenHeading.setWrapText(true);

        VBox brokenList = new VBox(10);
        brokenList.setPadding(new Insets(4));
        ScrollPane scroll = new ScrollPane(brokenList);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(240);

        VBox content = new VBox(12, recurringNote, brokenHeading, scroll);
        content.setPadding(new Insets(10, 0, 0, 0));
        content.setPrefWidth(560);
        dialog.getDialogPane().setContent(content);

        Button confirmButton = (Button) dialog.getDialogPane().lookupButton(confirmType);
        final List<AccountWorkspaceService.Candidate>[] currentCandidates = new List[]{
                workspace.preview(accountId)
        };

        Runnable refresh = new Runnable() {
            @Override
            public void run() {
                List<AccountWorkspaceService.Candidate> candidates = workspace.preview(accountId);
                currentCandidates[0] = candidates;
                int count = candidates.size();
                if (count == 0) {
                    dialog.setHeaderText("There are no remaining tasks on this computer to add to "
                            + login + " at " + origin + ".");
                } else {
                    String noun = count == 1 ? "task" : "tasks";
                    dialog.setHeaderText("Add " + count + " " + noun + " from this computer to "
                            + login + " at " + origin + "?");
                }

                boolean hasPairs = !AccountWorkspaceService.findRecurringPairs(candidates).isEmpty();
                recurringNote.setVisible(hasPairs);
                recurringNote.setManaged(hasPairs);

                List<AccountWorkspaceService.Candidate> broken = candidates.stream()
                        .filter(AccountWorkspaceService.Candidate::isBroken)
                        .toList();
                brokenList.getChildren().clear();
                boolean hasBroken = !broken.isEmpty();
                brokenHeading.setVisible(hasBroken);
                brokenHeading.setManaged(hasBroken);
                scroll.setVisible(hasBroken);
                scroll.setManaged(hasBroken);
                confirmButton.setDisable(hasBroken);

                for (AccountWorkspaceService.Candidate candidate : broken) {
                    brokenList.getChildren().add(buildBrokenRow(candidate, this));
                }
                if (dialog.getDialogPane().getScene() != null
                        && dialog.getDialogPane().getScene().getWindow() != null) {
                    dialog.getDialogPane().getScene().getWindow().sizeToScene();
                }
            }

            private HBox buildBrokenRow(AccountWorkspaceService.Candidate candidate, Runnable onChanged) {
                String rawTitle = candidate.title();
                String displayTitle = (rawTitle == null || rawTitle.isBlank()) ? "(Untitled)" : rawTitle.trim();
                Label titleLabel = new Label("#" + candidate.id() + " " + displayTitle);
                titleLabel.setStyle("-fx-font-weight: bold;");
                titleLabel.setWrapText(true);

                Label reasonLabel = new Label(candidate.blockedReason());
                reasonLabel.getStyleClass().add("field-error");
                reasonLabel.setWrapText(true);

                VBox info = new VBox(2, titleLabel, reasonLabel);
                HBox.setHgrow(info, Priority.ALWAYS);

                Button editButton = new Button("Edit");
                editButton.setOnAction(event -> {
                    TaskEditor editor = new TaskEditor(candidate.snapshot());
                    Theme.apply(editor);
                    Optional<Task> edited = editor.showAndWait();
                    if (edited.isPresent()) {
                        try {
                            Task value = edited.get();
                            Task clean = value
                                    .withTitle(TaskValidation.checkTitle(value.title()))
                                    .withDescription(TaskValidation.cleanDescription(value.description()))
                                    .withDueDate(TaskValidation.checkDueDate(value.dueDate()));
                            unownedRepo.update(clean);
                            onChanged.run();
                        } catch (IllegalArgumentException | IllegalStateException ex) {
                            showError(dialog.getOwner(), ex.getMessage());
                        }
                    }
                });

                Button deleteButton = new Button("Delete");
                deleteButton.getStyleClass().add("delete-button");
                deleteButton.setOnAction(event -> {
                    try {
                        unownedRepo.delete(candidate.id());
                        onChanged.run();
                    } catch (IllegalStateException ex) {
                        showError(dialog.getOwner(), ex.getMessage());
                    }
                });

                HBox actions = new HBox(8, editButton, deleteButton);
                actions.setAlignment(Pos.CENTER_RIGHT);
                if (candidate.invalidCreatedAt()) {
                    Button useNowButton = new Button("Use now as creation date");
                    useNowButton.setOnAction(event -> {
                        try {
                            workspace.setCreatedAtToNow(candidate.id());
                            onChanged.run();
                        } catch (IllegalStateException ex) {
                            showError(dialog.getOwner(), ex.getMessage());
                        }
                    });
                    actions.getChildren().add(useNowButton);
                }

                Region spacer = new Region();
                HBox.setHgrow(spacer, Priority.SOMETIMES);
                HBox row = new HBox(10, info, spacer, actions);
                row.setAlignment(Pos.CENTER_LEFT);
                return row;
            }
        };

        refresh.run();

        confirmButton.addEventFilter(ActionEvent.ACTION, event -> {
            try {
                workspace.link(accountId, currentCandidates[0]);
            } catch (IllegalStateException ex) {
                showError(dialog.getOwner(), ex.getMessage());
                refresh.run();
                event.consume();
            }
        });

        dialog.setResultConverter(button -> button == confirmType);
        Theme.apply(dialog);
        return dialog.showAndWait().orElse(false);
    }

    private static void showError(Window owner, String message) {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        if (owner != null) {
            alert.initOwner(owner);
        }
        alert.setTitle("Could not link tasks");
        alert.setHeaderText(null);
        alert.setContentText(message);
        Theme.apply(alert);
        alert.showAndWait();
    }
}
