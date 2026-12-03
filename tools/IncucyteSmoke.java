package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.Projects;
import qupath.lib.regions.RegionRequest;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

public final class IncucyteSmoke {
    public static void main(String[] args) throws Exception {
        var archive = Path.of(args[0]);
        var work = Files.createDirectories(Path.of(args[1]));
        var source = HcsPlate.open(archive);
        check(source.incucyte().id().equals("2516") && source.rows().size() == 4 && source.columns().size() == 6, "physical plate dimensions");
        var well = source.wells().get("A03");
        var field = source.fields(well).getFirst();
        try (var server = new HcsImageServer(source, field)) {
            check(server.getWidth() == 1408 && server.getHeight() == 1040 && server.nChannels() == 1, "native TIFF geometry and channel");
            check(server.nTimepoints() == 7 && server.nZSlices() == 1, "seven original time points");
            check(server.getPixelCalibration().getTimepoint(6) == 259200, "elapsed time from scan folders");
            check(server.getPixelCalibration().hasPixelSizeMicrons(), "diagnostic magnification and XY calibration");
            check(server.getPixelCalibration().getPixelWidthMicrons() == 1.24 && server.getMetadata().getMagnification() == 10,
                    "10x optics match the archive calibration");
            var first = pixels(server, 0);
            var last = pixels(server, 6);
            check(!Arrays.equals(first, last), "source time points contain different native pixels");
            check(first.length == 256 && last.length == 256, "arbitrary tile reads");
        }
        var thumb = HcsThumbnail.preview(null, source, field, 6);
        check(thumb.image() != null, "field thumbnail at the final time point");
        check(HcsWellOverview.render(source, well, true, 6).image() != null, "well montage at the final time point");
        var template = HcsSelection.plateTemplate(source);
        check(template.selectedCount() == 8 && template.cells.get("A03").content().startsWith("C"), "source plate map used as the default template");
        check(source.incucyte().condition("A03").contains("10000"), "original compound and dose retained");
        var supported = new HcsServerBuilder().checkImageSupport(archive.resolve("2516.icarch").toUri());
        check(supported.getBuilders().size() == 72, "all original field series available through native project import");
        try (var reopened = ImageServers.buildServer(source.root().toUri(), HcsServerBuilder.FIELD_ARG, field.path(), HcsServerBuilder.INCUCYTE_ARG, "2516")) {
            check(reopened.nTimepoints() == 7 && reopened.getURIs().contains(source.root().toUri()), "reopen the selected plate and field from the stored URI and arguments");
        }

        var complex = Files.createDirectories(work.resolve("complex"));
        for (var scan : List.of("2401/31/2300", "2402/01/0100", "2402/02/0200")) {
            boolean second = scan.contains("01/0100");
            int intensity = second ? 84 : scan.endsWith("2300") ? 11 : 137;
            write(complex, scan + "/12/A1-3-Ph.TIF", intensity);
            write(complex, scan + "/12/A1-3-C1.tif", intensity + 8);
            write(complex, scan + "/12/A2-4-P.tif", intensity);
            if (!second) write(complex, scan + "/12/A2-4-C1.tif", intensity + 8);
            write(complex, scan + "/13/AA10-2-C2.tif", intensity + 4);
        }
        var maps = Files.createDirectories(complex.resolve("EssenFiles/PlateMaps"));
        Files.writeString(maps.resolve("12.PlateMap"), """
                <plateMap><wellStore><wells><well row="0" col="0"><items><wellItem type="Compound">
                <referenceItem displayName="Vehicle"/></wellItem></items></well><well row="0" col="1"><items>
                <wellItem type="Compound" concentration="2" concentrationUnits="uM">
                <referenceItem displayName="Test compound"/></wellItem></items></well></wells></wellStore></plateMap>
                """);
        check(IncucytePlate.plateIds(complex).equals(List.of("12", "13")), "two plates in one archive");
        var one = IncucytePlate.open(complex, "12");
        var two = IncucytePlate.open(complex, "13");
        check(two.wells().containsKey("AA10") && two.incucyte().codes().isEmpty(), "separate wells and plate map per plate ID");
        var complete = one.fields(one.wells().get("A01")).getFirst();
        try (var server = new HcsImageServer(one, complete)) {
            check(complete.id().equals("3") && server.nChannels() == 2, "noncontiguous native field numbers and independent channels");
            check(server.getPixelCalibration().getTimepoint(1) == 7200 && server.getPixelCalibration().getTimepoint(2) == 97200,
                    "irregular time across dates and months");
            check(pixels(server, 0)[0] == 11 && pixels(server, 2)[0] == 137, "time indexing and TIFF reads agree");
        }
        var partial = one.fields(one.wells().get("A02")).getFirst();
        try (var server = new HcsImageServer(one, partial)) {
            check(server.nTimepoints() == 3 && server.region(0, 1, 0, 0, 0, 8, 8).getRaster().getSample(0, 0, 1) == 0,
                    "absent channel leaves a blank preview plane without shifting later frames");
        }
        var inputs = HcsSelection.plateTemplate(one);
        check(inputs.cells.get("A01").content().equals("CTL") && inputs.cells.get("A02").content().equals("C1"), "default control and compound codes");
        var project = Projects.createProject(Files.createTempDirectory(work, "project-").toFile(), BufferedImage.class);
        var output = Files.createTempDirectory(work, "source-");
        var result = WorkflowHcsPlate.runSource(null, project, inputs.settings(), output, "source", () -> false, (p, msg) -> {});
        var images = result.get("IMAGES");
        check(images.size() == 1 && Files.readString(output.resolve("hcs-input.json")).contains("T2 (2024-02-01T01:00) C1"),
                "workflow skips and reports the incomplete field and keeps its sibling");
        var report = HcsQuality.entries(images, Set.of(), 16, () -> false, (p, msg) -> {});
        check(report.fields().getFirst().timepoints().size() == 3 && report.validations().getFirst().skippedFields() == 1,
                "QC measures time points and reports the incomplete field");
        HcsQualityReport.write(report, output, 16);
        check(Files.readString(output.resolve("timepoints.csv")).contains("\"97200.0\""), "QC CSV records exact elapsed seconds");
        System.out.println("INCUCYTE_NATIVE_TIMELINE_TEMPLATE_AND_QC_OK " + output);
    }

    private static int[] pixels(HcsImageServer server, int t) throws Exception {
        var request = RegionRequest.createInstance(server.getPath(), 1, 4, 4, 16, 16, 0, t);
        return server.readRegion(request).getRaster().getSamples(0, 0, 16, 16, 0, (int[]) null);
    }

    private static void write(Path archive, String name, int value) throws Exception {
        var path = archive.resolve("EssenFiles/ScanData").resolve(name);
        Files.createDirectories(path.getParent());
        var image = new BufferedImage(32, 24, BufferedImage.TYPE_BYTE_GRAY);
        for (int y = 0; y < 24; y++) for (int x = 0; x < 32; x++) image.getRaster().setSample(x, y, 0, value + x % 4);
        check(ImageIO.write(image, "TIFF", path.toFile()), "write synthetic TIFF");
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
