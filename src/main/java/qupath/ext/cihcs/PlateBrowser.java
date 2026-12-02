package qupath.ext.cihcs;

import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import javafx.stage.DirectoryChooser;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class PlateBrowser extends VBox {
    private record Node(String text, HcsPlate plate, HcsPlate.Well well, HcsPlate.Field field) {
        @Override public String toString() { return text; }
    }

    private final QuPathGUI gui;
    private final Map<Path, TreeItem<Node>> plates = new LinkedHashMap<>();
    private final Map<String, HcsLabels.Overlay> overlays = new LinkedHashMap<>();
    private final Map<TreeItem<Node>, List<HcsPlate.Field>> loadedWells = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(3, runnable -> {
        var thread = new Thread(runnable, "ci-hcs-preview");
        thread.setDaemon(true);
        return thread;
    });
    private final TreeItem<Node> root = new TreeItem<>();
    private final TreeView<Node> tree = new TreeView<>(root);
    private final Label status = new Label("Open an OME-Zarr HCS plate to browse its wells.");
    private final Label wellTitle = new Label("Well overview");
    private final TilePane previews = new TilePane(7, 7);
    private final FlowPane labelOptions = new FlowPane(7, 5);
    private final Button mapButton = HcsUi.button("Plate map…", "plate");
    private final Slider opacity = new Slider(0, 100, 45);
    private final CheckBox showLabels = new CheckBox("Show labels");
    private final MenuButton addLabels = new MenuButton("Import objects", HcsUi.icon("images", 18));
    private Task<?> thumbTask;
    private TreeItem<Node> activeWell;
    private HcsPlate activePlate;

    PlateBrowser(QuPathGUI gui) {
        this.gui = gui;
        setPadding(new Insets(8));
        setSpacing(8);
        HcsUi.style(this);

        var open = HcsUi.button("Open plate…", "open");
        open.setOnAction(event -> choosePlate());
        mapButton.setDisable(true);
        mapButton.setOnAction(event -> showMap());
        var actions = new FlowPane(7, 5, open, mapButton);

        tree.setShowRoot(false);
        tree.setMinHeight(100);
        tree.getSelectionModel().selectedItemProperty().addListener((obs, previous, next) -> select(next));
        tree.setOnMouseClicked(event -> {
            var selected = tree.getSelectionModel().getSelectedItem();
            if (event.getClickCount() == 2 && selected != null && selected.getValue().field() != null)
                openField(selected.getValue().plate(), selected.getValue().field());
        });
        tree.setOnKeyPressed(event -> {
            var selected = tree.getSelectionModel().getSelectedItem();
            if (event.getCode() == javafx.scene.input.KeyCode.ENTER && selected != null && selected.getValue().field() != null)
                openField(selected.getValue().plate(), selected.getValue().field());
        });

        previews.setPadding(new Insets(3));
        previews.setPrefTileWidth(105);
        previews.setPrefTileHeight(99);
        var scroll = HcsUi.scroll(previews);
        scroll.setMinHeight(90);
        var overview = new VBox(4, wellTitle, scroll);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        var split = new SplitPane(tree, overview);
        split.setOrientation(javafx.geometry.Orientation.VERTICAL);
        split.setDividerPositions(0.52);

        opacity.setPrefWidth(90);
        opacity.setAccessibleText("Label opacity");
        opacity.valueProperty().addListener((obs, before, value) ->
                overlays.values().forEach(overlay -> overlay.opacity((float) (value.doubleValue() / 100))));
        showLabels.setOnAction(event -> updateLabelControls(gui.getImageData()));
        var labels = new VBox(5, new FlowPane(7, 5, showLabels, new Label("Opacity"), opacity, addLabels), labelOptions);
        gui.imageDataProperty().addListener((obs, old, image) -> updateLabelControls(image));
        gui.viewerProperty().addListener((obs, old, viewer) -> updateLabelControls(gui.getImageData()));
        gui.projectProperty().addListener((obs, old, project) -> findProjectPlates());

        status.setWrapText(true);
        VBox.setVgrow(split, Priority.ALWAYS);
        getChildren().addAll(actions, split, labels, status);
        updateLabelControls(gui.getImageData());
        findProjectPlates();
    }

    Path selectedPlate() { return activePlate == null ? null : activePlate.root(); }

    void choosePlate() {
        var chooser = new DirectoryChooser();
        chooser.setTitle("Open an OME-Zarr HCS plate");
        if (activePlate != null) chooser.setInitialDirectory(activePlate.root().getParent().toFile());
        var file = chooser.showDialog(gui.getStage());
        if (file != null) {
            status.setText("Reading plate metadata…");
            submit(() -> HcsPlate.open(file.toPath()), plate -> installPlate(plate, true), this::report);
        }
    }

    void installPlate(HcsPlate plate, boolean select) {
        var item = plates.get(plate.root());
        if (item == null) {
            item = new TreeItem<>(new Node(plate.name(), plate, null, null), HcsUi.icon("plate", 16));
            for (var row : plate.rows()) {
                var branch = new TreeItem<>(new Node(row, plate, null, null));
                for (var well : plate.wells().values()) if (row.equals(well.row())) {
                    var child = new TreeItem<>(new Node(HcsPlate.displayColumn(well.column()), plate, well, null));
                    child.getChildren().add(new TreeItem<>(new Node("Loading fields…", plate, well, null)));
                    child.expandedProperty().addListener((obs, before, expanded) -> {
                        if (expanded) loadWell(child, false);
                    });
                    branch.getChildren().add(child);
                }
                if (!branch.getChildren().isEmpty()) item.getChildren().add(branch);
            }
            item.setExpanded(true);
            plates.put(plate.root(), item);
            root.getChildren().add(item);
        }
        if (select) {
            tree.getSelectionModel().select(item);
            status.setText(plate.wells().size() + " wells with recorded images");
        }
    }

    private void findProjectPlates() {
        var project = gui.getProject();
        if (project == null) return;
        var uris = new java.util.LinkedHashSet<java.net.URI>();
        for (var entry : project.getImageList()) {
            var builder = entry.getServerBuilder();
            if (builder != null) builder.getURIs().stream().filter(uri -> "file".equals(uri.getScheme())
                    && uri.getPath().endsWith(".zarr/")).forEach(uris::add);
        }
        var seen = java.util.Set.copyOf(plates.keySet());
        submit(() -> {
            var values = new ArrayList<HcsPlate>();
            for (var uri : uris) {
                try {
                    var path = HcsServerBuilder.root(uri);
                    if (!seen.contains(path) && Files.exists(path) && HcsPlate.isPlate(path)) values.add(HcsPlate.open(path));
                } catch (Exception error) {
                    org.slf4j.LoggerFactory.getLogger(PlateBrowser.class).debug("Cannot restore HCS plate {}", uri, error);
                }
            }
            return values;
        }, values -> {
            if (gui.getProject() == project) values.forEach(plate -> installPlate(plate, false));
        }, this::report);
    }

    private void select(TreeItem<Node> item) {
        if (item == null || item.getValue() == null) return;
        var node = item.getValue();
        activePlate = node.plate();
        mapButton.setDisable(false);
        var well = node.well() == null ? null : node.field() == null ? item : item.getParent();
        if (well != null && well.getParent().getValue().well() != null) well = well.getParent();
        if (well == activeWell) return;
        activeWell = well;
        if (thumbTask != null) thumbTask.cancel();
        previews.getChildren().clear();
        wellTitle.setText(well == null ? "Well overview" : "Well " + node.well().id());
        if (well != null) loadWell(well, true);
    }

    private void loadWell(TreeItem<Node> item, boolean showPreview) {
        var node = item.getValue();
        var fields = loadedWells.get(item);
        if (fields != null) {
            if (showPreview) thumbnails(node, fields);
            return;
        }
        submit(() -> node.plate().fields(node.well()), values -> {
            if (loadedWells.putIfAbsent(item, values) == null)
                item.getChildren().setAll(values.stream().map(field ->
                        new TreeItem<>(new Node("Field " + field.id(), node.plate(), node.well(), field),
                                HcsUi.icon("images", 15))).toList());
            if (showPreview && activeWell == item) thumbnails(node, values);
        }, this::report);
    }

    private void thumbnails(Node node, List<HcsPlate.Field> fields) {
        if (thumbTask != null) thumbTask.cancel();
        previews.getChildren().clear();
        wellTitle.setText("Well " + node.well().id() + " · " + fields.size() + " fields");
        var cards = new ArrayList<Button>();
        for (var field : fields) {
            var image = new ImageView();
            image.setPreserveRatio(true);
            image.setFitWidth(91);
            image.setFitHeight(74);
            var card = new Button("Field " + field.id(), image);
            card.setContentDisplay(ContentDisplay.TOP);
            card.setPrefSize(105, 99);
            card.getStyleClass().add("ci-hcs-thumb");
            card.setOnAction(event -> openField(node.plate(), field));
            cards.add(card);
        }
        previews.getChildren().addAll(cards);
        thumbTask = submit(() -> {
            for (int i = 0; i < fields.size(); i++) {
                if (Thread.currentThread().isInterrupted()) break;
                var card = cards.get(i);
                try (var server = new HcsImageServer(node.plate(), fields.get(i))) {
                    var thumbnail = SwingFXUtils.toFXImage(thumbnail(server), null);
                    Platform.runLater(() -> {
                        if (previews.getChildren().contains(card)) ((ImageView) card.getGraphic()).setImage(thumbnail);
                    });
                } catch (Exception error) {
                    Platform.runLater(() -> {
                        if (previews.getChildren().contains(card)) card.setTooltip(new Tooltip(error.getMessage()));
                    });
                }
            }
            return null;
        }, ignored -> {}, this::report);
    }

    // Read the lowest pyramid, then create a lightweight grayscale navigation preview.
    private static BufferedImage thumbnail(HcsImageServer server) throws Exception {
        var pyramid = server.pyramid();
        var array = pyramid.levels().getLast();
        var width = Math.min(array.width(), 1024);
        var height = Math.min(array.height(), 1024);
        var samples = pyramid.read(pyramid.levels().size() - 1, 0, 0, 0, 0, 0, height, width);
        int targetW = Math.min(width, 96), targetH = Math.min(height, 96);
        var image = new BufferedImage(targetW, targetH, BufferedImage.TYPE_BYTE_GRAY);
        var values = new double[targetW * targetH];
        for (int y = 0; y < targetH; y++) for (int x = 0; x < targetW; x++) {
            var offset = (y * height / targetH) * width + x * width / targetW;
            values[y * targetW + x] = switch (samples) {
                case byte[] a -> a[offset] & 0xff;
                case short[] a -> server.getPixelType().isUnsignedInteger() ? a[offset] & 0xffff : a[offset];
                default -> ((Number) java.lang.reflect.Array.get(samples, offset)).doubleValue();
            };
        }
        var sorted = values.clone();
        java.util.Arrays.sort(sorted);
        var low = sorted[sorted.length / 20];
        var high = Math.max(low + 1, sorted[sorted.length * 99 / 100]);
        for (int i = 0; i < values.length; i++)
            values[i] = Math.max(0, Math.min(255, (values[i] - low) * 255 / (high - low)));
        image.getRaster().setSamples(0, 0, targetW, targetH, 0, values);
        return image;
    }

    private void openField(HcsPlate plate, HcsPlate.Field field) {
        try {
            var project = gui.getProject();
            if (project == null || gui.isReadOnly()) {
                if (!gui.openImage(gui.getViewer(), HcsServerBuilder.previewUri(plate, field).toASCIIString(), false, false))
                    status.setText("The field was not opened.");
                return;
            }
            var plan = new HcsSelection.Plan(plate, List.of(new HcsSelection.Pick(field, null)));
            var entries = HcsProjects.add(gui, project, plan, () -> false, (fraction, message) -> {});
            if (gui.openImageEntry(entries.getFirst())) status.setText(field.label(plate));
        } catch (Exception error) { report(error); }
    }

    private void showMap() {
        var plate = activePlate;
        if (plate == null) return;
        var dialog = HcsUi.<Void>dialog(gui.getStage(), "HCS Plate map");
        var grid = new GridPane();
        grid.setPadding(new Insets(8));
        if (plate.columns().size() > 12) grid.getStyleClass().add("ci-hcs-dense");
        grid.setHgap(4);
        grid.setVgap(4);
        for (int x = 0; x < plate.columns().size(); x++)
            grid.add(new Label(HcsPlate.displayColumn(plate.columns().get(x))), x + 1, 0);
        for (int y = 0; y < plate.rows().size(); y++) {
            var row = plate.rows().get(y);
            grid.add(new Label(row), 0, y + 1);
            for (int x = 0; x < plate.columns().size(); x++) {
                var id = row + HcsPlate.displayColumn(plate.columns().get(x));
                var well = plate.wells().get(id);
                var button = new Button(id);
                button.getStyleClass().add("ci-hcs-well");
                button.setDisable(well == null);
                if (well != null) {
                    button.getStyleClass().add("ci-hcs-compound");
                    button.setOnAction(event -> {
                        var parent = plates.get(plate.root());
                        for (var branch : parent.getChildren()) for (var item : branch.getChildren())
                            if (well.equals(item.getValue().well())) {
                                branch.setExpanded(true);
                                tree.getSelectionModel().select(item);
                                tree.scrollTo(tree.getRow(item));
                                dialog.close();
                            }
                    });
                    submit(() -> plate.fields(well).size(), count -> {
                        button.setText(id + "\n" + count);
                        button.setTooltip(new Tooltip(count + " fields"));
                    }, error -> button.setTooltip(new Tooltip(error.getMessage())));
                }
                grid.add(button, x + 1, y + 1);
            }
        }
        dialog.getDialogPane().setContent(new VBox(6, HcsUi.heading(plate.name()), HcsUi.scroll(grid)));
        dialog.getDialogPane().setPrefSize(plate.columns().size() > 12 ? 1160 : 760, 600);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.show();
    }

    private void updateLabelControls(ImageData<BufferedImage> image) {
        overlays.values().forEach(HcsLabels.Overlay::close);
        overlays.clear();
        labelOptions.getChildren().clear();
        addLabels.getItems().clear();
        addLabels.setDisable(true);
        showLabels.setDisable(true);
        opacity.setDisable(true);
        if (image == null || !(image.getServer() instanceof HcsImageServer server)) return;
        installPlate(server.plate(), false);
        try {
            var names = HcsLabels.names(server);
            showLabels.setDisable(names.isEmpty());
            opacity.setDisable(names.isEmpty() || !showLabels.isSelected());
            addLabels.setDisable(names.isEmpty() || gui.isReadOnly());
            for (var name : names) {
                var text = name.replaceFirst("^labels_", "").replace('_', ' ');
                var item = new MenuItem(text);
                item.setOnAction(event -> importLabel(image, server, name));
                addLabels.getItems().add(item);
                var box = new CheckBox(text);
                box.setDisable(!showLabels.isSelected());
                box.setOnAction(event -> {
                    if (box.isSelected()) {
                        try {
                            var viewer = gui.getViewer();
                            var overlay = new HcsLabels.Overlay(viewer, server, name, executor, this::report);
                            overlay.opacity((float) (opacity.getValue() / 100));
                            overlays.put(name, overlay);
                            viewer.getCustomOverlayLayers().add(overlay);
                            viewer.repaint();
                        } catch (Exception error) { box.setSelected(false); report(error); }
                    } else {
                        var overlay = overlays.remove(name);
                        if (overlay != null) overlay.close();
                    }
                });
                labelOptions.getChildren().add(box);
            }
        } catch (Exception error) { report(error); }
    }

    private void importLabel(ImageData<BufferedImage> image, HcsImageServer server, String name) {
        var viewer = gui.getViewer();
        int z = viewer.getZPosition(), t = viewer.getTPosition();
        if (HcsLabels.alreadyImported(image, name, z, t)) {
            status.setText("This label layer was already imported for the current plane.");
            return;
        }
        status.setText("Tracing " + name + "…");
        submit(() -> HcsLabels.objects(server, name, z, t), objects -> {
            if (viewer.getImageData() != image || gui.isReadOnly()) return;
            if (HcsLabels.alreadyImported(image, name, z, t)) return;
            image.getHierarchy().addObjects(objects);
            status.setText("Imported " + objects.size() + " detections");
        }, this::report);
    }

    private void report(Exception error) { status.setText(error.getMessage() == null ? error.toString() : error.getMessage()); }

    private <T> Task<T> submit(Callable<T> read, Consumer<T> success, Consumer<Exception> onError) {
        var task = new Task<T>() {
            @Override protected T call() throws Exception { return read.call(); }
        };
        task.setOnSucceeded(event -> success.accept(task.getValue()));
        task.setOnFailed(event -> {
            var error = task.getException();
            onError.accept(error instanceof Exception exception ? exception : new IllegalStateException(error));
        });
        executor.execute(task);
        return task;
    }
}
