package com.daymark.ui;

import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Optional;

/**
 * Asks whether a due date before today is a past task the user forgot to add (issue #29). Only a new
 * or changed due date entered by hand asks; CSV import, viewing and unrelated edits never do.
 */
final class PastDateQuestion {

    static final ButtonType SAVE_PAST_TASK = new ButtonType("Yes, save it", ButtonBar.ButtonData.YES);
    static final ButtonType CHANGE_DATE = new ButtonType("No, change the date", ButtonBar.ButtonData.NO);

    private PastDateQuestion() { }

    static Alert dialog(LocalDate dueDate) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "", SAVE_PAST_TASK, CHANGE_DATE);
        alert.setTitle("Past Due Date");
        alert.setHeaderText("This due date has already passed");
        alert.setContentText(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).format(dueDate)
                + " is before today. Is this a past task you forgot to add?");
        alert.getDialogPane().setId("pastDateDialog");
        // The safe answer is the default, so pressing Enter by accident never saves a mistyped date.
        ((javafx.scene.control.Button) alert.getDialogPane().lookupButton(SAVE_PAST_TASK)).setDefaultButton(false);
        ((javafx.scene.control.Button) alert.getDialogPane().lookupButton(CHANGE_DATE)).setDefaultButton(true);
        return alert;
    }

    static boolean confirmed(Optional<ButtonType> answer) {
        return answer.isPresent() && answer.get() == SAVE_PAST_TASK;
    }
}
