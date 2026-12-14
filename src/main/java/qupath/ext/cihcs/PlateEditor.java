package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import javafx.beans.property.SimpleStringProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class PlateEditor {
    private final Dialog<JsonObject> dialog;
    private final Label source = new Label("Choose an HCS plate to edit its wells.");
    private final ComboBox<HcsSources.Source> plates = new ComboBox<>();
    private final Button removePlate = HcsUi.button("Remove plate", "close");
    private final Label status = new Label();
    private final TextField content = new TextField("CTL");
    private final CheckBox importCells = new CheckBox("Import segmentation labels as QuPath objects");
    private final ComboBox<qupath.lib.images.ImageData.ImageType> imageType = new ComboBox<>();
    private final ToggleGroup mode = new ToggleGroup();
    private final RadioButton selectMode = new RadioButton("Select wells");
    private final RadioButton contentsMode = new RadioButton("Assign content");
    private final GridPane grid = new GridPane();
    private final TableView<String> table = new TableView<>();
    private final Map<String, ToggleButton> wells = new LinkedHashMap<>();
    private final VBox body;
    private final List<Button> templateButtons = new ArrayList<>();
    private HcsSelection selection;
    private HcsSources.Layout layout;
    private JsonObject saved;
    private boolean updatePending;
    private final Tab overviewTab = new Tab("Plate overview");
    private HcsPlateOverview overview;
    private HcsPlate shown;
    private final Tab mapTab = new Tab("Plate map");

    private void updateOverview() {
        var source = plates.getValue();
        var current = source == null ? null : source.plate();
        if (shown != current) {
            if (overview != null) overview.setShowing(false);
            shown = current;
            overview = null;
            overviewTab.setContent(null);
        }
        overviewTab.setDisable(current == null);
        if (!overviewTab.isSelected() || current == null) {
            if (overview != null) overview.setShowing(false);
            return;
        }
        if (overview == null) {
            overview = new HcsPlateOverview(current, command -> Thread.ofVirtual().start(command), 0,
                    (well, time) -> {
                        var button = wells.get(well.id());
                        if (button != null) button.fire();
                    });
            overviewTab.setContent(overview);
        }
        if (selection != null) overview.highlight(selection.cells);
        overview.setShowing(true);
    }

    private void plateChanged() {
        updatePlateSummary();
        updateOverview();
        var current = plates.getValue();
        for (var item : wells.entrySet()) {
            var styles = item.getValue().getStyleClass();
            styles.removeAll("ci-hcs-acquired", "ci-hcs-no-image");
            styles.add(current != null && current.plate() != null && current.plate().wells().containsKey(item.getKey())
                    ? "ci-hcs-acquired" : "ci-hcs-no-image");
        }
    }

    private PlateEditor(Window owner, JsonObject settings, HcsPlate initialPlate) {
        dialog = HcsUi.dialog(owner, "HCS Plate · Workflow settings");
        var pane = dialog.getDialogPane();
        pane.setPrefSize(1020, 770);
        pane.getButtonTypes().addAll(HcsUi.SAVE_STEP, ButtonType.CANCEL);
        var save = pane.lookupButton(HcsUi.SAVE_STEP);
        save.setDisable(true);
        save.addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try { HcsSources.read(settings()); }
            catch (Exception error) { status.setText(error.getMessage()); event.consume(); }
        });
        dialog.setResultConverter(button -> button == HcsUi.SAVE_STEP ? settings() : null);

        var choices = HcsUi.plateButtons(owner,
                () -> selection == null ? null : selection.plate.root(), this::choosePlate, this::chooseRemote);
        var choose = new FlowPane(8, 6);
        choose.getChildren().setAll(choices);
        source.setWrapText(true);
        source.setMaxWidth(Double.MAX_VALUE);
        plates.setId("ci-hcs-workflow-plates");
        plates.setAccessibleText("Selected HCS plates");
        plates.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(plates, Priority.ALWAYS);
        removePlate.setOnAction(event -> perform(this::removeSelectedPlate));
        plates.valueProperty().addListener((obs, previous, next) -> plateChanged());
        var sourceRow = new HBox(10, plates, removePlate);
        sourceRow.setAlignment(Pos.CENTER_LEFT);
        sourceRow.visibleProperty().bind(javafx.beans.binding.Bindings.isNotEmpty(plates.getItems()));
        sourceRow.managedProperty().bind(sourceRow.visibleProperty());

        var blank = action("Blank template", "plate", this::blank);
        var load = action("Open CSV…", "open", this::openCsv);
        var matrix = action("Save matrix CSV…", "save", () -> saveCsv(true));
        var list = action("Save list CSV…", "save", () -> saveCsv(false));
        templateButtons.addAll(List.of(blank, load, matrix, list));
        imageType.setAccessibleText("Plate image type");
        imageType.valueProperty().addListener((obs, previous, type) -> {
            if (selection != null && type != null) selection.imageType = type;
        });
        var templates = new FlowPane(8, 6, blank, load, matrix, list, new Label("Image type"), imageType);

        selectMode.setToggleGroup(mode);
        contentsMode.setToggleGroup(mode);
        selectMode.setSelected(true);
        content.setPrefColumnCount(7);
        content.disableProperty().bind(contentsMode.selectedProperty().not());
        content.setPromptText("E, CTL, C1…");
        var apply = HcsUi.button("Apply to selected wells", "plate");
        templateButtons.add(apply);
        apply.setOnAction(event -> perform(() -> {
            var code = code();
            for (var entry : selection.cells.entrySet())
                if (entry.getValue().selected()) entry.setValue(new HcsSelection.Cell(true, code));
            refresh();
        }));
        var acquired = action("Select acquired", "plate", () -> {
            var current=plates.getValue();
            if(current==null || current.plate()==null)return;
            selection.cells.replaceAll((id,cell) -> new HcsSelection.Cell(
                    current.plate().wells().containsKey(id),cell.content()));
            refresh();
        });
        acquired.setTooltip(new Tooltip("Replace the shared selection with wells acquired on the displayed plate."));
        templateButtons.add(acquired);
        var tools = new FlowPane(12, 6, selectMode, contentsMode, content, apply, acquired);
        importCells.setId("ci-hcs-import-labels");
        importCells.setTooltip(new Tooltip("Create cells from a cell mask, with nucleus and cytoplasm data when available."
                + " When no cells can be created, import the other available OME-Zarr labels as detections."));
        importCells.selectedProperty().addListener((obs, previous, selected) -> {
            if (selection != null) selection.importCells = selected;
        });

        grid.setHgap(4);
        grid.setVgap(4);
        grid.setPadding(new Insets(8));
        var mapScroll = HcsUi.scroll(grid);
        mapTab.setContent(mapScroll);
        overviewTab.setId("ci-hcs-workflow-overview-tab");
        overviewTab.setDisable(true);
        var tabs = new TabPane(mapTab, overviewTab, new Tab("Well list", table));
        overviewTab.selectedProperty().addListener((o, a, b) -> updateOverview());
        dialog.setOnHidden(event -> { if (overview != null) overview.setShowing(false); });
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        configureTable();
        var hint = new Label("Teal = images on this plate · grey = no images · mint outline = selected. E = unassigned · CTL = control · C1, C2, … = compounds. Click wells in either view.");
        hint.setWrapText(true);
        var labelHint = new Label("A cell mask creates cells. Other available masks become detections when no cells can be created.");
        labelHint.setWrapText(true);
        status.setWrapText(true);
        body = new VBox(10, new HBox(10, HcsUi.heading("HCS Plate"), CiGuide.help("hcs-plate")), sourceRow, choose, source, templates, tools, tabs, importCells, labelHint, hint, status);
        VBox.setVgrow(tabs, Priority.ALWAYS);
        pane.setContent(body);
        if (settings.has("platePath") || settings.has("platePaths")) perform(() -> restore(settings));
        else if (initialPlate != null) perform(() -> addPlate(initialPlate));
        refresh();
    }

    static JsonObject show(Window owner, JsonObject settings, HcsPlate initialPlate) {
        return new PlateEditor(owner, settings, initialPlate).dialog.showAndWait().orElse(null);
    }

    private Button action(String title, String icon, Action runnable) {
        var button = HcsUi.button(title, icon);
        button.setOnAction(event -> perform(runnable));
        return button;
    }

    private void configureTable() {
        var name = new TableColumn<String, String>("Well");
        name.setCellValueFactory(value -> new SimpleStringProperty(value.getValue()));
        var use = new TableColumn<String, String>("Select");
        use.setCellValueFactory(value -> new SimpleStringProperty(value.getValue()));
        use.setCellFactory(column -> new TableCell<>() {
            private final CheckBox check = new CheckBox();
            {
                check.setOnAction(event -> perform(() -> {
                    var id = getItem();
                    var old = selection.cells.get(id);
                    selection.put(id, new HcsSelection.Cell(check.isSelected(), old.content()));
                    refresh();
                }));
                setAlignment(Pos.CENTER);
            }
            @Override protected void updateItem(String id, boolean empty) {
                super.updateItem(id, empty);
                if (empty || selection == null) { setGraphic(null); return; }
                check.setDisable(!selection.acquired.contains(id) && !selection.cells.get(id).selected());
                check.setSelected(selection.cells.get(id).selected());
                check.setAccessibleText("Select " + id);
                setGraphic(check);
            }
        });
        var code = new TableColumn<String, String>("Content");
        code.setCellValueFactory(value -> new SimpleStringProperty(selection.cells.get(value.getValue()).content()));
        code.setCellFactory(javafx.scene.control.cell.TextFieldTableCell.forTableColumn());
        code.setOnEditCommit(event -> perform(() -> {
            var id = event.getRowValue();
            selection.put(id, new HcsSelection.Cell(selection.cells.get(id).selected(), event.getNewValue()));
            refresh();
        }));
        var captured = new TableColumn<String, String>("Plates with images");
        captured.setCellValueFactory(value -> new SimpleStringProperty(
                Long.toString(acquiredCount(value.getValue()))));
        table.getColumns().setAll(List.of(name, use, code, captured));
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        table.setEditable(true);
        table.setPlaceholder(new Label("Choose a plate to show its wells."));
    }

    private void install(HcsSelection next) throws java.io.IOException {
        var acquired = new LinkedHashSet<String>();
        plates.getItems().stream().map(HcsSources.Source::plate).filter(Objects::nonNull)
                .forEach(plate -> acquired.addAll(plate.wells().keySet()));
        next.acquired = acquired;
        var options = HcsImageTypes.options(next.plate);
        var selectedType = options.contains(next.imageType) ? next.imageType : qupath.lib.images.ImageData.ImageType.OTHER;
        selection = next;
        imageType.getItems().setAll(options);
        imageType.setValue(selectedType);
        next.imageType = selectedType;
        importCells.setSelected(next.importCells);
        wells.clear();
        grid.getChildren().clear();
        var columns = next.plate.columns();
        var rows = next.plate.rows();
        grid.getStyleClass().remove("ci-hcs-dense");
        if (columns.size() > 12) grid.getStyleClass().add("ci-hcs-dense");
        for (int i = 0; i < columns.size(); i++)
            grid.add(axis(HcsPlate.displayColumn(columns.get(i))), i + 1, 0);
        for (int y = 0; y < rows.size(); y++) {
            var row = rows.get(y);
            grid.add(axis(row), 0, y + 1);
            for (int x = 0; x < columns.size(); x++) {
                var id = row + HcsPlate.displayColumn(columns.get(x));
                var button = new ToggleButton();
                button.getStyleClass().add("ci-hcs-well");
                if (!next.acquired.contains(id)) button.getStyleClass().add("ci-hcs-no-image");
                button.setAccessibleText(id);
                button.setOnAction(event -> perform(() -> {
                    var old = selection.cells.get(id);
                    if (selectMode.isSelected())
                        selection.put(id, new HcsSelection.Cell(!old.selected(), old.content()));
                    else
                        selection.put(id, new HcsSelection.Cell(old.selected(), code()));
                    refresh();
                }));
                wells.put(id, button);
                grid.add(button, x + 1, y + 1);
            }
        }
        table.getItems().setAll(next.cells.keySet());
        refresh();
    }

    private static Label axis(String text) {
        var label = new Label(text);
        label.getStyleClass().add("ci-hcs-axis");
        label.setMaxWidth(Double.MAX_VALUE);
        label.setAlignment(Pos.CENTER);
        return label;
    }

    private String code() { return new HcsSelection.Cell(false, content.getText()).content(); }

    private void refresh() {
        templateButtons.forEach(button -> button.setDisable(selection == null));
        imageType.setDisable(selection == null);
        importCells.setDisable(plates.getItems().stream().map(HcsSources.Source::plate).filter(Objects::nonNull)
                .noneMatch(HcsPlate::hasZarrLabels));
        dialog.getDialogPane().lookupButton(HcsUi.SAVE_STEP)
                .setDisable(selection == null || selection.selectedCount() == 0);
        plateChanged();
        if (selection == null) { status.setText(""); return; }
        for (var entry : wells.entrySet()) {
            var id = entry.getKey();
            var value = selection.cells.get(id);
            var button = entry.getValue();
            button.setText(value.content());
            button.setSelected(value.selected());
            button.getStyleClass().removeAll("ci-hcs-control", "ci-hcs-compound");
            if (value.content().equals("CTL")) button.getStyleClass().add("ci-hcs-control");
            else if (!value.content().equals("E")) button.getStyleClass().add("ci-hcs-compound");
            var condition = condition(id);
            button.setTooltip(new Tooltip(id + " · " + (button.getStyleClass().contains("ci-hcs-acquired") ? "Images" : "No images") + " · " + value.content() + " · " + acquiredCount(id)
                    + " / " + plates.getItems().size() + " plates with images" + (condition == null ? "" : "\n" + condition)));
        }
        if (!updatePending) {
            updatePending = true;
            javafx.application.Platform.runLater(() -> { table.refresh(); updatePending = false; });
        }
        var count = selection.selectedCount();
        long incomplete = selection.cells.entrySet().stream().filter(entry -> entry.getValue().selected()
                && acquiredCount(entry.getKey()) < plates.getItems().size()).count();
        status.setText(count + (count == 1 ? " well selected" : " wells selected")
                + (incomplete == 0 ? "" : " · " + incomplete + " selected wells lack images on one or more plates"));
    }

    private Window window() { return body.getScene().getWindow(); }

    private void chooseRemote(java.net.URI uri) {
        var task = new javafx.concurrent.Task<HcsPlate>() {
            @Override protected HcsPlate call() throws Exception { return HcsPlate.open(uri); }
        };
        status.setText("Reading plate metadata…");
        task.setOnSucceeded(event -> { if (dialog.isShowing()) perform(() -> {
            addPlate(task.getValue());
            HcsUi.rememberPlateParent(task.getValue());
        }); });
        task.setOnFailed(event -> status.setText(task.getException().getMessage()));
        Thread.ofVirtual().start(task);
    }

    private void choosePlate(Path path) {
        perform(() -> {
            var plate = HcsPlate.open(path);
            addPlate(plate);
            HcsUi.rememberPlateParent(plate);
        });
    }

    private void restore(JsonObject settings) throws IOException {
        var spec = HcsSources.read(settings, false);
        var sources = HcsSources.open(spec, () -> false);
        layout = spec.layout();
        saved = settings;
        plates.getItems().setAll(sources);
        plates.getSelectionModel().selectFirst();
        selectReference(settings);
    }

    private void addPlate(HcsPlate plate) throws IOException {
        if (layout != null && !layout.matches(plate))
            throw new IOException("This plate has different dimensions or well coordinates. Choose a plate that matches the shared template.");
        var source = new HcsSources.Source(plate.storedLocation(), plate, null);
        for (var existing : plates.getItems()) {
            if (existing.location().equals(source.location()) || existing.plate() != null && existing.plate().location().equals(plate.location()))
                throw new IOException("This plate is already selected.");
        }
        var template = selection == null ? saved : selection.settings();
        plates.getItems().add(source);
        plates.getSelectionModel().select(source);
        selectReference(template);
    }

    private void removeSelectedPlate() throws IOException {
        var current = plates.getValue();
        if (current == null) return;
        var template = selection == null ? saved : selection.settings();
        plates.getItems().remove(current);
        plates.getSelectionModel().selectFirst();
        if (plates.getItems().isEmpty()) { layout = null; saved = null; template = null; }
        selectReference(template);
    }

    private void selectReference(JsonObject settings) throws IOException {
        var reference = plates.getItems().stream().map(HcsSources.Source::plate).filter(Objects::nonNull).findFirst().orElse(null);
        if (reference == null) {
            saved = settings;
            selection = null;
            wells.clear();
            grid.getChildren().clear();
            table.getItems().clear();
            refresh();
            return;
        }
        layout = HcsSources.Layout.of(reference);
        install(settings == null ? HcsSelection.plateTemplate(reference) : HcsSelection.fromSettings(settings, reference));
    }

    private String condition(String well) {
        var current = plates.getValue();
        var plate = current == null ? null : current.plate();
        return plate == null || plate.incucyte() == null ? null : plate.incucyte().condition(well);
    }

    private JsonObject settings() {
        var settings = selection.settings();
        var locations = plates.getItems().stream().map(HcsSources.Source::location).toList();
        settings.addProperty("platePath", locations.getFirst());
        settings.add("platePaths", HcsSources.array(locations));
        settings.add("plateRows", HcsSources.array(layout.rows()));
        settings.add("plateColumns", HcsSources.array(layout.columns()));
        return settings;
    }

    private long acquiredCount(String well) {
        return plates.getItems().stream().map(HcsSources.Source::plate).filter(Objects::nonNull)
                .filter(plate -> plate.wells().containsKey(well)).count();
    }

    private void updatePlateSummary() {
        var current = plates.getValue();
        removePlate.setDisable(current == null);
        if (current == null) { source.setText("Open one or more plates to create a shared well template."); return; }
        if (current.problem() != null) { source.setText(current.problem()); return; }
        var reference = plates.getItems().stream().map(HcsSources.Source::plate).filter(Objects::nonNull).findFirst().orElse(current.plate());
        var expected = reference.wells().keySet();
        var actual = current.plate().wells().keySet();
        long missing = expected.stream().filter(well -> !actual.contains(well)).count();
        long extra = actual.stream().filter(well -> !expected.contains(well)).count();
        source.setText(plates.getItems().size() + " plates · " + layoutOf(reference) + " · " + actual.size() + " wells with images"
                + (missing + extra == 0 ? "" : " · " + missing + " missing, " + extra + " extra compared with " + reference.name()));
        plates.setTooltip(new Tooltip(current.location()));
    }

    private static String layoutOf(HcsPlate plate) { return plate.rows().size() + " × " + plate.columns().size(); }

    private boolean confirmReplace() {
        if (selection == null || selection.cells.values().stream().allMatch(HcsSelection.EMPTY::equals)) return true;
        var confirm = new Alert(Alert.AlertType.CONFIRMATION, "Replace the well assignments in this editor?",
                ButtonType.OK, ButtonType.CANCEL);
        confirm.initOwner(window());
        return confirm.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    private void blank() throws java.io.IOException {
        if (confirmReplace()) {
            var blank = new HcsSelection(selection.plate);
            blank.imageType = selection.imageType;
            blank.importCells = selection.importCells;
            install(blank);
        }
    }

    private void openCsv() throws Exception {
        var file = csvChooser("Open plate CSV").showOpenDialog(window());
        if (file == null) return;
        var imported = HcsSelection.readCsv(file.toPath(), selection.plate, selection.acquired);
        imported.imageType = selection.imageType;
        imported.importCells = selection.importCells;
        if (confirmReplace()) install(imported);
    }

    private void saveCsv(boolean matrix) throws Exception {
        var chooser = csvChooser("Save plate CSV");
        chooser.setInitialFileName(matrix ? "plate-matrix.csv" : "plate-list.csv");
        var file = chooser.showSaveDialog(window());
        if (file == null) return;
        var path = file.toPath();
        if (!file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".csv")) {
            path = path.resolveSibling(file.getName() + ".csv");
            if (Files.exists(path)) throw new IllegalArgumentException("The CSV exists. Choose the full filename to replace it.");
        }
        selection.writeCsv(path, matrix);
        status.setText("Saved " + path.getFileName());
    }

    private static FileChooser csvChooser(String title) {
        var chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV", "*.csv"));
        return chooser;
    }

    private void perform(Action action) {
        try { action.run(); }
        catch (Exception error) { refresh(); status.setText(error.getMessage()); }
    }

    @FunctionalInterface private interface Action { void run() throws Exception; }
}
