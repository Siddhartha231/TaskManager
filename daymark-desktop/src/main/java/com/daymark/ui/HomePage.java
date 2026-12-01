package com.daymark.ui;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.VBox;

/** Signed-out home view shown before the user signs in to a Daymark account. */
public final class HomePage extends BorderPane {

    public HomePage(AccountController accountController) {
        Label title = new Label("Daymark");
        title.setId("homeTitle");
        title.getStyleClass().add("app-title");

        Label description = new Label("Offline-first task manager synced to your Daymark account.");
        description.setId("homeDescription");
        description.getStyleClass().add("status-label");
        description.setWrapText(true);

        Button signInButton = new Button("Sign in with GitHub");
        signInButton.setId("signInButton");
        signInButton.getStyleClass().add("add-button");
        signInButton.setOnAction(event -> accountController.showSignIn());

        VBox content = new VBox(14, title, description, signInButton);
        content.setAlignment(Pos.CENTER);
        content.setPadding(new Insets(32));
        setCenter(content);

        Theme.apply(this);
    }

    public void refreshTheme() {
        Theme.apply(this);
    }
}
