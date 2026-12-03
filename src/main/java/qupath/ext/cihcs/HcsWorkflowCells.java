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
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

final class HcsWorkflowCells {
    private record Report(String imageId, String well, String field, String status, int imported, int existing,
                          String error) {
        static Report failed(ProjectImageEntry<BufferedImage> entry, Exception error) {
            return of(entry, "Failed", 0, 0, HcsIntegrity.message(error));
        }

        static Report of(ProjectImageEntry<BufferedImage> entry, String status, int imported, int existing, String error) {
            return new Report(entry.getID(), entry.getMetadata().get(HcsProjects.WELL),
                    entry.getMetadata().get(HcsProjects.FIELD), status, imported, existing, error);
        }

        boolean hasCoverage() { return imported > 0 || existing > 0 || "No cells".equals(status) || "Empty label masks".equals(status); }
    }

    private record Traced(String label, ImagePlane plane, List<PathObject> objects) {}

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
                }
            }
            progress.accept(1.0, objects.size() + " fields with segmentation labels");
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
            var existing = HcsLabels.importedLabelCount(data);
            // Apply the effective OME-XML / plate calibration to the reader used for cytoplasm area.
            server.hcsMetadata().updateCalibration(data);
            var labels = HcsLabels.names(server);
            if (labels.isEmpty()) return Report.of(entry, "Missing label layers", 0, existing, null);
            var usable = new ArrayList<String>();
            var warnings = new ArrayList<String>();
            for (var label : labels) {
                check(cancelled);
                try {
                    HcsIntegrity.validateLabel(server, label, cancelled);
                    usable.add(label);
                } catch (CancellationException error) {
                    throw error;
                } catch (IOException | RuntimeException error) {
                    warnings.add(label + " · " + HcsIntegrity.message(error));
                }
            }
            var layers = HcsLabels.CellLayers.optional(usable);
            var traced = new ArrayList<Traced>();
            boolean cellMaskRead = layers != null && trace(server, data, HcsLabels.COMBINED_CELLS, layers, traced, warnings, cancelled);
            boolean cells = cellMaskRead && (!traced.isEmpty() || HcsLabels.combinedCellCount(data) > 0);
            boolean coverage = cellMaskRead;
            if (!cells) for (var label : usable) {
                if (layers == null || !label.equals(layers.cells()))
                    coverage |= trace(server, data, label, null, traced, warnings, cancelled);
            }
            var warning = warnings.isEmpty() ? null : String.join("; ", warnings);
            if (!coverage) return Report.of(entry, "Unreadable label layers", 0, existing, warning);
            if (traced.isEmpty()) return Report.of(entry, existing > 0 ? "Already imported" : cellMaskRead ? "No cells" : "Empty label masks",
                    0, existing, warning);

            return HcsProjects.onFx(gui, () -> {
                check(cancelled);
                var target = currentData(gui, project, entry, data);
                var oldCount = HcsLabels.importedLabelCount(target);
                var objects = traced.stream()
                        .filter(part -> !HcsLabels.alreadyImported(target, part.label(), part.plane().getZ(), part.plane().getT()))
                        .flatMap(part -> part.objects().stream()).toList();
                if (objects.isEmpty()) return Report.of(entry, "Already imported", 0, oldCount, warning);
                if (stepId != null) objects.forEach(object -> object.getMetadata().put("CI Workflow step", stepId));
                saveCells(entry, target, objects);
                return Report.of(entry, cells ? "Imported" : "Imported detections", objects.size(), oldCount, warning);
            });
        }
    }

    private static boolean trace(HcsImageServer server, ImageData<BufferedImage> data, String label,
                                 HcsLabels.CellLayers layers, List<Traced> result, List<String> warnings,
                                 BooleanSupplier cancelled) {
        var traced = new ArrayList<Traced>();
        try {
            for (int t = 0; t < server.nTimepoints(); t++) for (int z = 0; z < server.nZSlices(); z++) {
                check(cancelled);
                if (HcsLabels.alreadyImported(data, label, z, t)) continue;
                var objects = layers == null ? HcsLabels.objects(server, label, z, t) : HcsLabels.cells(server, layers, z, t);
                if (!objects.isEmpty()) traced.add(new Traced(label, ImagePlane.getPlane(z, t), objects));
            }
            result.addAll(traced);
            return true;
        } catch (CancellationException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            warnings.add(label + " · " + HcsIntegrity.message(error));
            return false;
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
