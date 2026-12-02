package qupath.ext.cihcs;

import com.google.gson.JsonParser;
import qupath.lib.images.ImageData.ImageType;
import qupath.lib.objects.PathCellObject;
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
            check(image.getChannel(0).getName().equals("dapi") && image.getChannel(0).getColor() == 0x0000ff,
                    "OME-XML channel name and color");
            check(sum(image.readRegion(1, 200, 200, 32, 32)) == 12200, "big endian pixels");
            check(image.readRegion(8, 1664, 1664, 344, 344).getWidth() == 43, "low resolution edge tile");
        }
        HcsPlateCalibration.remember(small.root(), new HcsPlateCalibration.PixelSize(.90, .90));
        try (var image = new HcsImageServer(small, first)) {
            check(image.getPixelCalibration().getPixelWidthMicrons() == .345, "OME-XML takes priority over correction");
            check(image.hcsMetadata().details().get("HCS pixel calibration source").equals("OME-XML"), "OME-XML provenance");
            check(image.hcsMetadata().details().get("OME channel 1 emission").equals("470.0 nm"), "OME-XML wavelength");
            check(hasColor(HcsThumbnail.render(image)), "colored OME-XML thumbnail");
        } finally {
            HcsPlateCalibration.remember(small.root(), null);
        }
        try (var image = (HcsImageServer) HcsServerBuilder.builder(large, four).build()) {
            check(image.nChannels() == 4 && image.nResolutions() == 3, "four-channel pyramid");
            check(image.getChannel(0).getName().equals("original channel 1"), "NGFF channel names");
            check(image.getPixelCalibration().getPixelWidthMicrons() == 1, "recorded NGFF pixel size");
            check(image.hcsMetadata().channels().getFirst().high() == 1260, "OMERO renderer window");
            check(hasColor(HcsThumbnail.render(image)), "colored OMERO thumbnail");
            check(sum(image.readRegion(1, 200, 200, 32, 32)) == 31290, "little endian pixels");
            check(HcsLabels.names(image).size() == 4, "four label layers");
            var objects = HcsLabels.objects(image, "labels_cells", 0, 0);
            check(objects.size() > 20, "label tracing");
            check(objects.stream().anyMatch(object -> object.getMeasurementList().get("HCS label ID") == 73), "instance ID preserved");
        }
        HcsPlateCalibration.remember(large.root(), new HcsPlateCalibration.PixelSize(.345, .345));
        try (var image = new HcsImageServer(large, four)) {
            check(image.getPixelCalibration().getPixelWidthMicrons() == .345, "confirmed per-plate correction");
            check(image.hcsMetadata().details().get("OME-Zarr pixel width (µm)").equals("1.0"), "store value retained");
            var layers = HcsLabels.CellLayers.from(HcsLabels.names(image));
            var cells = HcsLabels.cells(image, layers, 0, 0);
            check(cells.size() == 552 && cells.stream().allMatch(object -> object instanceof PathCellObject cell
                    && cell.getNucleusROI() != null), "552 QuPath cells with nuclei");
            var matched = cells.stream().filter(object -> object.getMeasurementList().get("HCS label ID") == 73).findFirst().orElseThrow();
            var px = matched.getMeasurementList().get("HCS cytoplasm label area (px^2)");
            var um = matched.getMeasurementList().get("HCS cytoplasm label area (µm^2)");
            check(px > 0 && Math.abs(um - px * .345 * .345) < .001, "calibrated cytoplasm measurement");
        } finally {
            HcsPlateCalibration.remember(large.root(), null);
        }
        var config = new HcsSelection(small);
        config.imageType = ImageType.OTHER;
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
        check(HcsSelection.fromSettings(config.settings()).cells.equals(config.cells)
                && HcsSelection.fromSettings(config.settings()).imageType == ImageType.OTHER, "persisted step settings and image type");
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
        var saved = reopened.getImageList().getLast().readImageData();
        try (var server = saved.getServer()) {
            check(saved.getImageType() == ImageType.OTHER && saved.getProperty("OME channel 1 emission").equals("470.0 nm"),
                    "workflow image type and OME properties survive reopening");
        }
        try (var image = reopened.getImageList().getFirst().readImageData().getServer()) {
            check(sum(image.readRegion(1, 200, 200, 32, 32)) == 12200, "serialized project reopens exact HCS field");
        }
        try (var image = ImageServers.buildServer(HcsServerBuilder.previewUri(small, first))) {
            check(image.getWidth() == 2008, "field preview URI");
        }
        batchCells(work, HcsPlate.open(Path.of(args[3])));
        System.out.println("HCS_READER_CSV_PROJECT_OK");
    }

    private static void batchCells(Path work, HcsPlate plate) throws Exception {
        var selection = new HcsSelection(plate);
        check(!HcsSelection.fromSettings(selection.settings()).importCells, "default import off");
        selection.put("A01", new HcsSelection.Cell(true, "CTL"));
        selection.put("B01", new HcsSelection.Cell(true, "C1"));
        selection.put("B02", new HcsSelection.Cell(false, "C2"));
        selection.importCells = true;
        check(HcsSelection.fromSettings(selection.settings()).importCells, "saved checkbox on");
        var project = Projects.createProject(Files.createTempDirectory(work, "batch-cells-").toFile(), BufferedImage.class);
        for (int attempt = 0; attempt < 2; attempt++) {
            var output = Files.createTempDirectory(work, "batch-cell-report-");
            var result = WorkflowHcsPlate.runSource(null, project, selection.settings(), output, "plate-cells",
                    () -> false, (fraction, message) -> {});
            check(result.get("IMAGES").size() == 3 && project.getImageList().size() == 3, "all selected fields");
            check(result.get("OBJECTS").size() == 2, "only labeled fields routed as objects");
            for (var entry : result.get("OBJECTS")) {
                var cells = entry.readHierarchy().getDetectionObjects();
                check(cells.size() == 8, "eight cells over four planes without duplicates");
                check(cells.stream().allMatch(object -> object instanceof PathCellObject cell
                        && cell.getNucleusROI() != null
                        && "plate-cells".equals(cell.getMetadata().get("CI Workflow step"))), "native cells with workflow provenance");
                check(cells.stream().map(object -> object.getROI().getImagePlane()).distinct().count() == 4,
                        "all Z/T planes imported");
            }
            var report = JsonParser.parseString(Files.readString(output.resolve("cell-import.json"))).getAsJsonArray();
            check(report.size() == 3 && report.get(2).getAsJsonObject().get("status").getAsString().equals("Missing label layers"),
                    "missing label report");
            check(report.get(0).getAsJsonObject().get("status").getAsString().equals(attempt == 0 ? "Imported" : "Already imported"),
                    "repeat import report");
        }
    }

    private static boolean hasColor(BufferedImage image) {
        for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
            var value = image.getRGB(x, y);
            if (((value >> 16) & 255) != ((value >> 8) & 255) || ((value >> 8) & 255) != (value & 255)) return true;
        }
        return false;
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
