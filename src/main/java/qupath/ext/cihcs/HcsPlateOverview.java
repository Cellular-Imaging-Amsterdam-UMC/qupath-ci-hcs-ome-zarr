package qupath.ext.cihcs;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.concurrent.Task;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Point2D;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.transform.Scale;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;

final class HcsPlateOverview extends VBox {
    private static final double[] ZOOM_LEVELS = {1, 1.25, 1.5, 2, 2.5, 3, 4};
    private enum Mode {
        ALL("All fields"), ONE("One field per well");
        private final String label;
        Mode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private record WellTile(Button button, ImageView image) {}
    private record Cached(Image image, int fields, int missing, String error) {}
    private record PreviewKey(Mode mode, int time) {}

    private final HcsPlate plate;
    private final Executor executor;
    private final ChoiceBox<Mode> mode = new ChoiceBox<>(FXCollections.observableArrayList(Mode.values()));
    private final ComboBox<Integer> time = new ComboBox<>();
    private final Map<String, WellTile> tiles = new HashMap<>();
    private final LinkedHashMap<PreviewKey, Map<String, Cached>> cache = new LinkedHashMap<>(8, .75f, true);
    private final ProgressBar progress = new ProgressBar();
    private final Label status = new Label();
    private Task<Void> loading;
    private long generation;
    private boolean showing;
    private int zoomLevel;
    private double alignmentX = 0.5;
    private double alignmentY = 0.5;
    private final GridPane plateGrid;
    private final Pane canvas = new Pane();
    private final ScrollPane scroll;
    private final Scale plateScale = new Scale();
    private final Label zoomLabel = new Label();
    private double viewportWidth;
    private double viewportHeight;
    private Point2D zoomPointer;
    private Point2D zoomAnchor;
    private Point2D dragStart;
    private double dragH, dragV;
    private ButtonBase pressedWell;
    private boolean dragging;

