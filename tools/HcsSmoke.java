package qupath.ext.cihcs;

import javafx.application.Platform;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.ProjectIO;
import qupath.lib.projects.Projects;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class HcsSmoke {
    public static void main(String[] args) throws Exception {
        var small = HcsPlate.open(Path.of(args[0]));
        var large = HcsPlate.open(Path.of(args[1]));
        var work = Files.createDirectories(Path.of(args[2]));
        check(small.rows().size() == 16 && small.columns().size() == 24 && small.wells().size() == 2, "384-well plate");
        check(large.rows().size() == 8 && large.columns().size() == 12 && large.wells().size() == 24, "96-well plate");
        check(ImageServers.getImageSupport(small.root().toUri()).getBuilders().size() == 18, "18 QuPath series");
        check(ImageServers.getImageSupport(large.root().toUri()).getBuilders().size() == 864, "864 QuPath series");
        var first = small.field("A/1/0");
        var four = large.field("B/2/0");
        try (var image = HcsServerBuilder.builder(small, first).build()) {
            check(image.nChannels() == 2 && image.nResolutions() == 4, "two-channel pyramid");
            check(Math.abs(image.getPixelCalibration().getPixelWidthMicrons() - .345) < .000001, "pixel calibration");
            check(sum(image.readRegion(1, 200, 200, 32, 32)) == 12200, "big endian pixels");
            check(image.readRegion(8, 1664, 1664, 344, 344).getWidth() == 43, "low resolution edge tile");
        }
        try (var image = (HcsImageServer) HcsServerBuilder.builder(large, four).build()) {
            check(image.nChannels() == 4 && image.nResolutions() == 3, "four-channel pyramid");
            check(image.getChannel(0).getName().equals("original channel 1"), "NGFF channel names");
            check(sum(image.readRegion(1, 200, 200, 32, 32)) == 31290, "little endian pixels");
            check(HcsLabels.names(image).size() == 4, "four label layers");
            var objects = HcsLabels.objects(image, "labels_cells", 0, 0);
            check(objects.size() > 20, "label tracing");
            check(objects.stream().anyMatch(object -> object.getMeasurementList().get("HCS label ID") == 73), "instance ID preserved");
        }
        var config = new HcsSelection(small);
        config.put("A01", new HcsSelection.Cell(true, "CTL"));
        config.put("B01", new HcsSelection.Cell(false, "C2"));
        for (boolean matrix : new boolean[]{true, false}) {
            var csv = work.resolve(matrix ? "map.csv" : "list.csv");
            config.writeCsv(csv, matrix);
            var parsed = HcsSelection.readCsv(csv, small);
            check(parsed.cells.equals(config.cells), "CSV round trip " + matrix);
            check(parsed.plan().picks().size() == 9, "selection only forwards A01");
        }
        var list = work.resolve("list.csv");
        Files.writeString(list, "\uFEFFWell;Selected;Content\n\"A1\";true;E\nB01;false;C2\n");
        var parsed = HcsSelection.readCsv(list, small);
        check(parsed.cells.get("A01").equals(new HcsSelection.Cell(true, "E")), "BOM, semicolon and explicitly selected E");
        check(HcsSelection.fromSettings(config.settings()).cells.equals(config.cells), "persisted step settings");
        try {
            config.put("A02", new HcsSelection.Cell(true, "CTL"));
            throw new AssertionError("An unrecorded well cannot be selected");
        } catch (IllegalArgumentException expected) {}
        var dir = Files.createTempDirectory(work, "project-");
        var project = Projects.createProject(dir.toFile(), BufferedImage.class);
        // Exercise reuse of a field already in the project through QuPath's standard image import.
        var existing = project.addImage(ImageServers.getImageSupport(small.root().toUri()).getBuilders().getFirst());
        for (int run = 0; run < 2; run++) {
            var out = Files.createTempDirectory(work, "run-");
            var forwarded = WorkflowHcsPlate.run(null, project, List.of(), config.settings(), out, () -> false, (f, m) -> {});
            check(forwarded.size() == 9 && project.getImageList().size() == 9, "project reuses the same fields");
            check(forwarded.getFirst().getID().equals(existing.getID()), "reuses ordinary import");
            check(forwarded.stream().allMatch(entry -> "CTL".equals(entry.getMetadata().get(HcsProjects.CONTENT))), "well content metadata");
            check(Files.isRegularFile(out.resolve("plate-layout.csv")) && Files.isRegularFile(out.resolve("plate-wells.csv")), "run records");
        }
        var reopened = ProjectIO.loadProject(project.getPath().toFile(), BufferedImage.class);
        try (var image = reopened.getImageList().getFirst().readImageData().getServer()) {
            check(sum(image.readRegion(1, 200, 200, 32, 32)) == 12200, "serialized project reopens exact HCS field");
        }
        try (var image = ImageServers.buildServer(HcsServerBuilder.previewUri(small, first))) {
            check(image.getWidth() == 2008, "field preview URI");
        }
        System.out.println("HCS_READER_CSV_PROJECT_OK");
    }

    private static long sum(BufferedImage image) {
        long sum = 0;
        var pixels = image.getRaster().getSamples(0, 0, image.getWidth(), image.getHeight(), 0, (int[]) null);
        for (int value : pixels) sum += value;
        return sum;
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
