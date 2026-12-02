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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class PlateEditor {
    private final Dialog<JsonObject> dialog;
    private final Label source = new Label("Choose an HCS plate to edit its wells.");
    private final Label status = new Label();
    private final TextField content = new TextField("CTL");
    private final CheckBox importCells = new CheckBox("Import QuPath cells");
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
    private boolean updatePending;

    private PlateEditor(Window owner, JsonObject settings, HcsPlate initialPlate) {
        dialog = HcsUi.dialog(owner, "HCS Plate · Workflow settings");
        var pane = dialog.getDialogPane();
        pane.setPrefSize(1020, 770);
        pane.getButtonTypes().addAll(HcsUi.SAVE_STEP, ButtonType.CANCEL);
        var save = pane.lookupButton(HcsUi.SAVE_STEP);
        save.setDisable(true);
        save.addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try { selection.plan(); }
            catch (Exception error) { status.setText(error.getMessage()); event.consume(); }
        });
        dialog.setResultConverter(button -> button == HcsUi.SAVE_STEP ? selection.settings() : null);

        var choose = HcsUi.plateChooser(owner,
                () -> selection == null ? null : selection.plate.root(), this::choosePlate, this::chooseRemote);
        source.setWrapText(true);
        source.setMaxWidth(Double.MAX_VALUE);
        var sourceRow = new HBox(10, choose, source);
        sourceRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(source, Priority.ALWAYS);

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
        var tools = new FlowPane(12, 6, selectMode, contentsMode, content, apply);
        importCells.setTooltip(new Tooltip("Import the cell, nucleus and cytoplasm masks for all selected fields."
                + " Fields missing a mask are recorded in the run report."));
        importCells.selectedProperty().addListener((obs, previous, selected) -> {
            if (selection != null) selection.importCells = selected;
        });

        grid.setHgap(4);
        grid.setVgap(4);
        grid.setPadding(new Insets(8));
        var mapScroll = HcsUi.scroll(grid);
        var tabs = new TabPane(new Tab("Plate map", mapScroll), new Tab("Well list", table));
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        configureTable();
        var hint = new Label("E = empty · CTL = control · C1, C2, … = compounds. Only wells marked for selection are forwarded.");
        hint.setWrapText(true);
        status.setWrapText(true);
        body = new VBox(10, HcsUi.heading("HCS Plate"), sourceRow, templates, tools, tabs, importCells, hint, status);
        VBox.setVgrow(tabs, Priority.ALWAYS);
        pane.setContent(body);
        if (settings.has("platePath")) perform(() -> install(HcsSelection.fromSettings(settings)));
        else if (initialPlate != null) perform(() -> install(new HcsSelection(initialPlate)));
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
                check.setDisable(!selection.plate.wells().containsKey(id));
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
        var captured = new TableColumn<String, String>("Includes images");
        captured.setCellValueFactory(value -> new SimpleStringProperty(
                selection.plate.wells().containsKey(value.getValue()) ? "Yes" : "No"));
        table.getColumns().setAll(List.of(name, use, code, captured));
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        table.setEditable(true);
        table.setPlaceholder(new Label("Choose a plate to show its wells."));
    }

    private void install(HcsSelection next) throws java.io.IOException {
        var options = HcsImageTypes.options(next.plate);
        var selectedType = options.contains(next.imageType) ? next.imageType : qupath.lib.images.ImageData.ImageType.OTHER;
        selection = next;
        imageType.getItems().setAll(options);
        imageType.setValue(selectedType);
        next.imageType = selectedType;
        if (next.plate.remote() != null) next.importCells = false;
        importCells.setSelected(next.importCells);
        source.setText(next.plate.name() + " · " + next.plate.sourceLabel());
        source.setTooltip(new Tooltip(next.plate.storedLocation()));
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
                if (!next.plate.wells().containsKey(id)) button.getStyleClass().add("ci-hcs-no-image");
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
        importCells.setDisable(selection == null || selection.plate.remote() != null);
        dialog.getDialogPane().lookupButton(HcsUi.SAVE_STEP)
                .setDisable(selection == null || selection.selectedCount() == 0);
        if (selection == null) return;
        for (var entry : wells.entrySet()) {
            var id = entry.getKey();
            var value = selection.cells.get(id);
            var button = entry.getValue();
            button.setText(value.content());
            button.setSelected(value.selected());
            button.getStyleClass().removeAll("ci-hcs-control", "ci-hcs-compound");
            if (value.content().equals("CTL")) button.getStyleClass().add("ci-hcs-control");
            else if (!value.content().equals("E")) button.getStyleClass().add("ci-hcs-compound");
            button.setTooltip(new Tooltip(id + " · " + value.content()
                    + (selection.plate.wells().containsKey(id) ? "" : " · No images")));
        }
        if (!updatePending) {
            updatePending = true;
            javafx.application.Platform.runLater(() -> { table.refresh(); updatePending = false; });
        }
        var count = selection.selectedCount();
        status.setText(count + (count == 1 ? " well selected" : " wells selected"));
    }

    private Window window() { return body.getScene().getWindow(); }

    private void chooseRemote(java.net.URI uri) {
        var task = new javafx.concurrent.Task<HcsPlate>() {
            @Override protected HcsPlate call() throws Exception { return HcsPlate.open(uri); }
        };
        status.setText("Reading OMERO plate metadata…");
        task.setOnSucceeded(event -> perform(() -> install(new HcsSelection(task.getValue()))));
        task.setOnFailed(event -> status.setText(task.getException().getMessage()));
        Thread.ofVirtual().start(task);
    }

    private void choosePlate(Path path) {
        if (confirmReplace()) perform(() -> {
            var next = new HcsSelection(HcsPlate.open(path));
            if (selection != null) next.importCells = selection.importCells;
            install(next);
            HcsUi.rememberPlateParent(next.plate);
        });
    }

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
        var imported = HcsSelection.readCsv(file.toPath(), selection.plate);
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
