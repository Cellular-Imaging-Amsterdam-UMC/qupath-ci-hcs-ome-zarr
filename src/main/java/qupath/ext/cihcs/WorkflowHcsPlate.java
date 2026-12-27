package qupath.ext.cihcs;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** CI Workflow entry points. The extension has no build dependency on CI Workflow. */
public final class WorkflowHcsPlate {
    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> image, JsonObject settings) {
        return PlateEditor.show(owner, settings, CIHcsExtension.selectedPlate(gui));
    }

    /** Count the actual planned fields, including replicates, without importing them. */
    public static Map<String,Integer> fieldCounts(JsonObject settings, BooleanSupplier cancel) throws Exception {
        var spec=HcsSources.read(settings);
        var counts=new java.util.LinkedHashMap<String,Integer>();
        for(var input:HcsSources.plans(spec,HcsSources.open(spec,cancel),new ArrayList<>(),cancel))
            for(var pick:input.plan().picks())counts.merge(pick.field().well().id(),1,Integer::sum);
        return counts;
    }

    public static ImageData<BufferedImage> openExample(JsonObject settings) throws Exception {
        var spec = HcsSources.read(settings);
        var sources = HcsSources.open(spec, () -> false);
        var plans = HcsSources.plans(spec, sources, new ArrayList<>(), () -> false);
        for (var input : plans) for (var pick : input.plan().picks()) {
            var plate = input.plan().plate();
            try {
                return new HcsImageServer(plate, pick.field()).createImageData(imageType(settings, plate));
            } catch (IOException | RuntimeException ignored) {
                // Try another field when the first replicate or selected field is unavailable.
            }
        }
        throw new IOException("No readable HCS example was found in the selected wells.");
    }
    public static void validateRunSettings(JsonObject settings) throws Exception {
        HcsSources.read(settings);
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> ignored, JsonObject settings, Path output,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        return runSource(gui, project, settings, output, null, cancelled, progress).get("IMAGES");
    }

    /** Return readable fields and the subset with imported or valid empty segmentation labels. */
    public static Map<String, List<ProjectImageEntry<BufferedImage>>> runSource(
            QuPathGUI gui, Project<BufferedImage> project, JsonObject settings, Path output, String stepId,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var spec = HcsSources.read(settings);
        var sources = HcsSources.open(spec, cancelled);
        var issues = new ArrayList<HcsSources.Issue>();
        var plans = HcsSources.plans(spec, sources, issues, cancelled);
        if (!plans.isEmpty()) {
            var template = HcsSelection.fromSettings(settings, plans.getFirst().plan().plate());
            template.writeCsv(output.resolve("plate-layout.csv"), true);
            template.writeCsv(output.resolve("plate-wells.csv"), false);
        }
        boolean importLabels = settings.has("importCells") && settings.get("importCells").getAsBoolean();
        int total = plans.stream().mapToInt(input -> input.plan().picks().size()).sum();
        var images = new ArrayList<ProjectImageEntry<BufferedImage>>();
        var receipts = new ArrayList<PlateReceipt>();
        int done = 0;
        for (var input : plans) {
            var plate = input.plan().plate();
            var readable = new ArrayList<HcsSelection.Pick>();
            var location = input.source().location();
            for (var pick : input.plan().picks()) {
                HcsIntegrity.check(cancelled);
                var field = pick.field();
                progress.accept((importLabels ? 0.5 : 1.0) * done++ / total, "Checking " + field.label(plate));
                try (var server = new HcsImageServer(plate, field)) {
                    HcsIntegrity.validateSource(server, cancelled);
                    readable.add(pick);
                } catch (CancellationException error) {
                    throw error;
                } catch (IOException | RuntimeException error) {
                    issues.add(issue(location, field, HcsIntegrity.message(error)));
                }
            }
            var entries = readable.isEmpty() ? List.<ProjectImageEntry<BufferedImage>>of()
                    : HcsProjects.add(gui, project, new HcsSelection.Plan(plate, readable), imageType(settings, plate),
                            input.replicate(), cancelled, (field, reason) -> issues.add(issue(location, field, reason)));
            images.addAll(entries);
            receipts.add(new PlateReceipt(input.replicate(), plate.name(), location, entries.size()));
        }
        var entries = List.copyOf(images);
        Files.writeString(output.resolve("hcs-input.json"), new GsonBuilder().setPrettyPrinting().create().toJson(
                new InputReceipt(spec.locations(), receipts, entries.size(), issues)));
        var objects = importLabels ? HcsWorkflowCells.run(gui, project, entries, output, stepId, cancelled,
                (fraction, message) -> progress.accept(0.5 + fraction * 0.5, message))
                : List.<ProjectImageEntry<BufferedImage>>of();
        progress.accept(1.0, entries.size() + " readable fields · " + issues.size() + " source issues");
        return Map.of("IMAGES", entries, "OBJECTS", objects);
    }

    private static HcsSources.Issue issue(String source, HcsPlate.Field field, String reason) {
        return new HcsSources.Issue(source, field.well().id(), field.id(), reason);
    }

    private static ImageData.ImageType imageType(JsonObject settings, HcsPlate plate) {
        return settings.has("imageType") ? HcsImageTypes.parse(settings.get("imageType").getAsString())
                : HcsImageTypes.preferred(plate);
    }

    private record PlateReceipt(int replicate, String name, String location, int fields) {}
    private record InputReceipt(List<String> requested, List<PlateReceipt> plates, int fields, List<HcsSources.Issue> skipped) {}

    private WorkflowHcsPlate() {}
}
