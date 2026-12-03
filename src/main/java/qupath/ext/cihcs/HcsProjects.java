package qupath.ext.cihcs;

import javafx.application.Platform;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.ImageData.ImageType;
import qupath.lib.images.servers.ImageServerBuilder.DefaultImageServerBuilder;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

final class HcsProjects {
    static final String FIELD = "HCS field";
    static final String WELL = "HCS well";
    static final String PLATE = "HCS plate";
    static final String CONTENT = "HCS well content";
    static final String PLATE_SOURCE = "HCS plate source";
    static final String REPLICATE = "HCS replicate";

    static List<ProjectImageEntry<BufferedImage>> add(QuPathGUI gui, Project<BufferedImage> project,
            HcsSelection.Plan plan, ImageType type, int replicate, BooleanSupplier cancelled,
            BiConsumer<HcsPlate.Field, String> skipped) throws Exception {
        var plate = plan.plate();
        return onFx(gui, () -> {
            if (gui != null && (gui.getProject() != project || gui.isReadOnly()))
                throw new IllegalStateException("Select the writable project before adding HCS images.");
            var existing = fields(project, plate);
            var unsaved = new java.util.HashSet<ProjectImageEntry<BufferedImage>>();
            if (gui != null) {
                for (var viewer : gui.getAllViewers()) {
                    var data = viewer.getImageData();
                    if (data != null && data.isChanged()) unsaved.add(project.getEntry(data));
                }
            }
            var result = new ArrayList<ProjectImageEntry<BufferedImage>>();
            var added = new ArrayList<ProjectImageEntry<BufferedImage>>();
            var earlierMetadata = new HashMap<ProjectImageEntry<BufferedImage>, java.util.Map<String, String>>();
            try {
                for (var pick : plan.picks()) {
                    if (cancelled.getAsBoolean()) throw new CancellationException("HCS selection cancelled.");
                    var field = pick.field();
                    var entry = existing.get(field.path());
                    if (entry != null && unsaved.contains(entry)) {
                        skipped.accept(field, "The open project image has unsaved changes.");
                        continue;
                    }
                    if (entry == null) {
                        ImageData<BufferedImage> data;
                        java.util.Map<String, String> details;
                        try (var server = new HcsImageServer(plate, field)) {
                            details = server.hcsMetadata().details();
                            data = server.createImageData(type);
                        } catch (CancellationException error) {
                            throw error;
                        } catch (IOException | RuntimeException error) {
                            skipped.accept(field, HcsIntegrity.message(error));
                            continue;
                        }
                        entry = project.addImage(HcsServerBuilder.builder(plate, field));
                        added.add(entry);
                        entry.setImageName(field.label(plate));
                        existing.put(field.path(), entry);
                        entry.getMetadata().putAll(details);
                        entry.saveImageData(data);
                    } else {
                        earlierMetadata.putIfAbsent(entry, new HashMap<>(entry.getMetadata()));
                    }
                    var metadata = entry.getMetadata();
                    identify(entry, plate, field);
                    metadata.put(REPLICATE, Integer.toString(replicate));
                    if (pick.content() != null) metadata.put(CONTENT, pick.content());
                    result.add(entry);
                }
                if (cancelled.getAsBoolean()) throw new CancellationException("HCS selection cancelled.");
                project.syncChanges();
            } catch (Exception error) {
                for (var entry : added) project.removeImage(entry, false);
                earlierMetadata.forEach((entry, values) -> {
                    entry.getMetadata().clear();
                    entry.getMetadata().putAll(values);
                });
                try { project.syncChanges(); } catch (IOException rollback) { error.addSuppressed(rollback); }
                throw error;
            }
            if (gui != null) gui.refreshProject();
            return List.copyOf(result);
        });
    }

    static ProjectImageEntry<BufferedImage> find(Project<BufferedImage> project, HcsPlate plate, HcsPlate.Field field) {
        return project == null ? null : fields(project, plate).get(field.path());
    }

    static HashMap<String, ProjectImageEntry<BufferedImage>> fields(Project<BufferedImage> project, HcsPlate plate) {
        var existing = new HashMap<String, ProjectImageEntry<BufferedImage>>();
        var plateUri = plate.location();
        for (var entry : project.getImageList()) {
            if (entry.getServerBuilder() instanceof DefaultImageServerBuilder<?> builder && builder.getURI() != null
                    && HcsServerBuilder.hasFieldArgs(builder.getArgs()) && plateUri.equals(HcsServerBuilder.plateLocation(builder))) {
                var args = builder.getArgs();
                existing.putIfAbsent(args[1], entry);
            }
        }
        return existing;
    }

    static void addPreview(QuPathGUI gui, Project<BufferedImage> project, HcsImageServer server,
                           ImageData<BufferedImage> data) throws IOException {
        if (gui.isReadOnly() || project == null || gui.getProject() != project)
            throw new IllegalStateException("Open a writable project to add this image.");
        if (find(project, server.plate(), server.field()) != null)
            throw new IllegalStateException("This field is already in the project. Open its existing project image.");
        var entry = project.addImage(server.getBuilder());
        var previousPath = data.getLastSavedPath();
        var changed = data.isChanged();
        try {
            entry.setImageName(server.field().label(server.plate()));
            entry.getMetadata().putAll(server.hcsMetadata().details());
            identify(entry, server.plate(), server.field());
            entry.saveImageData(data);
            project.syncChanges();
        } catch (IOException | RuntimeException error) {
            project.removeImage(entry, false);
            data.setLastSavedPath(previousPath, false);
            data.setChanged(changed);
            throw error;
        }
        gui.refreshProject();
    }

    private static void identify(ProjectImageEntry<BufferedImage> entry, HcsPlate plate, HcsPlate.Field field) {
        var metadata = entry.getMetadata();
        metadata.put(FIELD, field.path());
        metadata.put(WELL, field.well().id());
        metadata.put(PLATE, plate.name());
        metadata.put(PLATE_SOURCE, plate.storedLocation());
    }

    static <T> T onFx(QuPathGUI gui, Callable<T> action) throws Exception {
        if (gui == null || Platform.isFxApplicationThread()) return action.call();
        var task = new FutureTask<>(action);
        Platform.runLater(task);
        try { return task.get(); }
        catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw new IOException("QuPath could not update the project.", error.getCause());
        }
    }
}
