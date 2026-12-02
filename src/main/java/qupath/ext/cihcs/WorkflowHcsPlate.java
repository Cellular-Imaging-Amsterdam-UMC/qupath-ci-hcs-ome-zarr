package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** CI Workflow entry points. The extension has no build dependency on CI Workflow. */
public final class WorkflowHcsPlate {
    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> image, JsonObject settings) {
        return PlateEditor.show(owner, settings, CIHcsExtension.selectedPlate(gui));
    }

    public static ImageData<BufferedImage> openExample(JsonObject settings) throws Exception {
        var selection = HcsSelection.fromSettings(settings);
        var plan = selection.plan();
        return new HcsImageServer(plan.plate(), plan.picks().getFirst().field()).createImageData(selection.imageType);
    }
    public static void validateRunSettings(JsonObject settings) throws Exception {
        HcsSelection.fromSettings(settings).plan();
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> ignored, JsonObject settings, Path output,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        return runSource(gui, project, settings, output, null, cancelled, progress).get("IMAGES");
    }

    /** Return the selected fields and the subset checked for native QuPath cells, including empty masks. */
    public static Map<String, List<ProjectImageEntry<BufferedImage>>> runSource(
            QuPathGUI gui, Project<BufferedImage> project, JsonObject settings, Path output, String stepId,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var selection = HcsSelection.fromSettings(settings);
        var plan = selection.plan();
        selection.writeCsv(output.resolve("plate-layout.csv"), true);
        selection.writeCsv(output.resolve("plate-wells.csv"), false);
        var entries = HcsProjects.add(gui, project, plan, selection.imageType, cancelled, selection.importCells
                ? (fraction, message) -> progress.accept(fraction * 0.2, message) : progress);
        var objects = selection.importCells ? HcsWorkflowCells.run(gui, project, entries, output, stepId, cancelled,
                (fraction, message) -> progress.accept(0.2 + fraction * 0.8, message))
                : List.<ProjectImageEntry<BufferedImage>>of();
        return Map.of("IMAGES", entries, "OBJECTS", objects);
    }

    private WorkflowHcsPlate() {}
}
