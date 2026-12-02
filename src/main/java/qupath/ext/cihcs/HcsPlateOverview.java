package qupath.ext.cihcs;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.concurrent.Task;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Point2D;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.ScrollEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.transform.Scale;

import java.io.IOException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

final class HcsPlateOverview extends VBox {
    private static final double[] ZOOM_LEVELS = {1, 1.25, 1.5, 2, 2.5, 3, 4};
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
    private int zoomLevel;
    private final GridPane plateGrid;
    private final ScrollPane scroll;
    private final Scale plateScale = new Scale();
    private final Label zoomLabel = new Label();
    private Point2D dragStart;
    private double dragH, dragV;
    private ButtonBase pressedWell;
    private boolean dragging;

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

        plateGrid = grid(openWell);
        plateGrid.setId("ci-hcs-overview-grid");
        plateGrid.getTransforms().add(plateScale);
        // Group includes its child's visual bounds in layout, so the scrollbars follow the scaled plate.
        var centeredPlate = new StackPane(new Group(plateGrid));
        scroll = HcsUi.scroll(centeredPlate);
        scroll.setId("ci-hcs-overview-scroll");
        scroll.setFitToHeight(true);
        scroll.setPannable(false);
        scroll.setMinSize(0, 0);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        plateGrid.layoutBoundsProperty().addListener(obs -> updateFit());
        scroll.widthProperty().addListener(obs -> updateFit());
        scroll.heightProperty().addListener(obs -> updateFit());
        scroll.insetsProperty().addListener(obs -> updateFit());
        scroll.addEventFilter(ScrollEvent.SCROLL, event -> {
            if (event.isControlDown() && event.getDeltaY() != 0) {
                changeZoom(zoomLevel + (event.getDeltaY() > 0 ? 1 : -1),
                        new Point2D(event.getSceneX(), event.getSceneY()));
                event.consume();
            }
        });

        installPanning();

