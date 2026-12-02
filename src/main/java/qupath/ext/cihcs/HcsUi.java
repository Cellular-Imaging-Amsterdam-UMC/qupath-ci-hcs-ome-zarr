package qupath.ext.cihcs;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.stage.Window;

final class HcsUi {
    static final String OPEN_ZARR = "Open OME-Zarr";
    static final String OPEN_PICO = "Open PICO experiment.db";
    static final ButtonType SAVE_STEP = new ButtonType("Save Step", ButtonBar.ButtonData.OK_DONE);

    static Node icon(String kind, int size) {
        var icon = new Canvas(size, size);
        icon.setMouseTransparent(true);
        var g = icon.getGraphicsContext2D();
        g.scale(size / 18.0, size / 18.0);
        g.setFill(Color.web("#176d64"));
        g.fillRoundRect(0, 0, 18, 18, 6, 6);
        g.setStroke(Color.web("#cbf5df"));
        g.setFill(Color.web("#cbf5df"));
        g.setLineWidth(1.35);
        switch (kind) {
            case "open" -> {
                g.strokeRoundRect(3.5, 6.5, 11, 7.5, 1.5, 1.5);
                g.strokeLine(3.5, 6.5, 5, 4.5);
                g.strokeLine(5, 4.5, 9.5, 4.5);
            }
            case "save" -> {
                g.strokeRoundRect(4.5, 4, 9, 10, 2, 2);
                g.strokeLine(7, 4, 7, 7);
                g.strokeLine(7, 7, 11, 7);
                g.strokeRoundRect(7, 10, 4, 4, 1, 1);
            }
            case "close" -> {
                g.strokeOval(4, 4, 10, 10);
                g.strokeLine(7, 7, 11, 11);
                g.strokeLine(11, 7, 7, 11);
            }
            case "images" -> {
                g.strokeRoundRect(3.5, 4, 11, 10, 1.5, 1.5);
                g.fillOval(10, 6, 2.5, 2.5);
                g.strokePolyline(new double[]{4.5, 7.5, 10, 13}, new double[]{12, 8.5, 11.5, 9.5}, 4);
            }
            default -> {
                g.strokeRoundRect(3.5, 4.5, 11, 9, 2, 2);
                for (int y : new int[]{7, 10}) for (double x : new double[]{6, 8.5, 11}) g.fillOval(x, y, 1.25, 1.25);
            }
        }
        return icon;
    }

    static Button button(String text, String icon) {
        var button = new Button(text, icon(icon, 18));
        button.setMinWidth(Region.USE_PREF_SIZE);
        return button;
    }

    static HBox heading(String text) {
        var label = new Label(text);
        label.getStyleClass().add("ci-hcs-heading");
        var row = new HBox(10, icon("plate", 30), label);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setPadding(new Insets(0, 0, 8, 0));
        return row;
    }

    static void style(javafx.scene.Parent node) {
        node.getStylesheets().add(HcsUi.class.getResource("hcs.css").toExternalForm());
    }

    static <T> Dialog<T> dialog(Window owner, String title) {
        var dialog = new Dialog<T>();
        if (owner != null) dialog.initOwner(owner);
        dialog.setTitle(title);
        dialog.setResizable(true);
        dialog.setDialogPane(new DialogPane() {
            @Override protected Node createButton(ButtonType type) {
                var node = super.createButton(type);
                if (node instanceof Button button) {
                    boolean save = type.getButtonData() == ButtonBar.ButtonData.OK_DONE;
                    button.setGraphic(icon(save ? "save" : "close", 18));
                    button.setMinWidth(Region.USE_PREF_SIZE);
                    if (save) button.getStyleClass().add("ci-hcs-primary");
                    ButtonBar.setButtonUniformSize(button, false);
                }
                return node;
            }
        });
        style(dialog.getDialogPane());
        var window = dialog.getDialogPane().getScene().getWindow();
        if (window instanceof javafx.stage.Stage stage) {
            var stream = HcsUi.class.getResourceAsStream("plate.png");
            if (stream != null) stage.getIcons().add(new Image(stream));
        }
        return dialog;
    }

    static ScrollPane scroll(Node content) {
        var scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setPannable(true);
        return scroll;
    }

    static void error(Window owner, Exception error) {
        var msg = error.getMessage() == null ? error.toString() : error.getMessage();
        var alert = new Alert(Alert.AlertType.ERROR, msg);
        if (owner != null) alert.initOwner(owner);
        alert.setHeaderText("CI HCS");
        alert.show();
    }

    static javafx.scene.control.SplitMenuButton plateChooser(Window owner,
            java.util.function.Supplier<java.nio.file.Path> root, java.util.function.Consumer<java.nio.file.Path> chosen) {
        var file = new javafx.scene.control.MenuItem(OPEN_PICO, icon("open", 18));
        var button = new javafx.scene.control.SplitMenuButton(file);
        file.setOnAction(event -> chooseExperiment(button.getScene() == null ? owner : button.getScene().getWindow(), root.get(), chosen));
        button.setText(OPEN_ZARR);
        button.setGraphic(icon("open", 18));
        button.setMinWidth(Region.USE_PREF_SIZE);
        button.setTooltip(new javafx.scene.control.Tooltip("Choose an OME-Zarr folder or use the arrow to open a Pico experiment file."));
        button.setOnAction(event -> {
            var chooser = new javafx.stage.DirectoryChooser();
            chooser.setTitle(OPEN_ZARR);
            var path = root.get();
            if (path != null && path.getParent() != null && java.nio.file.Files.isDirectory(path.getParent()))
                chooser.setInitialDirectory(path.getParent().toFile());
            var selected = chooser.showDialog(button.getScene() == null ? owner : button.getScene().getWindow());
            if (selected != null) chosen.accept(selected.toPath());
        });
        return button;
    }

    static void chooseExperiment(Window owner, java.nio.file.Path root,
                                 java.util.function.Consumer<java.nio.file.Path> chosen) {
        var chooser = new javafx.stage.FileChooser();
        chooser.setTitle(OPEN_PICO);
        chooser.getExtensionFilters().setAll(new javafx.stage.FileChooser.ExtensionFilter("Pico experiment files", "*.db"));
        if (root != null) {
            var initial = root.getParent();
            if (initial != null && java.nio.file.Files.isDirectory(initial)) chooser.setInitialDirectory(initial.toFile());
        }
        var selected = chooser.showOpenDialog(owner);
        if (selected != null) chosen.accept(selected.toPath());
    }

    private HcsUi() {}
}
