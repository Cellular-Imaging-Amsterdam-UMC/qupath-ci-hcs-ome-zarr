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

    static List<ProjectImageEntry<BufferedImage>> add(QuPathGUI gui, Project<BufferedImage> project,
            HcsSelection.Plan plan, ImageType type, BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var plate = plan.plate();
        return onFx(gui, () -> {
            if (gui != null && (gui.getProject() != project || gui.isReadOnly()))
                throw new IllegalStateException("Select the writable project before adding HCS images.");
            var existing = fields(project, plate);
            if (gui != null && plan.picks().stream().anyMatch(pick -> pick.content() != null)) {
                var wanted = new java.util.HashSet<ProjectImageEntry<BufferedImage>>();
                for (var pick : plan.picks()) {
                    var entry = existing.get(pick.field().path());
                    if (entry != null) wanted.add(entry);
                }
                for (var viewer : gui.getAllViewers()) {
                    var data = viewer.getImageData();
                    if (data != null && data.isChanged() && wanted.contains(project.getEntry(data)))
                        throw new IOException("Save the open HCS image before running the workflow.");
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
                    if (entry == null) {
                        entry = project.addImage(HcsServerBuilder.builder(plate, field));
                        added.add(entry);
                        entry.setImageName(field.label(plate));
                        existing.put(field.path(), entry);
                        try (var server = new HcsImageServer(plate, field)) {
                            entry.getMetadata().putAll(server.hcsMetadata().details());
                            entry.saveImageData(server.createImageData(type));
                        }
                    } else {
                        earlierMetadata.putIfAbsent(entry, new HashMap<>(entry.getMetadata()));
                    }
                    var metadata = entry.getMetadata();
                    identify(entry, plate, field);
                    if (pick.content() != null) metadata.put(CONTENT, pick.content());
                    result.add(entry);
                    progress.accept((double) result.size() / plan.picks().size(), "Adding images from " + field.well().id());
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

    private static HashMap<String, ProjectImageEntry<BufferedImage>> fields(Project<BufferedImage> project, HcsPlate plate) {
        var existing = new HashMap<String, ProjectImageEntry<BufferedImage>>();
        var plateUri = plate.root().toUri();
        for (var entry : project.getImageList()) {
            if (entry.getServerBuilder() instanceof DefaultImageServerBuilder<?> builder && plateUri.equals(builder.getURI())) {
                var args = builder.getArgs();
                if (args != null && args.length == 2 && HcsServerBuilder.FIELD_ARG.equals(args[0]))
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
