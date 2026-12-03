package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import qupath.lib.images.ImageData.ImageType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class HcsSelection {
    record Cell(boolean selected, String content) {
        Cell {
            content = content.strip().toUpperCase(Locale.ROOT);
            if (!content.matches("E|CTL|C[1-9][0-9]{0,7}"))
                throw new IllegalArgumentException("Use E, CTL or C1, C2, … for well content.");
        }
    }

    record Pick(HcsPlate.Field field, String content) {}
    record Plan(HcsPlate plate, List<Pick> picks) {}

    static final Cell EMPTY = new Cell(false, "E");
    final HcsPlate plate;
    ImageType imageType;
    boolean importCells;
    final Map<String, Cell> cells = new LinkedHashMap<>();
    Set<String> acquired;

    HcsSelection(HcsPlate plate) {
        this.plate = plate;
        acquired = plate.wells().keySet();
        imageType = HcsImageTypes.preferred(plate);
        for (var row : plate.rows()) for (var col : plate.columns())
            cells.put(row + HcsPlate.displayColumn(col), EMPTY);
    }

    static HcsSelection plateTemplate(HcsPlate plate) {
        var template = new HcsSelection(plate);
        if (plate.incucyte() != null) plate.incucyte().codes().forEach((well, code) -> {
            if (template.cells.containsKey(well)) template.put(well, new Cell(plate.wells().containsKey(well), code));
        });
        return template;
    }

    static HcsSelection fromSettings(JsonObject settings) throws IOException {
        var path = HcsPlate.text(settings, "platePath", "");
        if (path.isBlank()) throw new IOException("Choose an HCS plate.");
        return fromSettings(settings, HcsPlate.open(path));
    }

    static HcsSelection fromSettings(JsonObject settings, HcsPlate reference) {
        var selection = new HcsSelection(reference);
        if (settings.has("imageType")) selection.imageType = HcsImageTypes.parse(settings.get("imageType").getAsString());
        var importCells = settings.get("importCells");
        if (importCells != null && (!importCells.isJsonPrimitive() || !importCells.getAsJsonPrimitive().isBoolean()))
            throw new IllegalArgumentException("Import segmentation labels must be true or false.");
        selection.importCells = importCells != null && importCells.getAsBoolean();
        for (var entry : savedWells(settings).entrySet()) {
            if (!selection.cells.containsKey(entry.getKey())) throw new IllegalArgumentException("Unknown well " + entry.getKey() + ".");
            selection.cells.put(entry.getKey(), entry.getValue());
        }
        return selection;
    }

    static Map<String, Cell> savedWells(JsonObject settings) {
        var wells = new LinkedHashMap<String, Cell>();
        var configured = settings.getAsJsonObject("wells");
        if (configured != null) for (var entry : configured.entrySet()) {
            var value = entry.getValue().getAsJsonObject();
            wells.put(entry.getKey(), new Cell(selected(value.get("selected").getAsString()), value.get("content").getAsString()));
        }
        return wells;
    }

    JsonObject settings() {
        var settings = new JsonObject();
        settings.addProperty("platePath", plate.storedLocation());
        settings.addProperty("imageType", imageType.name());
        settings.addProperty("importCells", importCells);
        var wells = new JsonObject();
        cells.forEach((well, cell) -> {
            if (cell.equals(EMPTY)) return;
            var value = new JsonObject();
            value.addProperty("selected", cell.selected());
            value.addProperty("content", cell.content());
            wells.add(well, value);
        });
        settings.add("wells", wells);
        return settings;
    }

    void put(String id, Cell value) {
        if (!cells.containsKey(id)) throw new IllegalArgumentException("Unknown well " + id + ".");
        if (value.selected() && !acquired.contains(id) && !cells.get(id).selected())
            throw new IllegalArgumentException("Well " + id + " has no images in the selected plates.");
        cells.put(id, value);
    }

    static boolean selected(String value) {
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "true", "yes", "1" -> true;
            case "false", "no", "0", "" -> false;
            default -> throw new IllegalArgumentException("Use true or false in the selected column.");
        };
    }

    long selectedCount() { return cells.values().stream().filter(Cell::selected).count(); }

    Plan plan() throws IOException {
        var picks = new ArrayList<Pick>();
        for (var entry : cells.entrySet()) if (entry.getValue().selected()) {
            var well = plate.wells().get(entry.getKey());
            var fields = plate.fields(well);
            if (fields.isEmpty()) throw new IOException("Well " + entry.getKey() + " has no images.");
            for (var field : fields) picks.add(new Pick(field, entry.getValue().content()));
        }
        if (picks.isEmpty()) throw new IOException("Select at least one well that contains images.");
        return new Plan(plate, List.copyOf(picks));
    }

    static HcsSelection readCsv(Path path, HcsPlate plate) throws IOException {
        return readCsv(path, plate, plate.wells().keySet());
    }

    static HcsSelection readCsv(Path path, HcsPlate plate, Set<String> acquired) throws IOException {
        if (Files.size(path) > 1024 * 1024) throw new IOException("The plate CSV exceeds 1 MB.");
        var lines = Files.readAllLines(path).stream().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty()) throw new IOException("The CSV is empty.");
        String header = lines.getFirst().replaceFirst("^\\uFEFF", "");
        String separator = header.contains(",") ? "," : ";";
        var columns = tokens(header, separator);
        var selection = new HcsSelection(plate);
        selection.acquired = acquired;
        var seen = new HashSet<String>();
        try {
            if (columns.equals(List.of("WELL", "SELECTED", "CONTENT"))) {
                for (String line : lines.subList(1, lines.size())) {
                    var values = tokens(line, separator);
                    if (values.size() != 3) throw new IllegalArgumentException("Expected well, selected and content on each line.");
                    var id = normalizedWell(values.getFirst(), plate);
                    unique(seen, id);
                    selection.put(id, new Cell(selected(values.get(1)), values.get(2).isEmpty() ? "E" : values.get(2)));
                }
            } else {
                if (columns.size() != plate.columns().size() + 1
                        || !List.of("", "ROW", "WELL").contains(columns.getFirst()))
                    throw new IllegalArgumentException("The matrix needs a row header and one column per plate column.");
                var columnNames = columns.subList(1, columns.size()).stream().map(HcsPlate::displayColumn).toList();
                var expected = plate.columns().stream().map(HcsPlate::displayColumn).toList();
                if (columnNames.stream().distinct().count() != expected.size() || !columnNames.containsAll(expected))
                    throw new IllegalArgumentException("The CSV columns do not match the plate.");
                for (String line : lines.subList(1, lines.size())) {
                    var values = tokens(line, separator);
                    var row = values.getFirst();
                    if (values.size() != columns.size() || !plate.rows().contains(row))
                        throw new IllegalArgumentException("Check the matrix row " + row + ".");
                    unique(seen, row);
                    for (int i = 0; i < columnNames.size(); i++) {
                        var token = values.get(i + 1);
                        boolean plus = token.startsWith("+"), minus = token.startsWith("-");
                        var content = plus || minus ? token.substring(1) : token;
                        if (content.isEmpty()) content = "E";
                        selection.put(row + columnNames.get(i), new Cell(plus || !minus && !content.equals("E"), content));
                    }
                }
            }
        } catch (IllegalArgumentException error) {
            throw new IOException(error.getMessage(), error);
        }
        return selection;
    }

    void writeCsv(Path path, boolean matrix) throws IOException {
        var csv = new StringBuilder();
        if (matrix) {
            csv.append("Row");
            for (var column : plate.columns()) csv.append(',').append(HcsPlate.displayColumn(column));
            csv.append('\n');
            for (var row : plate.rows()) {
                csv.append(row);
                for (var column : plate.columns()) {
                    var value = cells.get(row + HcsPlate.displayColumn(column));
                    csv.append(',');
                    if (value.selected() && value.content().equals("E")) csv.append('+');
                    if (!value.selected() && !value.content().equals("E")) csv.append('-');
                    csv.append(value.content());
                }
                csv.append('\n');
            }
        } else {
            csv.append("Well,Selected,Content\n");
            cells.forEach((id, value) -> csv.append(id).append(',').append(value.selected())
                    .append(',').append(value.content()).append('\n'));
        }
        Files.writeString(path, csv);
    }

    private static String normalizedWell(String value, HcsPlate plate) {
        for (var row : plate.rows()) for (var col : plate.columns()) {
            var display = row + HcsPlate.displayColumn(col);
            if (value.equals(display) || value.equals(row + col)) return display;
        }
        return value;
    }

    private static List<String> tokens(String line, String separator) {
        return java.util.Arrays.stream(line.split(separator, -1)).map(String::strip)
                .map(token -> token.replaceFirst("^\"(.*)\"$", "$1").strip().toUpperCase(Locale.ROOT)).toList();
    }

    private static void unique(Set<String> seen, String name) {
        if (!seen.add(name)) throw new IllegalArgumentException("CSV contains " + name + " more than once.");
    }
}
