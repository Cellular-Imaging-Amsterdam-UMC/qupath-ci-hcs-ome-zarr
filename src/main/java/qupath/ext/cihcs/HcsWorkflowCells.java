package qupath.ext.cihcs;

import com.google.gson.GsonBuilder;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

final class HcsWorkflowCells {
    private record Report(String imageId, String well, String field, String status, int imported, int existing,
                          String error) {
        static Report failed(ProjectImageEntry<BufferedImage> entry, Exception error) {
            return of(entry, "Failed", 0, 0, error.getMessage());
        }

        static Report of(ProjectImageEntry<BufferedImage> entry, String status, int imported, int existing, String error) {
            return new Report(entry.getID(), entry.getMetadata().get(HcsProjects.WELL),
                    entry.getMetadata().get(HcsProjects.FIELD), status, imported, existing, error);
        }

        boolean hasCoverage() { return imported > 0 || existing > 0 || "No cells".equals(status); }
    }

    static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, Path output, String stepId,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var reports = new ArrayList<Report>();
        var objects = new ArrayList<ProjectImageEntry<BufferedImage>>();
        Exception failure = null;
        try {
            for (int i = 0; i < entries.size(); i++) {
                check(cancelled);
                var entry = entries.get(i);
                progress.accept((double) i / entries.size(), "Reading masks in " + entry.getImageName());
                try {
                    var report = importField(gui, project, entry, stepId, cancelled);
                    reports.add(report);
                    if (report.hasCoverage()) objects.add(entry);
                } catch (CancellationException error) {
                    throw error;
                } catch (Exception error) {
                    reports.add(Report.failed(entry, error));
                    throw new IOException("Unable to import HCS cells in " + entry.getImageName() + ": " + error.getMessage(), error);
                }
            }
            progress.accept(1.0, objects.size() + " fields checked for QuPath cells");
            return List.copyOf(objects);
        } catch (Exception error) {
            failure = error;
            throw error;
        } finally {
            try {
                var json = new GsonBuilder().setPrettyPrinting().create();
                Files.writeString(output.resolve("cell-import.json"), json.toJson(reports));
            } catch (IOException error) {
                if (failure == null) throw error;
                failure.addSuppressed(error);
            }
        }
    }

    private static Report importField(QuPathGUI gui, Project<BufferedImage> project, ProjectImageEntry<BufferedImage> entry,
                                      String stepId, BooleanSupplier cancelled) throws Exception {
        var data = entry.readImageData();
        try (var source = data.getServer()) {
            if (!(source instanceof HcsImageServer server))
                throw new IOException("The field is no longer backed by the HCS plate.");
            var existing = HcsLabels.combinedCellCount(data);
            // Apply the effective OME-XML / plate calibration to the reader used for cytoplasm area.
            server.hcsMetadata().updatePixelSize(data);
            var traced = new LinkedHashMap<ImagePlane, List<PathObject>>();
            try {
                var layers = HcsLabels.CellLayers.from(HcsLabels.names(server));
                if (layers == null) return Report.of(entry, "Missing label layers", 0, existing, null);
                for (int t = 0; t < server.nTimepoints(); t++) for (int z = 0; z < server.nZSlices(); z++) {
                    check(cancelled);
                    if (HcsLabels.alreadyImported(data, HcsLabels.COMBINED_CELLS, z, t)) continue;
                    var cells = HcsLabels.cells(server, layers, z, t);
                    if (!cells.isEmpty()) {
                        if (stepId != null) cells.forEach(cell -> cell.getMetadata().put("CI Workflow step", stepId));
                        traced.put(ImagePlane.getPlane(z, t), cells);
                    }
                }
            } catch (IOException error) {
                // Leave the field on Images so plate QC can report damaged data even if masks cannot be imported.
                return Report.of(entry, "Unreadable label layers", 0, existing, HcsIntegrity.message(error));
            }
            if (traced.isEmpty()) return Report.of(entry, existing > 0 ? "Already imported" : "No cells", 0, existing, null);

            return HcsProjects.onFx(gui, () -> {
                check(cancelled);
                var target = currentData(gui, project, entry, data);
                var oldCount = HcsLabels.combinedCellCount(target);
                var cells = traced.entrySet().stream()
                        .filter(plane -> !HcsLabels.alreadyImported(target, HcsLabels.COMBINED_CELLS,
                                plane.getKey().getZ(), plane.getKey().getT()))
                        .flatMap(plane -> plane.getValue().stream()).toList();
                if (cells.isEmpty()) return Report.of(entry, "Already imported", 0, oldCount, null);
                saveCells(entry, target, cells);
                return Report.of(entry, "Imported", cells.size(), oldCount, null);
            });
        }
    }

    private static ImageData<BufferedImage> currentData(QuPathGUI gui, Project<BufferedImage> project,
            ProjectImageEntry<BufferedImage> entry, ImageData<BufferedImage> fallback) throws IOException {
        if (gui == null) return fallback;
        if (gui.getProject() != project || gui.isReadOnly()) throw new IOException("The writable project changed.");
        var result = fallback;
        for (var viewer : gui.getAllViewers()) {
            var data = viewer.getImageData();
            if (data == null || project.getEntry(data) != entry) continue;
            if (data.isChanged()) throw new IOException("Save the open field before importing cells.");
            if (result != fallback && result != data)
                throw new IOException("Close the duplicate viewer for this field before importing cells.");
            result = data;
        }
        return result;
    }

    private static void saveCells(ProjectImageEntry<BufferedImage> entry, ImageData<BufferedImage> data,
                                  List<PathObject> objects) throws IOException {
        var changed = data.isChanged();
        data.getHierarchy().addObjects(objects);
        try {
            entry.saveImageData(data);
        } catch (IOException | RuntimeException error) {
            data.getHierarchy().removeObjects(objects, false);
            data.setChanged(changed);
            throw error;
        }
    }

    private static void check(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("HCS cell import cancelled.");
    }

    private HcsWorkflowCells() {}
}
