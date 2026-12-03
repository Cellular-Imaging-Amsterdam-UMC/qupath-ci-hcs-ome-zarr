package qupath.ext.cihcs;

import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import qupath.lib.gui.prefs.PathPrefs;

import java.nio.file.Path;
import java.net.URI;

final class HcsPlateCalibration {
    private static final ButtonType SAVE = new ButtonType("Save", javafx.scene.control.ButtonBar.ButtonData.OK_DONE);
    record PixelSize(double width, double height) {
        PixelSize {
            if (!(Double.isFinite(width) && width > 0 && Double.isFinite(height) && height > 0))
                throw new IllegalArgumentException("Enter positive pixel sizes in µm.");
        }
    }

    record Corrections(PixelSize xy, Double z, Double seconds) {
        Corrections {
            if (z != null && !positive(z) || seconds != null && !positive(seconds))
                throw new IllegalArgumentException("Enter a positive Z spacing and frame interval.");
        }
    }

    static PixelSize preferred(URI plate) {
        var value = PathPrefs.getUserPreferences().get(HcsImageTypes.key("ci-hcs-pixel-", plate), "");
        if (value.isBlank()) return null;
        var numbers = value.split(",", -1);
        try {
            return new PixelSize(Double.parseDouble(numbers[0]), Double.parseDouble(numbers[1]));
        } catch (IllegalArgumentException | IndexOutOfBoundsException ignored) {
            return null;
        }
    }

    static void remember(Path plate, PixelSize size) { remember(plate.toUri(), size); }

    static void remember(URI plate, PixelSize size) {
        var preferences = PathPrefs.getUserPreferences();
        var key = HcsImageTypes.key("ci-hcs-pixel-", plate);
        if (size == null) preferences.remove(key);
        else preferences.put(key, size.width() + "," + size.height());
    }

    static Corrections corrections(URI plate) {
        return new Corrections(preferred(plate), storedAxis(plate, "z"), storedAxis(plate, "time"));
    }

    private static Double storedAxis(URI plate, String axis) {
        var value = PathPrefs.getUserPreferences().getDouble(key(plate, axis), Double.NaN);
        return positive(value) ? value : null;
    }

    static void rememberCorrections(URI plate, Corrections corrections) {
        remember(plate, corrections.xy());
        storeAxis(plate, "z", corrections.z());
        storeAxis(plate, "time", corrections.seconds());
    }

    private static void storeAxis(URI plate, String axis, Double value) {
        var preferences = PathPrefs.getUserPreferences();
        if (value == null) preferences.remove(key(plate, axis));
        else preferences.putDouble(key(plate, axis), value);
    }

    private static String key(URI plate, String axis) { return HcsImageTypes.key("ci-hcs-" + axis + "-", plate); }

    static boolean choose(Window owner, HcsPlate plate, HcsImageMetadata metadata) {
        var dialog = HcsUi.<ButtonType>dialog(owner, "HCS plate calibration");
        var pane = dialog.getDialogPane();
        pane.getButtonTypes().addAll(SAVE, ButtonType.CANCEL);
        dialog.setResultConverter(button -> button);
        var current = corrections(plate.location());
        var axes = metadata.calibration();
        var useXY = toggle("Set XY pixel size", "ci-hcs-calibration-xy", current.xy() != null);
        var useZ = toggle("Set Z spacing", "ci-hcs-calibration-z", current.z() != null);
        var useTime = toggle("Set frame interval", "ci-hcs-calibration-time", current.seconds() != null);
        var width = field(useXY, current.xy() == null ? axes.x().value() : current.xy().width(), "ci-hcs-calibration-width");
        var height = field(useXY, current.xy() == null ? axes.y().value() : current.xy().height(), "ci-hcs-calibration-height");
        var z = field(useZ, current.z() == null ? axes.z().value() : current.z(), "ci-hcs-calibration-spacing");
        var time = field(useTime, current.seconds() == null ? axes.time().interval() : current.seconds(), "ci-hcs-calibration-interval");
        var help = new Label(metadata.hasOmeCalibration()
                ? "OME-XML values take priority on the axes they calibrate. Corrections apply to other axes in this plate."
                : "Use the recorded calibration or set corrections for this plate. Z and time settings apply to fields with multiple planes or frames.");
        help.setWrapText(true);
        var error = new Label();
        error.setWrapText(true);
        var grid = new GridPane();
        grid.setHgap(12);
        grid.setVgap(8);
        grid.add(useXY, 0, 0, 2, 1);
        axis(grid, 1, "Pixel width (µm)", width, describe(axes.x()));
        axis(grid, 2, "Pixel height (µm)", height, describe(axes.y()));
        grid.add(useZ, 0, 3, 2, 1);
        axis(grid, 4, "Z spacing (µm)", z, axes.slices() == 1 ? "Single Z plane" : axes.slices() + " Z planes · " + describe(axes.z()));
        grid.add(useTime, 0, 5, 2, 1);
        axis(grid, 6, "Frame interval (seconds)", time, describe(axes.time(), axes.frames()));
        pane.setContent(new VBox(10, HcsUi.heading(plate.name()), help, grid, error));
        pane.setPrefWidth(620);
        pane.lookupButton(SAVE).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try {
                var xy = useXY.isSelected() ? new PixelSize(parse(width.getText()), parse(height.getText())) : null;
                var corrections = new Corrections(xy, useZ.isSelected() ? parse(z.getText()) : null,
                        useTime.isSelected() ? parse(time.getText()) : null);
                rememberCorrections(plate.location(), corrections);
            } catch (IllegalArgumentException invalid) {
                error.setText("Enter a positive number in every enabled calibration field.");
                event.consume();
            }
        });
        return dialog.showAndWait().orElse(ButtonType.CANCEL) == SAVE;
    }

    private static CheckBox toggle(String text, String id, boolean selected) {
        var check = new CheckBox(text);
        check.setId(id);
        check.setSelected(selected);
        return check;
    }

    private static TextField field(CheckBox toggle, double value, String id) {
        var field = new TextField(format(value));
        field.setId(id);
        field.disableProperty().bind(toggle.selectedProperty().not());
        return field;
    }

    private static void axis(GridPane grid, int row, String name, TextField input, String description) {
        var label = new Label(name);
        label.setLabelFor(input);
        var detail = new Label(description);
        detail.setWrapText(true);
        var values = new VBox(4, input, detail);
        GridPane.setHgrow(values, Priority.ALWAYS);
        grid.addRow(row, label, values);
    }

    private static String describe(HcsImageMetadata.Axis axis) {
        return positive(axis.value()) ? "Source: " + axis.source() : "No calibration recorded";
    }

    private static String describe(HcsImageMetadata.Timeline timeline, int count) {
        if (count < 2) return "Single time point";
        if (timeline.seconds().length == 0) return count + " time points · no acquisition times recorded";
        double interval = timeline.interval();
        var spacing = positive(interval) ? format(interval) + " s between frames" : "irregular acquisition times";
        return count + " time points · " + spacing + " · " + timeline.source();
    }

    private static double parse(String value) { return Double.parseDouble(value.strip().replace(',', '.')); }
    private static boolean positive(double value) { return Double.isFinite(value) && value > 0; }
    private static String format(double value) { return positive(value) ? java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() : ""; }

    private HcsPlateCalibration() {}
}
