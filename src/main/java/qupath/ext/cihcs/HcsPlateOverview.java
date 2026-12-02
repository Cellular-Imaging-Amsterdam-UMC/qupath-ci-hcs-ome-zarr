package qupath.ext.cihcs;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.concurrent.Task;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.io.IOException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

final class HcsPlateOverview extends VBox {
    private enum Mode {
        ALL("All fields"), ONE("One field per well");
        private final String label;
        Mode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private record WellTile(Button button, ImageView image) {}
    private record Cached(Image image, int fields, String error) {}

    private final HcsPlate plate;
    private final Executor executor;
    private final ChoiceBox<Mode> mode = new ChoiceBox<>(FXCollections.observableArrayList(Mode.values()));
    private final Map<String, WellTile> tiles = new HashMap<>();
    private final Map<Mode, Map<String, Cached>> cache = new EnumMap<>(Mode.class);
    private final ProgressBar progress = new ProgressBar();
    private final Label status = new Label();
    private Task<Void> loading;
    private long generation;
    private boolean showing;

    HcsPlateOverview(HcsPlate plate, Executor executor, Consumer<HcsPlate.Well> openWell) {
        this.plate = plate;
        this.executor = executor;
        setId("ci-hcs-plate-overview");
        setSpacing(6);
        for (var option : Mode.values()) cache.put(option, new HashMap<>());
        mode.setId("ci-hcs-overview-mode");
        mode.setAccessibleText("Fields shown in the plate overview");
        mode.setValue(HcsWellOverview.showAllByDefault(plate) ? Mode.ALL : Mode.ONE);
        mode.valueProperty().addListener((obs, previous, next) -> { if (showing) load(); });

        var grid = grid(openWell);
        var scroll = HcsUi.scroll(grid);
        scroll.setFitToHeight(false);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        progress.setId("ci-hcs-overview-progress");
        progress.setPrefWidth(126);
        status.setId("ci-hcs-overview-status");
        var toolbar = new FlowPane(8, 6, mode, progress, status);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.setPadding(new Insets(3, 5, 0, 5));
        getChildren().addAll(toolbar, scroll);
    }

    private GridPane grid(Consumer<HcsPlate.Well> openWell) {
        var grid = new GridPane();
        grid.setPadding(new Insets(6));
        grid.setHgap(3);
        grid.setVgap(3);
        int size = plate.columns().size() > 12 ? 42 : 67;
        for (int x = 0; x < plate.columns().size(); x++) {
            var col = new Label(HcsPlate.displayColumn(plate.columns().get(x)));
            col.getStyleClass().add("ci-hcs-overview-axis");
            GridPane.setHalignment(col, javafx.geometry.HPos.CENTER);
            grid.add(col, x + 1, 0);
        }
        for (int y = 0; y < plate.rows().size(); y++) {
            var row = plate.rows().get(y);
            var label = new Label(row);
            label.getStyleClass().add("ci-hcs-overview-axis");
            grid.add(label, 0, y + 1);
            for (int x = 0; x < plate.columns().size(); x++) {
                var id = row + HcsPlate.displayColumn(plate.columns().get(x));
                var well = plate.wells().get(id);
                var tile = tile(id, size);
                if (well != null) {
                    tiles.put(id, tile);
                    tile.button().setOnAction(event -> openWell.accept(well));
                } else {
                    tile.button().setDisable(true);
                }
                grid.add(tile.button(), x + 1, y + 1);
            }
        }
        return grid;
    }

    private static WellTile tile(String id, int size) {
        var image = new ImageView();
        image.setPreserveRatio(true);
        image.setFitWidth(size - 4);
        image.setFitHeight(size - 4);
        var wellId = new Label(id);
        wellId.getStyleClass().add("ci-hcs-overview-well-id");
        var stack = new StackPane(image, wellId);
        StackPane.setAlignment(wellId, Pos.BOTTOM_LEFT);
        stack.setPrefSize(size - 4, size - 4);
        var button = new Button("", stack);
        button.getStyleClass().add("ci-hcs-overview-well");
        button.setPrefSize(size, size);
        button.setMinSize(size, size);
        button.setMaxSize(size, size);
        button.setAccessibleText(id);
        return new WellTile(button, image);
    }

    void setShowing(boolean showing) {
        if (this.showing == showing) return;
        this.showing = showing;
        if (showing) load();
        else stop();
    }

    private void stop() {
        generation++;
        if (loading != null) loading.cancel();
        progress.progressProperty().unbind();
        status.textProperty().unbind();
    }

    private void load() {
        stop();
        var selected = mode.getValue();
        var previews = cache.get(selected);
        var known = Map.copyOf(previews);
        var current = generation;
        var wells = java.util.List.copyOf(plate.wells().values());
        tiles.forEach((id, tile) -> show(id, known.get(id)));
        loading = new Task<>() {
            @Override protected Void call() {
                int done = 0, failed = 0;
                for (var well : wells) {
                    if (isCancelled()) return null;
                    var id = well.id();
                    var result = known.get(id);
                    if (result == null) {
                        result = render(well, selected);
                        if (isCancelled()) return null;
                        var preview = result;
                        Platform.runLater(() -> {
                            if (generation == current) {
                                previews.put(id, preview);
                                show(id, preview);
                            }
                        });
                    }
                    if (result.error() != null) failed++;
                    done++;
                    updateProgress(done, wells.size());
                    updateMessage(done + " / " + wells.size() + " wells");
                }
                updateProgress(1, 1);
                updateMessage(failed == 0 ? done + " wells loaded" : done - failed + " wells loaded · " + failed + " unavailable");
                return null;
            }
        };
        progress.progressProperty().bind(loading.progressProperty());
        status.textProperty().bind(loading.messageProperty());
        executor.execute(loading);
    }

    private Cached render(HcsPlate.Well well, Mode selected) {
        try {
            var preview = HcsWellOverview.render(plate, well, selected == Mode.ALL);
            var image = preview.image() == null ? null : SwingFXUtils.toFXImage(preview.image(), null);
            return new Cached(image, preview.fields(), null);
        } catch (IOException | IllegalArgumentException error) {
            return new Cached(null, 0, error.getMessage());
        }
    }

    private void show(String id, Cached preview) {
        var tile = tiles.get(id);
        tile.image().setImage(preview == null ? null : preview.image());
        tile.button().setTooltip(preview == null ? null : new Tooltip(preview.error() != null
                ? id + " · " + preview.error() : id + " · " + preview.fields() + " fields"));
    }
}
