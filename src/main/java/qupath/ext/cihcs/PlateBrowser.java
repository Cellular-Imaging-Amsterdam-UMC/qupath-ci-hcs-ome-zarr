package qupath.ext.cihcs;

import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.commands.Commands;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.images.ImageData;

import java.awt.image.BufferedImage;
import java.io.IOException;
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
    private final Map<java.net.URI, TreeItem<Node>> plates = new LinkedHashMap<>();
    private final Map<String, HcsLabels.Overlay> overlays = new LinkedHashMap<>();
    private final Map<TreeItem<Node>, List<HcsPlate.Field>> loadedWells = new LinkedHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(3, runnable -> {
        var thread = new Thread(runnable, "ci-hcs-preview");
        thread.setDaemon(true);
        return thread;
    });
    private final TreeItem<Node> root = new TreeItem<>();
    private final TreeView<Node> tree = new TreeView<>(root);
    private final Label status = new Label("Open an HCS plate to browse its wells.");
    private final Label wellTitle = new Label("Well overview");
    private final ComboBox<Integer> fieldTime = new ComboBox<>();
    private final Map<java.net.URI, Integer> selectedTimes = new LinkedHashMap<>();
    private boolean changingTimeOptions;
    private final TilePane previews = new TilePane(7, 7);
    private final FlowPane labelOptions = new FlowPane(7, 5);
    private final Button closePlateButton = HcsUi.button("Close plate", "close");
    private final Button mapButton = HcsUi.button("Plate map…", "plate");
    private final Button overviewButton = HcsUi.button("Plate overview", "plate");
    private final Button typeButton = HcsUi.button("Image type…", "plate");
    private final Button calibrationButton = HcsUi.button("Calibration…", "plate");
    private final Button addToProject = HcsUi.button("Add to project", "save");
    private final Slider opacity = new Slider(0, 100, 45);
    private final CheckBox showLabels = new CheckBox("Show labels");
    private final MenuButton addLabels = new MenuButton("Import objects", HcsUi.icon("images", 18));
    private final VBox imageControls;
    private HcsInlinePreview inlinePreview;
    private final Label previewCalibration = new Label();
    private final Button closePreviewButton = HcsUi.button("Close preview", "close");
    private Task<?> thumbTask;
    private TreeItem<Node> activeWell;
    private HcsPlate activePlate;

    PlateBrowser(QuPathGUI gui) {
        this.gui = gui;
        setPadding(new Insets(8));
        setSpacing(8);
        HcsUi.style(this);

        var openPlateButtons = HcsUi.plateChooser(gui.getStage(), this::selectedPlate, this::openPlate, this::openRemotePlate);
        mapButton.setDisable(true);
        mapButton.setOnAction(event -> showMap(false));
        overviewButton.setDisable(true);
        overviewButton.setOnAction(event -> showMap(true));
        typeButton.setDisable(true);
        typeButton.setOnAction(event -> {
            var plate = activePlate;
            if (plate != null) chooseImageType(plate, () -> updatePlateType(plate));
        });
        calibrationButton.setDisable(true);
        calibrationButton.setOnAction(event -> chooseCalibration());
        closePlateButton.setDisable(true);
        closePlateButton.setOnAction(event -> closePlate());
        var actions = new VBox(5, openPlateButtons, HcsUi.buttonRow(mapButton, overviewButton, CiGuide.help()),
                HcsUi.buttonRow(typeButton, calibrationButton, closePlateButton));

        tree.setShowRoot(false);
        tree.setMinHeight(100);
        tree.getSelectionModel().selectedItemProperty().addListener((obs, previous, next) -> select(next));
        tree.setOnMouseClicked(event -> {
            if (event.getButton() != javafx.scene.input.MouseButton.PRIMARY || event.getClickCount() != 1) return;
            var selected = tree.getSelectionModel().getSelectedItem();
            if (selected == null || selected.getValue().field() == null) return;
            for (var node = event.getPickResult().getIntersectedNode(); node != null && node != tree; node = node.getParent()) {
                if (node instanceof TreeCell<?> cell) {
                    if (cell.getTreeItem() == selected) openField(selected.getValue().plate(), selected.getValue().field());
                    break;
                }
            }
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
        fieldTime.setId("ci-hcs-field-time");
        fieldTime.setAccessibleText("Field thumbnail time point");
        HcsUi.plateTimes(fieldTime, null, 0);
        fieldTime.valueProperty().addListener((obs, previous, time) -> {
            if (changingTimeOptions || time == null || activePlate == null) return;
            selectedTimes.put(activePlate.location(), time);
            if (activeWell != null && loadedWells.containsKey(activeWell)) thumbnails(activeWell.getValue(), loadedWells.get(activeWell));
            if (displayViewer().getServer() instanceof HcsImageServer server && server.plate().location().equals(activePlate.location()))
                displayViewer().setTPosition(time);
        });
        var overview = new VBox(4, new FlowPane(6, 4, wellTitle, fieldTime), scroll);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        var split = new SplitPane(tree, overview);
        split.setOrientation(javafx.geometry.Orientation.VERTICAL);
        split.setDividerPositions(0.52);

        opacity.setPrefWidth(90);
        opacity.setAccessibleText("Label opacity");
        opacity.valueProperty().addListener((obs, before, value) ->
                overlays.values().forEach(overlay -> overlay.opacity((float) (value.doubleValue() / 100))));
        showLabels.setOnAction(event -> updateLabelControls(displayViewer().getImageData()));
        addToProject.setOnAction(event -> addCurrentToProject());
        closePreviewButton.setOnAction(event -> closePreview());
        previewCalibration.visibleProperty().bind(closePreviewButton.visibleProperty());
        previewCalibration.managedProperty().bind(previewCalibration.visibleProperty());
        closePreviewButton.managedProperty().bind(closePreviewButton.visibleProperty());
        closePreviewButton.setVisible(false);
        imageControls = new VBox(5, previewCalibration, new FlowPane(7, 5, showLabels, new Label("Opacity"), opacity),
                new FlowPane(7, 5, addToProject, addLabels, closePreviewButton), labelOptions);
        gui.imageDataProperty().addListener((obs, old, image) -> nativeViewerChanged());
        gui.viewerProperty().addListener((obs, old, viewer) -> nativeViewerChanged());
        gui.showAnalysisPaneProperty().addListener((obs, previous, shown) -> {
            if (!shown) closePreview();
        });
        gui.projectProperty().addListener((obs, old, project) -> {
            closePreview();
            updateRegistration(displayViewer().getImageData());
        });
        gui.readOnlyProperty().addListener((obs, old, readOnly) -> updateRegistration(displayViewer().getImageData()));

        status.setWrapText(true);
        VBox.setVgrow(split, Priority.ALWAYS);
        getChildren().addAll(actions, split, imageControls, status);
        updateLabelControls(gui.getImageData());
    }

    Path selectedPlate() { return activePlate == null ? null : activePlate.root(); }

    HcsPlate activePlate() { return activePlate; }

    void choosePlate() { HcsUi.chooseZarr(gui.getStage(), selectedPlate(), this::openPlate); }

    void chooseExperiment() { HcsUi.chooseExperiment(gui.getStage(), selectedPlate(), this::openPlate); }

    void chooseIncucyte() { HcsUi.chooseIncucyte(gui.getStage(), selectedPlate(), this::openRemotePlate); }

    private void openRemotePlate(java.net.URI uri) {
        status.setText("Reading plate metadata…");
        submit(() -> HcsPlate.open(uri), plate -> chooseImageType(plate, () -> {
            installPlate(plate, true);
            HcsUi.rememberPlateParent(plate);
        }), this::report);
    }

    private void openPlate(Path path) {
        status.setText("Reading plate metadata…");
        submit(() -> HcsPlate.open(path),
                plate -> chooseImageType(plate, () -> {
                    installPlate(plate, true);
                    HcsUi.rememberPlateParent(plate);
                }), this::report);
    }

    private void chooseImageType(HcsPlate plate, Runnable confirmed) {
        submit(() -> HcsImageTypes.options(plate), options -> {
            var chosen = HcsImageTypes.choose(gui.getStage(), plate, options);
            if (chosen.isPresent()) confirmed.run();
            else status.setText("Plate image type selection cancelled.");
        }, this::report);
    }

    private void updatePlateType(HcsPlate plate) {
        typeButton.setTooltip(new Tooltip("Plate image type: " + HcsImageTypes.preferred(plate)));
    }

    private void chooseCalibration() {
        var plate = activePlate;
        if (plate == null) return;
        submit(() -> {
            for (var well : plate.wells().values()) {
                var fields = plate.fields(well);
                if (!fields.isEmpty()) try (var server = new HcsImageServer(plate, fields.getFirst())) {
                    return server.hcsMetadata();
                }
            }
            throw new java.io.IOException("No field is available to read this plate's calibration.");
        }, metadata -> {
            if (!HcsPlateCalibration.choose(gui.getStage(), plate, metadata)) return;
            var displayed = displayViewer().getImageData();
            var open = new java.util.LinkedHashSet<ImageData<BufferedImage>>();
            for (var viewer : gui.getAllViewers()) open.add(viewer.getImageData());
            open.add(displayed);
            for (var image : open) {
                if (image != null && image.getServer() instanceof HcsImageServer server
                        && server.plate().location().equals(plate.location())) {
                    var changed = image.isChanged();
                    server.hcsMetadata().updateCalibration(image);
                    image.setChanged(changed);
                    if (image == displayed) updatePreviewCalibration(image);
                }
            }
        }, this::report);
    }

    void installPlate(HcsPlate plate, boolean select) {
        var item = plates.get(plate.location());
        if (item == null) {
            item = new TreeItem<>(new Node(plate.pico() == null ? plate.name() : plate.name() + " · " + plate.root().getParent().getFileName(), plate, null, null), HcsUi.icon("plate", 16));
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
            plates.put(plate.location(), item);
            root.getChildren().add(item);
        }
        if (select) {
            tree.getSelectionModel().select(item);
            status.setText(plate.wells().size() + " wells with recorded images");
        }
    }

    private void closePlate() {
        var plate = activePlate;
        if (plate == null) return;
        try {
            var viewer = gui.getViewer();
            var shown = viewer.getImageData();
            boolean closeImage = fromPlate(shown, plate);
            if (closeImage && !mayReplace(shown)) return;
            if (inlinePreview != null && fromPlate(inlinePreview.viewer().getImageData(), plate)) closePreview();
            if (closeImage) viewer.setImageData(null);

            loadedWells.keySet().removeIf(item -> item.getValue().plate().location().equals(plate.location()));
            tree.getSelectionModel().clearSelection();
            root.getChildren().remove(plates.remove(plate.location()));
            if (tree.getSelectionModel().getSelectedItem() == null) select(null);
            status.setText("Closed " + plate.name());
        } catch (Exception error) { report(error); }
    }

    private static boolean fromPlate(ImageData<BufferedImage> image, HcsPlate plate) {
        return image != null && image.getServer() instanceof HcsImageServer server
                && server.plate().location().equals(plate.location());
    }

    private boolean isOpen(TreeItem<Node> item) {
        var branch = item;
        while (branch.getParent() != null && branch.getParent() != root) branch = branch.getParent();
        return plates.get(item.getValue().plate().location()) == branch;
    }

    private void select(TreeItem<Node> item) {
        var node = item == null ? null : item.getValue();
        var previousPlate = activePlate;
        activePlate = node == null ? null : node.plate();
        if (previousPlate != activePlate) {
            changingTimeOptions = true;
            HcsUi.plateTimes(fieldTime, activePlate, activePlate == null ? 0 : selectedTimes.getOrDefault(activePlate.location(), 0));
            changingTimeOptions = false;
        }
        closePlateButton.setDisable(activePlate == null);
        mapButton.setDisable(activePlate == null);
        overviewButton.setDisable(activePlate == null);
        typeButton.setDisable(activePlate == null);
        calibrationButton.setDisable(activePlate == null);
        if (activePlate != null) updatePlateType(activePlate);
        var well = node == null || node.well() == null ? null : node.field() == null ? item : item.getParent();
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
            if (!isOpen(item)) return;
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
        int time = node.plate().incucyte() == null ? -1 : selectedTimes.getOrDefault(node.plate().location(), 0);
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
            var plate = node.plate();
            int batchSize = plate.remote() == null ? 1 : HcsThumbnail.REQUEST_WINDOW;
            for (int start = 0; start < fields.size() && !Thread.currentThread().isInterrupted(); start += batchSize) {
                var batch = fields.subList(start, Math.min(start + batchSize, fields.size()));
                var pending = plate.remote() == null ? null : HcsThumbnail.request(plate, batch);
                for (int i = 0; i < batch.size(); i++) {
                    var card = cards.get(start + i);
                    var preview = HcsThumbnail.preview(pending == null ? null : pending.get(i), plate, batch.get(i), time);
                    var thumbnail = preview.image() == null ? null : SwingFXUtils.toFXImage(preview.image(), null);
                    Platform.runLater(() -> {
                        if (!previews.getChildren().contains(card)) return;
                        ((ImageView) card.getGraphic()).setImage(thumbnail);
                        if (preview.error() != null) card.setTooltip(new Tooltip(preview.error()));
                    });
                }
            }
            return null;
        }, ignored -> {}, this::report);
    }

    private void openField(HcsPlate plate, HcsPlate.Field field) {
        try {
            var project = gui.getProject();
            var existing = HcsProjects.find(project, plate, field);
            if (existing == null) {
                preview(plate, field);
                return;
            }

            for (var other : gui.getAllViewers()) {
                if (other.getImageData() != null && project.getEntry(other.getImageData()) == existing) {
                    gui.getViewerManager().setActiveViewer(other);
                    closePreview();
                    if (plate.incucyte() != null) other.setTPosition(selectedTimes.getOrDefault(plate.location(), 0));
                    status.setText(field.label(plate));
                    return;
                }
            }
            var viewer = gui.getViewer();
            if (!mayReplace(viewer.getImageData())) return;
            var fresh = !existing.hasImageData();
            var data = existing.readImageData();
            if (data.getServer() instanceof HcsImageServer server) {
                if (fresh) {
                    var type = HcsImageTypes.preferred(plate);
                    data.setImageType(HcsImageTypes.compatible(type, server.nChannels()));
                    server.hcsMetadata().applyDetails(data);
                }
                data.setChanged(false);
            }
            try {
                viewer.setImageData(data);
                if (fresh && data.getServer() instanceof HcsImageServer server) {
                    viewer.setZPosition(server.hcsMetadata().z());
                    viewer.setTPosition(server.hcsMetadata().t());
                }
                if (plate.incucyte() != null) viewer.setTPosition(selectedTimes.getOrDefault(plate.location(), 0));
                viewer.zoomToFit();
            } catch (Exception error) {
                if (viewer.getImageData() != data) data.getServer().close();
                throw error;
            }
            closePreview();
            status.setText(field.label(plate));
        } catch (Exception error) { report(error); }
    }

    private QuPathViewer displayViewer() { return inlinePreview == null ? gui.getViewer() : inlinePreview.viewer(); }

    private void nativeViewerChanged() {
        if (inlinePreview != null) closePreview();
        else updateLabelControls(gui.getImageData());
        var viewer = gui.getViewer();
        var image = viewer.getImageData();
        if (image == null || !(image.getServer() instanceof HcsImageServer server)) return;
        Platform.runLater(() -> {
            if (viewer.getImageData() != image) return;
            var changed = image.isChanged();
            try {
                server.hcsMetadata().updateCalibration(image);
                HcsContrast.apply(viewer, server, true);
            } catch (Exception error) { report(error); }
            finally { image.setChanged(changed); }
        });
    }

    private void preview(HcsPlate plate, HcsPlate.Field field) throws Exception {
        var current = inlinePreview == null ? null : inlinePreview.viewer().getImageData();
        if (current != null && current.getServer() instanceof HcsImageServer active
                && active.plate().location().equals(plate.location()) && active.field().path().equals(field.path())) {
            if (plate.incucyte() != null) inlinePreview.viewer().setTPosition(selectedTimes.getOrDefault(plate.location(), 0));
            inlinePreview.top();
            return;
        }
        var server = new HcsImageServer(plate, field);
        var data = server.createImageData(HcsImageTypes.preferred(plate));
        try {
            if (inlinePreview == null) {
                var main = mainViewer();
                if (main == null) throw new IOException("Open a viewer in the main QuPath window to preview an HCS field.");
                inlinePreview = new HcsInlinePreview(gui, main, this::closePreview);
            }
            var preview = inlinePreview.viewer();
            preview.setImageData(data);
            preview.setZPosition(server.hcsMetadata().z());
            preview.setTPosition(selectedTimes.getOrDefault(plate.location(), server.hcsMetadata().t()));
            HcsContrast.apply(preview, server, false);
            preview.zoomToFit();
            data.setChanged(false);
            closePreviewButton.setVisible(true);
            updateLabelControls(data);
            updatePreviewCalibration(data);
            inlinePreview.top();
            status.setText(field.label(plate));
        } catch (Exception error) {
            if (inlinePreview == null || inlinePreview.viewer().getImageData() != data) server.close();
            closePreview();
            throw error;
        } finally {
            if (current != null && (inlinePreview == null || inlinePreview.viewer().getImageData() != current))
                current.getServer().close();
        }
    }

    private QuPathViewer mainViewer() {
        var current = gui.getViewer();
        if (inMainWindow(current)) return current;
        return gui.getAllViewers().stream().filter(this::inMainWindow).findFirst().orElse(null);
    }

    private boolean inMainWindow(QuPathViewer viewer) {
        return viewer != null && viewer.getView().getScene() != null
                && viewer.getView().getScene().getWindow() == gui.getStage();
    }

    void closePreview() {
        var preview = inlinePreview;
        if (preview == null) return;
        var image = preview.viewer().getImageData();
        inlinePreview = null;
        closePreviewButton.setVisible(false);
        previewCalibration.setText("");
        updateLabelControls(gui.getImageData());
        preview.close();
        if (image != null && gui.getAllViewers().stream().noneMatch(viewer -> viewer.getImageData() == image)) {
            try { image.getServer().close(); }
            catch (Exception error) { report(error); }
        }
    }

    private void updatePreviewCalibration(ImageData<BufferedImage> image) {
        var calibration = image.getServer().getPixelCalibration();
        var scale = calibration.hasPixelSizeMicrons()
                ? String.format(java.util.Locale.ROOT, "%s × %s µm/px", calibration.getPixelWidthMicrons(), calibration.getPixelHeightMicrons())
                : "Pixel size unspecified";
        previewCalibration.setText(scale);
    }

    private boolean mayReplace(ImageData<BufferedImage> current) throws IOException {
        if (current == null || !current.isChanged() || gui.isReadOnly()) return true;
        var dialog = new Alert(Alert.AlertType.CONFIRMATION, "Save changes to the current image before opening another field?",
                ButtonType.YES, ButtonType.NO, ButtonType.CANCEL);
        dialog.initOwner(gui.getStage());
        dialog.setTitle("Save changes");
        var choice = dialog.showAndWait().orElse(ButtonType.CANCEL);
        if (choice == ButtonType.NO) return true;
        if (choice != ButtonType.YES || !Commands.promptToSaveImageData(gui, current, true)) return false;
        if (gui.getProject() != null) gui.getProject().syncChanges();
        return true;
    }

    private void addCurrentToProject() {
        var viewer = displayViewer();
        var image = viewer.getImageData();
        var project = gui.getProject();
        if (image == null || !(image.getServer() instanceof HcsImageServer server) || project == null || gui.isReadOnly()) return;
        try {
            if (HcsProjects.find(project, server.plate(), server.field()) != null) {
                openField(server.plate(), server.field());
                return;
            }
            var main = mainViewer();
            if (main == null) throw new IOException("Open a viewer in the main QuPath window.");
            if (viewer != main && !mayReplace(main.getImageData())) return;
            var z = viewer.getZPosition();
            var t = viewer.getTPosition();
            HcsProjects.addPreview(gui, project, server, image);
            if (viewer != main) {
                main.setImageData(image);
                gui.getViewerManager().setActiveViewer(main);
                main.setZPosition(z);
                main.setTPosition(t);
                main.zoomToFit();
                closePreview();
            } else updateRegistration(image);
            status.setText("Added " + server.field().label(server.plate()) + " to the project.");
        } catch (Exception error) { report(error); }
    }

    private boolean registered(ImageData<BufferedImage> image) {
        var project = gui.getProject();
        return image != null && project != null && project.getEntry(image) != null;
    }

    private void updateRegistration(ImageData<BufferedImage> image) {
        var hasProject = gui.getProject() != null && !gui.isReadOnly();
        var isHcs = image != null && image.getServer() instanceof HcsImageServer;
        var added = isHcs && registered(image);
        boolean hasExisting = !added && isHcs && hasProject && image.getServer() instanceof HcsImageServer server
                && HcsProjects.find(gui.getProject(), server.plate(), server.field()) != null;
        addToProject.setText(hasExisting ? "Open project image" : "Add to project");
        addToProject.setDisable(!hasProject || !isHcs || added);
        addToProject.setTooltip(new Tooltip(added ? "This field is in the project." : "Add the current field to a writable project."));
        addLabels.setDisable(!hasProject || !added || addLabels.getItems().isEmpty());
        addLabels.setTooltip(new Tooltip(added ? "Import segmentation labels as QuPath objects." : "Add the image to the project first."));
    }

    private void showMap(boolean openOverview) {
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
                    var condition = plate.incucyte() == null ? null : plate.incucyte().condition(id);
                    var code = plate.incucyte() == null ? "" : plate.incucyte().codes().getOrDefault(id, "");
                    button.getStyleClass().add(code.equals("CTL") ? "ci-hcs-control" : "ci-hcs-compound");
                    button.setOnAction(event -> {
                        selectWell(plate, well);
                        dialog.close();
                    });
                    submit(() -> plate.fields(well).size(), count -> {
                        button.setText(id + "\n" + (code.isBlank() ? count : code));
                        button.setTooltip(new Tooltip(count + " fields" + (condition == null ? "" : "\n" + condition)));
                    }, error -> button.setTooltip(new Tooltip(error.getMessage())));
                }
                grid.add(button, x + 1, y + 1);
            }
        }
        var overview = new HcsPlateOverview(plate, executor, selectedTimes.getOrDefault(plate.location(), 0), (well, time) -> {
            selectWell(plate, well);
            if (plate.incucyte() != null) fieldTime.getSelectionModel().select(time.intValue());
            dialog.close();
        });
        var overviewTab = new Tab("Plate overview", overview);
        overviewTab.setId("ci-hcs-overview-tab");
        var tabs = new TabPane(new Tab("Plate map", HcsUi.scroll(grid)), overviewTab);
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        overviewTab.selectedProperty().addListener((obs, previous, selected) -> overview.setShowing(selected));
        dialog.setOnHidden(event -> overview.setShowing(false));
        if (openOverview) tabs.getSelectionModel().select(overviewTab);
        var body = new VBox(6, HcsUi.heading(plate.name()), tabs);
        VBox.setVgrow(tabs, Priority.ALWAYS);
        dialog.getDialogPane().setContent(body);
        boolean dense = plate.columns().size() > 12;
        HcsUi.sizeDialogToScreen(dialog, gui.getStage(), (dense ? 1160 : 970) * 1.4, (dense ? 870 : 740) * 1.4);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.show();
    }

    private void selectWell(HcsPlate plate, HcsPlate.Well well) {
        var parent = plates.get(plate.location());
        if (parent == null) return;
        for (var row : parent.getChildren()) for (var item : row.getChildren()) {
            if (!well.equals(item.getValue().well())) continue;
            row.setExpanded(true);
            tree.getSelectionModel().select(item);
            tree.scrollTo(tree.getRow(item));
            return;
        }
    }

    void showQuality() {
        var plate = activePlate;
        if (plate == null && displayViewer().getImageData() != null
                && displayViewer().getImageData().getServer() instanceof HcsImageServer hcs) plate = hcs.plate();
        if (plate == null) {
            HcsUi.error(gui.getStage(), new IllegalStateException("Open and select an HCS plate to check its quality."));
            return;
        }
        HcsQualityDialog.show(gui, plate);
    }

    private void updateLabelControls(ImageData<BufferedImage> image) {
        overlays.values().forEach(HcsLabels.Overlay::close);
        overlays.clear();
        labelOptions.getChildren().clear();
        addLabels.getItems().clear();
        updateRegistration(image);
        showLabels.setDisable(true);
        opacity.setDisable(true);
        if (image == null || !(image.getServer() instanceof HcsImageServer server)) return;
        try {
            var names = HcsLabels.names(server);
            showLabels.setDisable(names.isEmpty());
            opacity.setDisable(names.isEmpty() || !showLabels.isSelected());
            var cellLayers = HcsLabels.CellLayers.from(names);
            if (cellLayers != null) {
                var cells = new MenuItem("QuPath cells (cell + nucleus + cytoplasm)", HcsUi.icon("images", 16));
                cells.setOnAction(event -> importObjects(image, HcsLabels.COMBINED_CELLS, "cells",
                        (z, t) -> HcsLabels.cells(server, cellLayers, z, t)));
                addLabels.getItems().addAll(cells, new SeparatorMenuItem());
            }
            for (var name : names) {
                var text = name.replaceFirst("^labels_", "").replace('_', ' ');
                var item = new MenuItem(text);
                item.setOnAction(event -> importObjects(image, name, "detections",
                        (z, t) -> HcsLabels.objects(server, name, z, t)));
                addLabels.getItems().add(item);
                var box = new CheckBox(text);
                box.setDisable(!showLabels.isSelected());
                box.setOnAction(event -> {
                    if (box.isSelected()) {
                        try {
                            var viewer = displayViewer();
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
            updateRegistration(image);
        } catch (Exception error) { report(error); }
    }

    private void importObjects(ImageData<BufferedImage> image, String name, String kind, ObjectReader read) {
        if (!registered(image) || gui.isReadOnly()) return;
        var viewer = gui.getViewer();
        int z = viewer.getZPosition(), t = viewer.getTPosition();
        if (HcsLabels.alreadyImported(image, name, z, t)) {
            status.setText("This label layer was already imported for the current plane.");
            return;
        }
        status.setText("Tracing " + name + "…");
        submit(() -> read.read(z, t), objects -> {
            if (viewer.getImageData() != image || gui.isReadOnly() || !registered(image)) return;
            if (HcsLabels.alreadyImported(image, name, z, t)) return;
            image.getHierarchy().addObjects(objects);
            status.setText("Imported " + objects.size() + " " + kind);
        }, this::report);
    }

    @FunctionalInterface
    private interface ObjectReader {
        List<qupath.lib.objects.PathObject> read(int z, int t) throws java.io.IOException;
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