    HcsPlateOverview(HcsPlate plate, Executor executor, int initialTime, BiConsumer<HcsPlate.Well, Integer> openWell) {
        this.plate = plate;
        this.executor = executor;
        setId("ci-hcs-plate-overview");
        setSpacing(6);
        time.setId("ci-hcs-overview-time");
        time.setAccessibleText("Plate overview time point");
        HcsUi.plateTimes(time, plate, initialTime);
        time.valueProperty().addListener((obs, previous, next) -> { if (showing) load(); });
        mode.setId("ci-hcs-overview-mode");
        mode.setAccessibleText("Fields shown in the plate overview");
        mode.setValue(HcsWellOverview.showAllByDefault(plate) ? Mode.ALL : Mode.ONE);
        mode.valueProperty().addListener((obs, previous, next) -> { if (showing) load(); });

        plateGrid = grid(openWell);
        plateGrid.setId("ci-hcs-overview-grid");
        plateGrid.setManaged(false);
        plateGrid.getTransforms().add(plateScale);
        canvas.getChildren().add(plateGrid);
        scroll = HcsUi.scroll(canvas);
        scroll.setId("ci-hcs-overview-scroll");
        // Give the content an explicit size so the skin cannot alternate between
        // fitting it to the viewport and honoring its scaled minimum size.
        scroll.setFitToWidth(false);
        scroll.setFitToHeight(false);
        scroll.setPannable(false);
        // Keep subpixel scroll offsets when zooming repeatedly around the same point.
        scroll.setSnapToPixel(false);
        // Reserve the same viewport at every zoom level, including when both axes fit.
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.ALWAYS);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.ALWAYS);
        scroll.setMinSize(0, 0);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        canvas.widthProperty().addListener(obs -> positionPlate());
        canvas.heightProperty().addListener(obs -> positionPlate());
        scroll.viewportBoundsProperty().addListener((obs, previous, next) -> {
            double width = Math.floor(next.getWidth());
            double height = Math.floor(next.getHeight());
            if (width == viewportWidth && height == viewportHeight) return;
            viewportWidth = width;
            viewportHeight = height;
            zoomPointer = null;
            updateFit();
        });
        scroll.addEventFilter(KeyEvent.KEY_PRESSED, event -> zoomPointer = null);
        scroll.addEventFilter(ScrollEvent.SCROLL, event -> {
            var viewport = scroll.lookup(".viewport");
            var point = new Point2D(event.getSceneX(), event.getSceneY());
            if (event.getDeltaY() != 0 && viewport != null
                    && viewport.getLayoutBounds().contains(viewport.sceneToLocal(point))) {
                if (!event.isInertia()) changeZoom(zoomLevel + (event.getDeltaY() > 0 ? 1 : -1), point);
                event.consume();
            } else zoomPointer = null;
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
        zoomIn.setTooltip(new Tooltip("Zoom in or use the mouse wheel"));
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
        var zoom = new HBox(5, zoomOut, zoomLabel, zoomIn, fit);
        zoom.setAlignment(Pos.CENTER_LEFT);
        progress.setId("ci-hcs-overview-progress");
        progress.setPrefWidth(126);
        status.setId("ci-hcs-overview-status");
        status.setMinWidth(0);
        var toolbar = new HBox(8, mode, time, zoom, progress, status);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.setPadding(new Insets(3, 5, 0, 5));
        getChildren().addAll(toolbar, scroll);
    }

    private void setZoom(int level) {
        zoomLevel = Math.clamp(level, 0, ZOOM_LEVELS.length - 1);
        zoomLabel.setText(Math.round(ZOOM_LEVELS[zoomLevel] * 100) + "%");
        if (zoomLevel == 0) {
            zoomPointer = null;
            alignmentX = 0.5;
            alignmentY = 0.5;
        }
        updateFit();
        if (zoomLevel == 0) {
            scroll.setHvalue(0);
            scroll.setVvalue(0);
        }
    }

    private Point2D viewportCenter() {
        var viewport = scroll.lookup(".viewport");
        if (viewport == null) return null;
        var bounds = viewport.getLayoutBounds();
        return viewport.localToScene(bounds.getCenterX(), bounds.getCenterY());
    }

    private void changeZoom(int level, Point2D cursor) {
        if (zoomLevel == Math.clamp(level, 0, ZOOM_LEVELS.length - 1)) return;
        var anchor = cursor == null ? null : zoomPointer != null && zoomPointer.distance(cursor) < 0.25
                ? zoomAnchor : plateGrid.sceneToLocal(cursor);
        setZoom(level);
        if (anchor == null || zoomLevel == 0) return;
        scroll.requestLayout();
        scroll.layout();
        var viewport = scroll.lookup(".viewport");
        if (viewport == null) return;
        var local = viewport.sceneToLocal(cursor);
        double overflowX = canvas.getWidth() - viewport.getLayoutBounds().getWidth();
        double overflowY = canvas.getHeight() - viewport.getLayoutBounds().getHeight();
        double targetX = local.getX() - anchor.getX() * plateScale.getX();
        double targetY = local.getY() - anchor.getY() * plateScale.getY();
        // An axis that still fits can use its free space to hold the cursor anchor.
        if (overflowX <= 0) alignmentX = alignment(targetX, freeWidth(), alignmentX);
        if (overflowY <= 0) alignmentY = alignment(targetY, freeHeight(), alignmentY);
        positionPlate();
        var displacement = viewport.sceneToLocal(plateGrid.localToScene(anchor)).subtract(local);
        if (overflowX > 0) scroll.setHvalue(Math.clamp(scroll.getHvalue() + displacement.getX() / overflowX, 0, 1));
        if (overflowY > 0) scroll.setVvalue(Math.clamp(scroll.getVvalue() + displacement.getY() / overflowY, 0, 1));
        // Avoid feeding subpixel scroll rounding back into the next wheel tick.
        zoomPointer = cursor;
        zoomAnchor = anchor;
    }

    private static double alignment(double position, double freeSpace, double previous) {
        return freeSpace > 0 ? Math.clamp(position / freeSpace, 0, 1) : previous;
    }

    private void installPanning() {
        scroll.addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
            zoomPointer = null;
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
        double width = viewportWidth - 2;
        double height = viewportHeight - 2;
        if (width <= 0 || height <= 0) return;
        double gridWidth = Math.ceil(plateGrid.prefWidth(-1));
        double gridHeight = Math.ceil(plateGrid.prefHeight(gridWidth));
        if (gridWidth <= 0 || gridHeight <= 0) return;
        plateGrid.resize(gridWidth, gridHeight);
        plateGrid.layout();
        double fit = Math.min(width / gridWidth, height / gridHeight);
        double scale = fit * ZOOM_LEVELS[zoomLevel];
        plateScale.setX(scale);
        plateScale.setY(scale);
        double contentWidth = Math.max(viewportWidth, Math.ceil(gridWidth * scale));
        double contentHeight = Math.max(viewportHeight, Math.ceil(gridHeight * scale));
        canvas.setPrefSize(contentWidth, contentHeight);
        positionPlate();
    }

    private void positionPlate() {
        plateGrid.setLayoutX(freeWidth() * alignmentX);
        plateGrid.setLayoutY(freeHeight() * alignmentY);
    }

    private double freeWidth() {
        return Math.max(0, canvas.getWidth() - plateGrid.getWidth() * plateScale.getX());
    }

    private double freeHeight() {
        return Math.max(0, canvas.getHeight() - plateGrid.getHeight() * plateScale.getY());
    }

    private GridPane grid(BiConsumer<HcsPlate.Well, Integer> openWell) {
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
                    tile.button().setOnAction(event -> openWell.accept(well, time.getValue() == null ? 0 : time.getValue()));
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

    void highlight(Map<String, HcsSelection.Cell> cells) {
        var selected = javafx.css.PseudoClass.getPseudoClass("marked");
        tiles.forEach((id, tile) -> {
            boolean marked = cells.getOrDefault(id, HcsSelection.EMPTY).selected();
            tile.button().pseudoClassStateChanged(selected, marked);
            tile.button().setAccessibleText(id + (marked ? " selected" : " not selected"));
        });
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
        int frame = time.getValue() == null ? -1 : time.getValue();
        var previews = cache.computeIfAbsent(new PreviewKey(selected, frame), key -> new HashMap<>());
        while (cache.size() > 5) cache.pollFirstEntry();
        var known = Map.copyOf(previews);
        var current = generation;
        var wells = java.util.List.copyOf(plate.wells().values());
        tiles.forEach((id, tile) -> show(id, known.get(id)));
        loading = new Task<>() {
            @Override protected Void call() throws Exception {
                int done = 0, failed = 0;
                int concurrent = plate.remote() == null && plate.incucyte() == null ? 1 : 4;
                try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    try {
                        for (int start = 0; start < wells.size() && !isCancelled(); start += concurrent) {
                            var batch = wells.subList(start, Math.min(start + concurrent, wells.size()));
                            var pending = new ArrayList<Future<Cached>>(batch.size());
                            for (var well : batch) {
                                var cached = known.get(well.id());
                                pending.add(cached == null && concurrent > 1 ? pool.submit(() -> render(well, selected, frame)) : null);
                            }
                            for (int i = 0; i < batch.size() && !isCancelled(); i++) {
                                var well = batch.get(i);
                                var id = well.id();
                                var result = known.get(id);
                                if (result == null) {
                                    var job = pending.get(i);
                                    var preview = job == null ? render(well, selected, frame) : job.get();
                                    result = preview;
                                    Platform.runLater(() -> {
                                        if (generation != current) return;
                                        if (preview.error() == null && preview.missing() == 0) previews.put(id, preview);
                                        show(id, preview);
                                    });
                                }
                                if (result.error() != null) failed++;
                                done++;
                                updateProgress(done, wells.size());
                                updateMessage(done + " / " + wells.size() + " wells");
                            }
                        }
                    } finally {
                        pool.shutdownNow();
                    }
                }
                if (isCancelled()) return null;
                updateProgress(1, 1);
                updateMessage(failed == 0 ? done + " wells loaded" : done - failed + " wells loaded · " + failed + " unavailable");
                return null;
            }
        };
        progress.progressProperty().bind(loading.progressProperty());
        status.textProperty().bind(loading.messageProperty());
        var task = loading;
        task.setOnFailed(event -> {
            if (generation != current) return;
            status.textProperty().unbind();
            status.setText(HcsIntegrity.message(task.getException()));
        });
        executor.execute(loading);
    }

    private Cached render(HcsPlate.Well well, Mode selected, int frame) {
        try {
            var preview = HcsWellOverview.render(plate, well, selected == Mode.ALL, frame);
            var image = preview.image() == null ? null : SwingFXUtils.toFXImage(preview.image(), null);
            return new Cached(image, preview.fields(), preview.missing(), null);
        } catch (IOException | IllegalArgumentException error) {
            return new Cached(null, 0, 0, HcsIntegrity.message(error));
        }
    }

    private void show(String id, Cached preview) {
        var tile = tiles.get(id);
        tile.image().setImage(preview == null ? null : preview.image());
        tile.button().setTooltip(preview == null ? null : new Tooltip(preview.error() != null
                ? id + " · " + preview.error() : id + " · " + preview.fields() + " fields"
                + (preview.missing() == 0 ? "" : " · " + preview.missing() + " thumbnails unavailable")));
    }
}
