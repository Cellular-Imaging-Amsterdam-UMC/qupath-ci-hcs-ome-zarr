package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import qupath.lib.projects.Projects;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

public final class HcsQualitySmoke {
    public static void main(String[] args) throws Exception {
        var fixture = Path.of(args[0]);
        var work = Path.of(args[1]);
        var labels = fixture.resolve("A/1/0/labels/labels_nuclei");
        var attributes = HcsPlate.attributes(labels);
        var datasets = attributes.getAsJsonArray("multiscales").get(0).getAsJsonObject().getAsJsonArray("datasets");
        var level = datasets.get(0).getAsJsonObject().deepCopy();
        level.addProperty("path", "1");
        datasets.add(level);
        Files.writeString(labels.resolve(".zattrs"), attributes.toString());
        var thumbnail = Files.createDirectory(labels.resolve("1"));
        Files.copy(labels.resolve("0/.zarray"), thumbnail.resolve(".zarray"));
        Files.write(thumbnail.resolve("0.0.0.0.0"), new byte[1]);
        Files.write(fixture.resolve("B/1/0/labels/labels_nuclei/0/0.0.0.0.0"), new byte[1]);

        // Absent Zarr chunks legitimately read as the fill value, zero in this fixture.
        for (String layer : List.of("cells", "nuclei", "cytoplasm"))
            Files.delete(fixture.resolve("B/2/0/labels/labels_" + layer + "/0/0.0.0.0.0"));

        Class.forName("qupath.lib.images.servers.ImageServers");
        var plate = HcsPlate.open(fixture);
        var project = Projects.createProject(Files.createTempDirectory(work, "qc-project-").toFile(), BufferedImage.class);
        var selection = new HcsSelection(plate);
        for (var well : plate.wells().values()) selection.put(well.id(), new HcsSelection.Cell(true, "E"));
        selection.importCells = true;
        var source = Files.createTempDirectory(work, "qc-source-");
        var routed = WorkflowHcsPlate.runSource(null, project, selection.settings(), source, "qc", () -> false, (p, m) -> {});
        var images = routed.get("IMAGES");
        var zero = images.stream().filter(e -> "B02".equals(e.getMetadata().get(HcsProjects.WELL))).findFirst().orElseThrow();
        check(images.size() == 4 && routed.get("OBJECTS").contains(zero), "empty mask sent to Objects");
        var imports = Files.readString(source.resolve("cell-import.json"));
        check(imports.contains("labels_nuclei") && imports.contains("Unexpected decoded length"), "bad mask recorded by source");
        check(routed.get("OBJECTS").stream().anyMatch(e -> "A01".equals(e.getMetadata().get(HcsProjects.WELL))),
                "readable cell and cytoplasm masks survive a damaged nucleus layer");

        var report = HcsQuality.entries(List.of(zero), Set.of(zero.getID()), 48, () -> false, (p, m) -> {});
        checkCoverage(report);
        check(report.fields().size() == 1, "unselected fields checked without contributing to plots");
        checkZero(report);

        var savedFields = HcsProjects.fields(project, plate);
        savedFields.remove("B/2/0");
        var saved = HcsQuality.plate(plate, savedFields, 48, () -> false, (p, m) -> {});
        checkCoverage(saved);
        check(saved.fields().size() == 2, "standalone skips both damaged fields");
        checkZero(saved);
        check(!saved.fields().stream().filter(f -> f.position().well().equals("B01")).findFirst().orElseThrow().objectCoverage(),
                "an absent cell mask leaves object coverage blank");

        var damaged = images.stream().filter(e -> "A01".equals(e.getMetadata().get(HcsProjects.WELL))).findFirst().orElseThrow();
        var output = Files.createTempDirectory(work, "qc-no-usable-selection-");
        // A workflow must stop if every selected field is damaged. The report
        // renderer can still describe such a selection for manual inspection.
        try {
            WorkflowHcsPlateQuality.run(null, project, List.of(damaged), new JsonObject(), output, () -> false, (p, m) -> {});
            throw new AssertionError("A damaged-only selection must not continue");
        } catch (IllegalArgumentException ex) {
            check(ex.getMessage().contains("No readable HCS plate fields"), "explain the unusable selection");
        }
        var empty=HcsQuality.entries(List.of(damaged),Set.of(),48,()->false,(p,m)->{});
        check(empty.fields().isEmpty(),"damaged field excluded");
        HcsQualityReport.write(empty,output,48);
        var html = Files.readString(output.resolve("plate-quality.html"));
        check(html.contains("A01 / Field 0") && html.contains("\"fields\":[]"), "Results available with no usable selection");
        System.out.println("HCS_QUALITY_INTEGRITY_OK");
    }

    private static void checkCoverage(HcsQuality.Report report) {
        var validation = report.validations().getFirst();
        check(validation.checkedFields() == 4 && validation.skippedFields() == 2, "whole plate validation");
        check(report.omissions().stream().anyMatch(line -> line.contains("A01") && line.contains("pyramid level 1")), "lower level damage reported");
        check(report.omissions().stream().anyMatch(line -> line.contains("B01") && line.contains("pyramid level 0")), "full-resolution label damage reported");
    }

    private static void checkZero(HcsQuality.Report report) {
        var field = report.fields().stream().filter(f -> f.position().well().equals("B02")).findFirst().orElseThrow();
        check(field.objectCoverage() && field.metrics().get("Cells") == 0.0, "valid zero count");
        check(field.metrics().keySet().stream().noneMatch(key -> key.startsWith("Median cell area")), "no area for an empty field");
        var well = report.wells().stream().filter(w -> w.position().well().equals("B02")).findFirst().orElseThrow();
        check(well.metrics().get("Cells / measured field") == 0.0 && well.metrics().get("Cells in measured fields") == 0.0, "zero survives well aggregation");
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