        var zoomOut = new Button("−");
        zoomOut.setId("ci-hcs-overview-zoom-out");
        zoomOut.setAccessibleText("Zoom out");
        zoomOut.setTooltip(new Tooltip("Zoom out"));
        zoomOut.setOnAction(event -> changeZoom(zoomLevel - 1, viewportCenter()));
        var zoomIn = new Button("+");
        zoomIn.setId("ci-hcs-overview-zoom-in");
        zoomIn.setAccessibleText("Zoom in");
        zoomIn.setTooltip(new Tooltip("Zoom in or Ctrl+scroll"));
        zoomIn.setOnAction(event -> changeZoom(zoomLevel + 1, viewportCenter()));
        var fit = new Button("Fit plate");
        fit.setId("ci-hcs-overview-fit");
        fit.setOnAction(event -> setZoom(0));
        zoomLabel.setAccessibleText("Zoom relative to the fitted plate");
        zoomLabel.textProperty().addListener((obs, previous, next) -> {
            zoomOut.setDisable(zoomLevel == 0);
            zoomIn.setDisable(zoomLevel == ZOOM_LEVELS.length - 1);
            fit.setDisable(zoomLevel == 0);
        });
        setZoom(0);
        var zoom = new javafx.scene.layout.HBox(5, zoomOut, zoomLabel, zoomIn, fit);
        zoom.setAlignment(Pos.CENTER_LEFT);
        progress.setId("ci-hcs-overview-progress");
        progress.setPrefWidth(126);
        status.setId("ci-hcs-overview-status");
        var toolbar = new FlowPane(8, 6, mode, zoom, progress, status);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.setPadding(new Insets(3, 5, 0, 5));
        getChildren().addAll(toolbar, scroll);
    }

    private void setZoom(int level) {
        boolean wasFitted = zoomLevel == 0;
        zoomLevel = Math.clamp(level, 0, ZOOM_LEVELS.length - 1);
        boolean fitted = zoomLevel == 0;
        var policy = fitted ? ScrollPane.ScrollBarPolicy.NEVER : ScrollPane.ScrollBarPolicy.AS_NEEDED;
        scroll.setHbarPolicy(policy);
        scroll.setVbarPolicy(policy);
        if (wasFitted && !fitted) {
            scroll.setHvalue(0.5);
            scroll.setVvalue(0.5);
        }
        zoomLabel.setText(Math.round(ZOOM_LEVELS[zoomLevel] * 100) + "%");
        updateFit();
    }

    private Point2D viewportCenter() {
        var viewport = scroll.lookup(".viewport");
        if (viewport == null) return null;
        var bounds = viewport.getLayoutBounds();
        return viewport.localToScene(bounds.getCenterX(), bounds.getCenterY());
    }

    private void changeZoom(int level, Point2D cursor) {
        if (zoomLevel == Math.clamp(level, 0, ZOOM_LEVELS.length - 1)) return;
        var anchor = cursor == null ? null : plateGrid.sceneToLocal(cursor);
        setZoom(level);
        if (anchor == null || zoomLevel == 0) return;
        scroll.layout();
        var moved = plateGrid.localToScene(anchor).subtract(cursor);
        pan(moved.getX(), moved.getY(), scroll.getHvalue(), scroll.getVvalue());
    }

    private void installPanning() {
        scroll.addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
            dragStart = null;
            pressedWell = null;
            dragging = false;
            var viewport = scroll.lookup(".viewport");
            if (zoomLevel == 0 || event.getButton() != MouseButton.PRIMARY || viewport == null
                    || !viewport.getLayoutBounds().contains(viewport.sceneToLocal(event.getSceneX(), event.getSceneY()))) return;
            dragStart = new Point2D(event.getSceneX(), event.getSceneY());
            dragH = scroll.getHvalue();
            dragV = scroll.getVvalue();
            if (event.getTarget() instanceof Node node) {
                for (var item = node; item != null && item != scroll; item = item.getParent()) {
                    if (item instanceof ButtonBase button) { pressedWell = button; break; }
                }
            }
        });
        scroll.addEventFilter(MouseEvent.MOUSE_DRAGGED, event -> {
            if (dragStart == null || !event.isPrimaryButtonDown()) return;
            var distance = dragStart.subtract(event.getSceneX(), event.getSceneY());
            if (!dragging && distance.magnitude() < 5) return;
            if (pressedWell != null) pressedWell.disarm();
            dragging = true;
            pan(distance.getX(), distance.getY(), dragH, dragV);
            event.consume();
        });
        scroll.addEventFilter(MouseEvent.MOUSE_RELEASED, event -> {
            dragStart = null;
            if (dragging) event.consume();
        });
        scroll.addEventFilter(MouseEvent.MOUSE_CLICKED, event -> {
            if (dragging) { dragging = false; event.consume(); }
        });
    }

    private void pan(double x, double y, double h, double v) {
        var visible = scroll.getViewportBounds();
        var content = scroll.getContent().getLayoutBounds();
        double width = content.getWidth() - visible.getWidth();
        double height = content.getHeight() - visible.getHeight();
        if (width > 0) scroll.setHvalue(Math.clamp(h + x / width, 0, 1));
        if (height > 0) scroll.setVvalue(Math.clamp(v + y / height, 0, 1));
    }

    private void updateFit() {
        var bounds = plateGrid.getLayoutBounds();
        var insets = scroll.getInsets();
        // Keep the fit baseline stable when zooming changes scrollbar visibility.
        // Leave a pixel on each edge for JavaFX's pixel snapping.
        double width = scroll.getWidth() - insets.getLeft() - insets.getRight() - 2;
        double height = scroll.getHeight() - insets.getTop() - insets.getBottom() - 2;
        if (width <= 0 || height <= 0 || bounds.getWidth() <= 0 || bounds.getHeight() <= 0) return;
        double fit = Math.min(width / bounds.getWidth(), height / bounds.getHeight());
        double scale = fit * ZOOM_LEVELS[zoomLevel];
        plateScale.setX(scale);
        plateScale.setY(scale);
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
