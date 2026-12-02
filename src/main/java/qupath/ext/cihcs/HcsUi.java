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
import javafx.stage.Screen;
import javafx.stage.Window;

final class HcsUi {
    static final String OPEN_ZARR = "Open OME-Zarr";
    static final String OPEN_PICO = "Open PICO experiment.db";
    private static final String LAST_PLATE_PARENT = "ci-hcs-last-plate-parent";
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

    static void sizeDialogToScreen(Dialog<?> dialog, Window owner, double preferredWidth, double preferredHeight) {
        double centerX = owner.getX() + owner.getWidth() / 2;
        double centerY = owner.getY() + owner.getHeight() / 2;
        var screen = Screen.getScreensForRectangle(centerX, centerY, 1, 1).stream()
                .findFirst().orElseGet(Screen::getPrimary);
        var bounds = screen.getVisualBounds();
        var pane = dialog.getDialogPane();
        pane.setPrefSize(Math.min(preferredWidth, bounds.getWidth() - 24),
                Math.min(preferredHeight, bounds.getHeight() - 48));
        dialog.setOnShown(event -> {
            var window = pane.getScene().getWindow();
            double width = Math.min(window.getWidth(), bounds.getWidth());
            double height = Math.min(window.getHeight(), bounds.getHeight());
            window.setWidth(width);
            window.setHeight(height);
            window.setX(Math.clamp(centerX - width / 2, bounds.getMinX(), bounds.getMaxX() - width));
            window.setY(Math.clamp(centerY - height / 2, bounds.getMinY(), bounds.getMaxY() - height));
        });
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

    static javafx.scene.layout.GridPane plateChooser(Window owner,
            java.util.function.Supplier<java.nio.file.Path> root, java.util.function.Consumer<java.nio.file.Path> chosen,
            java.util.function.Consumer<java.net.URI> remote) {
        var zarr = button(OPEN_ZARR, "open");
        var pico = button(OPEN_PICO, "open");
        zarr.setMaxWidth(Double.MAX_VALUE);
        pico.setMaxWidth(Double.MAX_VALUE);
        zarr.setOnAction(event -> chooseZarr(zarr.getScene() == null ? owner : zarr.getScene().getWindow(), root.get(), chosen));
        pico.setOnAction(event -> chooseExperiment(pico.getScene() == null ? owner : pico.getScene().getWindow(), root.get(), chosen));
        var buttons = new javafx.scene.layout.GridPane();
        buttons.setHgap(7);
        buttons.setVgap(5);
        for (int i = 0; i < 2; i++) {
            var column = new javafx.scene.layout.ColumnConstraints();
            column.setPercentWidth(50);
            buttons.getColumnConstraints().add(column);
        }
        buttons.add(zarr, 0, 0);
        buttons.add(pico, 1, 0);
        buttons.widthProperty().addListener((obs, previous, width) -> {
            boolean stack = width.doubleValue() < 2 * Math.max(zarr.prefWidth(-1), pico.prefWidth(-1)) + buttons.getHgap();
            javafx.scene.layout.GridPane.setColumnSpan(zarr, stack ? 2 : 1);
            javafx.scene.layout.GridPane.setColumnSpan(pico, stack ? 2 : 1);
            javafx.scene.layout.GridPane.setColumnIndex(pico, stack ? 0 : 1);
            javafx.scene.layout.GridPane.setRowIndex(pico, stack ? 1 : 0);
        });
        int row = 2;
        for (var provider : HcsPlate.providers()) {
            var button = button(provider.buttonLabel(), "open");
            button.setMaxWidth(Double.MAX_VALUE);
            button.setOnAction(event -> provider.choose(button.getScene().getWindow(), remote));
            buttons.add(button, 0, row++, 2, 1);
        }
        return buttons;
    }

    static void chooseZarr(Window owner, java.nio.file.Path root,
                           java.util.function.Consumer<java.nio.file.Path> chosen) {
        var chooser = new javafx.stage.DirectoryChooser();
        chooser.setTitle(OPEN_ZARR);
        var initial = initialPlateFolder(root);
        if (initial != null) chooser.setInitialDirectory(initial.toFile());
        var selected = chooser.showDialog(owner);
        if (selected != null) chosen.accept(selected.toPath());
    }

    static void chooseExperiment(Window owner, java.nio.file.Path root,
                                 java.util.function.Consumer<java.nio.file.Path> chosen) {
        var chooser = new javafx.stage.FileChooser();
        chooser.setTitle(OPEN_PICO);
        chooser.getExtensionFilters().setAll(new javafx.stage.FileChooser.ExtensionFilter("Pico experiment files", "*.db"));
        var initial = initialPlateFolder(root);
        if (initial != null) chooser.setInitialDirectory(initial.toFile());
        var selected = chooser.showOpenDialog(owner);
        if (selected != null) chosen.accept(selected.toPath());
    }

    static void rememberPlateParent(HcsPlate plate) {
        var parent = plateParent(plate.root());
        if (parent != null) qupath.lib.gui.prefs.PathPrefs.getUserPreferences().put(LAST_PLATE_PARENT, parent.toString());
    }

    static java.nio.file.Path initialPlateFolder(java.nio.file.Path fallbackRoot) {
        var saved = qupath.lib.gui.prefs.PathPrefs.getUserPreferences().get(LAST_PLATE_PARENT, "");
        if (!saved.isBlank()) {
            try {
                var old = java.nio.file.Path.of(saved);
                if (java.nio.file.Files.isDirectory(old)) return old;
            } catch (java.nio.file.InvalidPathException ignored) {
                // Use the active plate when the saved path is no longer available.
            }
        }
        return plateParent(fallbackRoot);
    }

    private static java.nio.file.Path plateParent(java.nio.file.Path root) {
        if (root == null) return null;
        var folder = java.nio.file.Files.isDirectory(root) ? root : root.getParent();
        var parent = folder == null ? null : folder.getParent();
        return parent != null && java.nio.file.Files.isDirectory(parent) ? parent : null;
    }

    private HcsUi() {}
}
