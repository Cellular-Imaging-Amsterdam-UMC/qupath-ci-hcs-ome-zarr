package qupath.ext.cihcs;

import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.Function;

final class HcsQualityReport {
    static final String HTML = "plate-quality.html";

    static Path write(HcsQuality.Report report, Path output, int patch) throws IOException {
        var path = output.resolve(HTML);
        metrics(output.resolve("fields.csv"), report.fields(), HcsQuality.Field::metrics, field -> {
            var row = position(field.position());
            row.addAll(List.of(field.field(), field.content(), field.objectCoverage()));
            return row;
        }, List.of("Field", "Well content", "Object coverage"));
        var frames = report.fields().stream().flatMap(field -> field.timepoints().stream().map(time -> new Frame(field, time))).toList();
        if (!frames.isEmpty()) metrics(output.resolve("timepoints.csv"), frames, frame -> frame.time().metrics(), frame -> {
            var row = position(frame.field().position());
            row.add(frame.field().field());
            row.add(frame.time().index());
            row.add(frame.time().seconds());
            return row;
        }, List.of("Field", "Time point (1-based)", "Elapsed seconds"));
        metrics(output.resolve("wells.csv"), report.wells(), HcsQuality.Well::metrics, well -> {
            var row = position(well.position());
            row.addAll(List.of(well.fields(), well.objectFields(), well.content()));
            return row;
        }, List.of("Fields", "Fields with object coverage", "Well content"));
        try (var writer = Files.newBufferedWriter(output.resolve("gradients.csv"))) {
            writer.write("Plate source,Plate,Scope,Metric,Well count,Row slope,Column slope,Row R,Column R,Edge minus interior,CV (%)\n");
            for (var value : report.gradients()) {
                writer.write(csv(java.util.Arrays.asList(value.source(), value.plate(), value.scope(), value.metric(), value.wells(),
                        value.rowSlope(), value.columnSlope(), value.rowR(), value.columnR(), value.edgeDifference(), value.cvPercent())));
                writer.newLine();
            }
        }
        try (var stream = HcsQualityReport.class.getResourceAsStream("plate-quality.html")) {
            if (stream == null) throw new IOException("The HCS quality report template is missing.");
            var template = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            var json = new GsonBuilder().create().toJson(report);
            var timeLink = frames.isEmpty() ? "" : "<a href=\"timepoints.csv\">Time-point CSV</a>";
            Files.writeString(path, template.replace("%%PATCH%%", Integer.toString(patch)).replace("%%REPORT%%", json)
                    .replace("%%TIME_LINK%%", timeLink));
        }
        return path;
    }

    private record Frame(HcsQuality.Field field, HcsQuality.TimePoint time) {}

    private static ArrayList<Object> position(HcsQuality.Position p) {
        return new ArrayList<>(List.of(p.source(), p.plate(), p.well(), p.row(), p.column()));
    }

    private static <T> void metrics(Path file, List<T> rows, Function<T, Map<String, Double>> values,
                                    Function<T, List<Object>> prefix, Collection<String> extra) throws IOException {
        var names = new TreeSet<String>();
        rows.forEach(row -> names.addAll(values.apply(row).keySet()));
        var header = new ArrayList<>(List.of("Plate source", "Plate", "Well", "Row", "Column"));
        header.addAll(extra);
        header.addAll(names);
        try (var writer = Files.newBufferedWriter(file)) {
            writer.write(csv(header));
            writer.newLine();
            for (var value : rows) {
                var row = prefix.apply(value);
                var metrics = values.apply(value);
                for (var name : names) row.add(metrics.get(name));
                writer.write(csv(row));
                writer.newLine();
            }
        }
    }

    private static String csv(List<?> values) {
        return values.stream().map(value -> "\"" + Objects.toString(value, "").replace("\"", "\"\"") + "\"")
                .collect(java.util.stream.Collectors.joining(","));
    }

    private HcsQualityReport() {}
}
