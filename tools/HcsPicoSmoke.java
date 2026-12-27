package qupath.ext.cihcs;

import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.ProjectIO;
import qupath.lib.projects.Projects;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;

public final class HcsPicoSmoke {
    public static void main(String[] args) throws Exception {
        var cells = HcsPlate.open(Path.of(args[0]));
        check(cells==HcsPlate.open(cells.root()),"reuse unchanged plate index");
        check(cells.pico().tiles(cells.field("A/1/0"))==cells.pico().tiles(cells.field("A/1/1")),
                "field readers in one well share a tile index");
        check(cells.pico().tiles(cells.field("A/1/0"))!=cells.pico().tiles(cells.field("B/1/0")),
                "different wells never share tile coordinates");
        var screen = HcsPlate.open(Path.of(args[1]).resolve("images-0.db"));
        var zarr = HcsPlate.open(Path.of(args[2]));
        var work = Path.of(args[3]);
        check(cells.wells().size() == 2 && screen.wells().size() == 94, "inventories");
        check(cells.name().equals(screen.name()) && cells.name().equals(zarr.name()), "experiment name");
        check(cells.rows().size() == 16 && cells.columns().size() == 24, "384-well geometry");
        check(ImageServers.getImageSupport(cells.root().toUri()).getBuilders().size() == 18, "18 project image series");
        check(ImageServers.getImageSupport(screen.root().resolveSibling("images-0.db").toUri()).getBuilders().size() == 846,
                "846 project image series");

        for (String field : new String[]{"A/1/0", "A/1/1", "B/1/8"}) {
            try (var db = new HcsImageServer(cells, cells.field(field));
                 var full = new HcsImageServer(screen, screen.field(field));
                 var converted = new HcsImageServer(zarr, zarr.field(field))) {
                check(db.getWidth() == 2008 && db.getHeight() == 2008 && db.nChannels() == 2, "calibrated field dimensions");
                check(db.getPixelCalibration().getPixelWidthMicrons() == .345, "Pico physical pixel size");
                check(db.getMetadata().getMagnification() == 20.0, "Pico objective");
                check(db.getChannel(0).getName().equals("dapi") && db.getChannel(1).getName().equals("fitc"), "Pico channel names");
                check(db.nResolutions() == 11 && db.getDownsampleForResolution(3) == 8.0, "native pyramid");
                for (int[] pos : new int[][]{{12, 35}, {248, 248}, {1540, 1702}}) {
                    var direct = db.readRegion(1, pos[0], pos[1], 32, 32);
                    check(equal(direct, full.readRegion(1, pos[0], pos[1], 32, 32)), "database crop matches both exports");
                    check(equal(direct, converted.readRegion(1, pos[0], pos[1], 32, 32)), "pixel orientation agrees with OME-Zarr");
                }
            }
        }
        try (var db = new HcsImageServer(cells, cells.field("A/1/0"));
             var last = new HcsImageServer(screen, screen.field("A/14/0"))) {
            check(sum(db.region(3, 0, 0, 20, 20, 32, 32)) == 97632, "native level-3 pixel read");
            check(sum(last.readRegion(1, 0, 0, 32, 32)) == 31564, "positional read beyond 2 GB");
            check(HcsThumbnail.render(db).getWidth() == 96, "thumbnail from a suitable pyramid level");
            check(HcsLabels.names(db).isEmpty(), "Pico source has no segmentation layer");
        }
        var selection = new HcsSelection(cells);
        selection.put("A01", new HcsSelection.Cell(true, "CTL"));
        selection.importCells = true;
        var project = Projects.createProject(Files.createTempDirectory(work, "pico-project-").toFile(), BufferedImage.class);
        var output = Files.createTempDirectory(work, "pico-run-");
        var result = WorkflowHcsPlate.runSource(null, project, selection.settings(), output, "pico",
                () -> false, (fraction, message) -> {});
        check(result.get("IMAGES").size() == 9 && result.get("OBJECTS").isEmpty(), "workflow routes the selected Pico well");
        check(Files.readString(output.resolve("cell-import.json")).contains("Missing label layers"), "workflow records absent masks");
        var quality = HcsQuality.plate(cells, java.util.Map.of(), 48, () -> false, (fraction, message) -> {});
        check(quality.validations().getFirst().checkedFields() == 18 && quality.omissions().isEmpty()
                && quality.fields().size() == 18, "whole-plate Pico integrity checks retain valid fields");
        var reopened = ProjectIO.loadProject(project.getPath().toFile(), BufferedImage.class);
        try (var reader = reopened.getImageList().getFirst().readImageData().getServer()) {
            check(sum(reader.readRegion(1, 200, 200, 32, 32)) == 12200, "reopen the Pico project entry");
        }
        System.out.println("HCS_PICO_DIRECT_WORKFLOW_OK");
    }

    private static boolean equal(BufferedImage a, BufferedImage b) {
        var x = a.getRaster();
        var y = b.getRaster();
        return java.util.Arrays.equals(x.getPixels(0, 0, x.getWidth(), x.getHeight(), (int[]) null),
                y.getPixels(0, 0, y.getWidth(), y.getHeight(), (int[]) null));
    }

    private static long sum(BufferedImage image) {
        var raster = image.getRaster();
        return java.util.Arrays.stream(raster.getSamples(0, 0, raster.getWidth(), raster.getHeight(), 0, (int[]) null)).asLongStream().sum();
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
