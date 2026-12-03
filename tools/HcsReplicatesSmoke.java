package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import qupath.lib.projects.Projects;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public final class HcsReplicatesSmoke {
    public static void main(String[] args) throws Exception {
        var fixture = Path.of(args[0]);
        var work = Path.of(args[1]);
        var first = HcsPlate.open(fixture);
        var second = copy(fixture, work.resolve("replicate2.ome.zarr"));
        var third = copy(fixture, work.resolve("replicate3.ome.zarr"));
        var mismatched = copy(fixture, work.resolve("mismatched.ome.zarr"));
        edit(second.resolve("A/1/0/labels/.zattrs"), meta -> meta.add("labels", HcsSources.array(List.of("labels_nuclei"))));
        edit(second.resolve("B/1/.zattrs"), meta -> meta.getAsJsonObject("well").getAsJsonArray("images").remove(1));
        Files.write(second.resolve("B/1/0/0/0.0.0.0.0"), new byte[1]);
        edit(third.resolve(".zattrs"), meta -> meta.getAsJsonObject("plate").getAsJsonArray("wells").remove(1));
        Files.delete(third.resolve("A/1/0/labels/labels_cells/0/0.0.0.0.0"));
        edit(mismatched.resolve(".zattrs"), meta -> {
            var column = new JsonObject();
            column.addProperty("name", "3");
            meta.getAsJsonObject("plate").getAsJsonArray("columns").add(column);
        });
        var missing = work.resolve("missing.ome.zarr");
        var selection = new HcsSelection(first);
        selection.put("A01", new HcsSelection.Cell(true, "CTL"));
        selection.put("B01", new HcsSelection.Cell(true, "C1"));
        selection.importCells = true;
        var cfg = selection.settings();
        cfg.addProperty("platePath", missing.toString());
        cfg.add("platePaths", HcsSources.array(List.of(missing, fixture, second, third, mismatched).stream().map(Path::toString).toList()));
        cfg.add("plateRows", HcsSources.array(first.rows()));
        cfg.add("plateColumns", HcsSources.array(List.of("01", "02")));
        WorkflowHcsPlate.validateRunSettings(cfg);
        try (var example = WorkflowHcsPlate.openExample(cfg).getServer()) {
            check(example.getWidth() == 32, "first readable example is used");
        }
        Class.forName("qupath.lib.images.servers.ImageServers");
        var project = Projects.createProject(Files.createTempDirectory(work, "replicate-project-").toFile(), BufferedImage.class);
        var out = Files.createDirectory(work.resolve("replicate-output"));
        var forwarded = WorkflowHcsPlate.runSource(null, project, cfg, out, "replicates", () -> false, (p, msg) -> {});
        var images = forwarded.get("IMAGES");
        check(images.size() == 5 && project.getImageList().size() == 5, "good fields survive missing and damaged sources");
        check(images.stream().map(entry -> entry.getMetadata().get(HcsProjects.REPLICATE)).collect(Collectors.toSet())
                .equals(Set.of("2", "3", "4")), "replicate order and identity preserved");
        var detections = forwarded.get("OBJECTS").stream().filter(entry -> "3".equals(entry.getMetadata().get(HcsProjects.REPLICATE)))
                .findFirst().orElseThrow().readHierarchy().getDetectionObjects();
        check(detections.size() == 8 && detections.stream().noneMatch(object -> object.isCell()), "nuclei alone become detections across Z and T");
        var emptyMask = forwarded.get("OBJECTS").stream().filter(entry -> "4".equals(entry.getMetadata().get(HcsProjects.REPLICATE)))
                .findFirst().orElseThrow().readHierarchy().getDetectionObjects();
        check(emptyMask.size() == 16 && emptyMask.stream().noneMatch(object -> object.isCell()), "a valid empty cell mask still allows other detections");
        var report = JsonParser.parseString(Files.readString(out.resolve("hcs-input.json"))).getAsJsonObject();
        check(report.getAsJsonArray("skipped").size() == 5, "missing plate, missing well, corrupt and missing field, mismatched plate recorded");
        check(Files.readString(out.resolve("plate-wells.csv")).contains("B01,true,C1"), "one template saved for all replicates");
        cfg.add("platePaths", HcsSources.array(List.of(missing.toString())));
        var empty = WorkflowHcsPlate.runSource(null, project, cfg, out, "missing", () -> false, (p, msg) -> {});
        check(empty.get("IMAGES").isEmpty() && empty.get("OBJECTS").isEmpty(), "an entirely unavailable source can be skipped");

        var dark = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) dark.setRGB(x, y, (x << 16) | (2 * x << 8));
        var preview = HcsThumbnail.autoContrast(dark);
        int color = preview.getRGB(15, 0), red = (color >> 16) & 255, green = (color >> 8) & 255;
        check(green > 200 && Math.abs(2 * red - green) <= 1 && (color & 255) == 0, "contrast boosts dark previews and preserves color balance");
        System.out.println("HCS_REPLICATES_FALLBACK_AND_CONTRAST_OK");
    }

    private static Path copy(Path source, Path destination) throws Exception {
        try (var paths = Files.walk(source)) {
            for (var path : paths.toList()) {
                var target = destination.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else Files.copy(path, target);
            }
        }
        return destination;
    }

    private static void edit(Path path, java.util.function.Consumer<JsonObject> change) throws Exception {
        var metadata = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        change.accept(metadata);
        Files.writeString(path, metadata.toString());
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
