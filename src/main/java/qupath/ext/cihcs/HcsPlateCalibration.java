package qupath.ext.cihcs;

import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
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

    static void choose(Window owner, HcsPlate plate, HcsImageMetadata metadata) {
        var dialog = HcsUi.<ButtonType>dialog(owner, "HCS plate calibration");
        var pane = dialog.getDialogPane();
        pane.getButtonTypes().addAll(SAVE, ButtonType.CANCEL);
        var existing = preferred(plate.location());
        var useOverride = new CheckBox("Set pixel size where OME-XML has no value");
        useOverride.setSelected(existing != null);
        var width = new TextField(format(existing == null ? metadata.sourceX() : existing.width()));
        var height = new TextField(format(existing == null ? metadata.sourceY() : existing.height()));
        width.disableProperty().bind(useOverride.selectedProperty().not());
        height.disableProperty().bind(useOverride.selectedProperty().not());
        var help = new Label("OME-XML values take priority. Other axes use this setting or the plate metadata.");
        help.setWrapText(true);
        var error = new Label();
        pane.setContent(new VBox(8, HcsUi.heading(plate.name()), help, useOverride,
                new Label("Pixel width (µm)"), width, new Label("Pixel height (µm)"), height, error));
        pane.setPrefWidth(470);
        pane.lookupButton(SAVE).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try {
                var size = useOverride.isSelected() ? new PixelSize(parse(width.getText()), parse(height.getText())) : null;
                remember(plate.location(), size);
            } catch (IllegalArgumentException invalid) {
                error.setText("Enter positive pixel sizes in µm.");
                event.consume();
            }
        });
        dialog.showAndWait();
    }

    private static double parse(String value) { return Double.parseDouble(value.strip().replace(',', '.')); }
    private static String format(double value) { return value > 0 ? Double.toString(value) : ""; }

    private HcsPlateCalibration() {}
}
