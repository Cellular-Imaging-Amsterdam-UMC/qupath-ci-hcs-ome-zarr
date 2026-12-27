package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import javafx.geometry.Insets;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ComboBox;
import javafx.scene.layout.VBox;
import javafx.scene.web.WebView;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class WorkflowHcsPlateQuality {
    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> image, JsonObject settings) {
        var dialog = HcsUi.<JsonObject>dialog(owner, "HCS Plate Quality");
        var description = new Label("Checks all fields on each connected plate. Unreadable fields are skipped and listed in Results. "
                + "The plots use the routed fields. Connect Annotations & detections to include object counts and cell areas.");
        description.setWrapText(true);
        var patch = new ComboBox<Integer>();
        patch.getItems().setAll(32, 48, 64);
        patch.setValue(patchSize(settings));
        var pane = dialog.getDialogPane();
        pane.setPrefWidth(490);
        pane.setContent(new VBox(10, description, new Label("Full-resolution sample patch size (pixels)"), patch));
        pane.getButtonTypes().setAll(HcsUi.SAVE_STEP, ButtonType.CANCEL);
        dialog.setResultConverter(button -> {
            if (button != HcsUi.SAVE_STEP) return null;
            var result = new JsonObject();
            result.addProperty("patchSize", patch.getValue());
            return result;
        });
        return dialog.showAndWait().orElse(null);
    }

    public static void validateRunSettings(JsonObject settings) { patchSize(settings); }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> inputs, JsonObject settings, Path output,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var objectIds = new HashSet<String>();
        if (settings.has("objectInputIds"))
            settings.getAsJsonArray("objectInputIds").forEach(id -> objectIds.add(id.getAsString()));
        int patch = patchSize(settings);
        var report = HcsQuality.entries(inputs, objectIds, patch, cancelled, progress);
        if(report.fields().isEmpty())
            throw new IllegalArgumentException("No readable HCS plate fields. Connect the original HCS Plate images or choose fields with a plate position.");
        HcsQualityReport.write(report, output, patch);
        var readable = new HashSet<String>();
        report.fields().forEach(field -> readable.add(field.imageId()));
        return inputs.stream().filter(entry -> HcsQuality.plateField(entry) == null || readable.contains(entry.getID())).toList();
    }

    public static void showResults(QuPathGUI gui, Window owner, Path report) {
        if (!Files.isRegularFile(report)) throw new IllegalArgumentException("The HCS quality report is unavailable.");
        var dialog = HcsUi.<Void>dialog(owner, "HCS Plate Quality results");
        var web = new WebView();
        // Archived reports can predate the system-ui fallback for JavaFX WebKit.
        String css="html,body,button,select,input,option,svg text{font-family:'Segoe UI','Helvetica Neue',Arial,sans-serif!important}body{font-size:13px!important}";
        web.getEngine().setUserStyleSheetLocation("data:text/css;base64,"+
                java.util.Base64.getEncoder().encodeToString(css.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        web.setContextMenuEnabled(false);
        web.getEngine().load(report.toUri().toASCIIString());
        var folder = HcsUi.button("Open report folder", "open");
        folder.setOnAction(event -> QuPathGUI.openInBrowser(report.getParent().toUri().toASCIIString()));
        var actions = new javafx.scene.layout.HBox(folder);
        actions.setPadding(new Insets(4));
        var view = new VBox(4, actions, web);
        VBox.setVgrow(web, javafx.scene.layout.Priority.ALWAYS);
        var pane = dialog.getDialogPane();
        pane.setContent(view);
        pane.getButtonTypes().setAll(ButtonType.CLOSE);
        HcsUi.sizeDialogToScreen(dialog, owner, 1190, 850);
        dialog.setOnHidden(event -> web.getEngine().load(null));
        dialog.show();
    }

    static int patchSize(JsonObject settings) {
        var value = settings.get("patchSize");
        int patch = value == null ? 48 : value.getAsInt();
        if (patch != 32 && patch != 48 && patch != 64) throw new IllegalArgumentException("Choose a 32, 48 or 64 pixel patch.");
        return patch;
    }

    private WorkflowHcsPlateQuality() {}
}
