package qupath.ext.cihcs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Metadata-only representation of a local HCS screen. */
record HcsPlate(Path root, String name, List<String> rows, List<String> columns, Map<String, Well> wells,
                Map<Integer, Acquisition> acquisitions, Map<String, HcsOmeXml.Image> omeImages, PicoPlate pico, int fieldsPerWell) {
    record Acquisition(String name, String date) {}
    record Well(String row, String column, String path) {
        String id() { return row + displayColumn(column); }
    }

    record Field(Well well, String path, String id, Integer acquisition) {
        String label(HcsPlate plate) { return plate.name() + " / " + well.id() + " / Field " + id; }
    }

    static boolean isPlate(Path root) throws IOException {
        return Files.isRegularFile(root.resolve(".zattrs")) && attributes(root).has("plate");
    }

    static HcsPlate open(Path location) throws IOException {
        var root = location.toRealPath();
        if (PicoPlate.isInput(root)) return PicoPlate.open(root);
        try {
            var plate = attributes(root).getAsJsonObject("plate");
            if (plate == null || !"0.4".equals(text(plate, "version", "")))
                throw new IOException("Choose a supported HCS plate folder or Pico experiment file.");
            var rows = names(plate.getAsJsonArray("rows"));
            var columns = names(plate.getAsJsonArray("columns"));
            if ((long) rows.size() * columns.size() > 20000)
                throw new IOException("The plate grid is too large.");
            var wells = new LinkedHashMap<String, Well>();
            for (var item : plate.getAsJsonArray("wells")) {
                var info = item.getAsJsonObject();
                var row = rows.get(info.get("rowIndex").getAsInt());
                var column = columns.get(info.get("columnIndex").getAsInt());
                var path = info.get("path").getAsString();
                if (!path.equals(row + "/" + column)) throw new IOException("Unexpected well path: " + path);
                var well = new Well(row, column, path);
                if (wells.put(well.id(), well) != null) throw new IOException("Duplicate well: " + well.id());
            }
            var acquisitions = new LinkedHashMap<Integer, Acquisition>();
            if (plate.get("acquisitions") instanceof JsonArray values) for (var item : values) {
                var value = item.getAsJsonObject();
                acquisitions.put(value.get("id").getAsInt(),
                        new Acquisition(text(value, "name", ""), text(value, "date_created", "")));
            }
            return new HcsPlate(root, text(plate, "name", root.getFileName().toString()), rows, columns,
                    Collections.unmodifiableMap(wells), Map.copyOf(acquisitions), HcsOmeXml.read(root), null,
                    plate.get("field_count") instanceof com.google.gson.JsonPrimitive count && count.isNumber()
                            ? Math.max(0, count.getAsInt()) : 0);
        } catch (RuntimeException error) {
            throw new IOException("Invalid HCS plate metadata: " + root.getFileName(), error);
        }
    }

    List<Field> fields(Well well) throws IOException {
        if (pico != null) return pico.fields(well);
        try {
            var meta = attributes(group(root, well.path())).getAsJsonObject("well");
            var paths = new ArrayList<Field>();
            for (var item : meta.getAsJsonArray("images")) {
                var info = item.getAsJsonObject();
                var id = info.get("path").getAsString();
                if (!id.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_.-]*"))
                    throw new IOException("Invalid field name: " + id);
                var acquisition = info.get("acquisition");
                paths.add(new Field(well, well.path() + "/" + id, id,
                        acquisition != null && acquisition.isJsonPrimitive() ? acquisition.getAsInt() : null));
            }
            if (paths.stream().map(Field::id).distinct().count() != paths.size())
                throw new IOException("Duplicate field in " + well.id());
            paths.sort(Comparator.comparingLong((Field f) -> numeric(f.id())).thenComparing(Field::id));
            return List.copyOf(paths);
        } catch (RuntimeException error) {
            throw new IOException("Invalid metadata for well " + well.id(), error);
        }
    }

    // Validate a supplied field against its declared well without scanning the whole plate.
    Field field(String relative) throws IOException {
        var parts = relative.split("/", -1);
        if (parts.length == 3) {
            var well = wells.get(parts[0] + displayColumn(parts[1]));
            if (well != null)
                for (var field : fields(well))
                    if (field.path().equals(relative)) return field;
        }
        throw new IOException("Field is not listed in the plate: " + relative);
    }

    static String displayColumn(String column) {
        return column.matches("[0-9]") ? "0" + column : column;
    }

    static Path group(Path root, String child) throws IOException {
        var path = root.resolve(child).normalize();
        if (!path.startsWith(root) || path.equals(root)) throw new IOException("Invalid Zarr path: " + child);
        var actual = path.toRealPath();
        if (!actual.startsWith(root)) throw new IOException("Zarr path is outside the store: " + child);
        return actual;
    }

    static JsonObject attributes(Path directory) throws IOException {
        var path = directory.resolve(".zattrs");
        try {
            return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        } catch (RuntimeException error) {
            throw new IOException("Invalid Zarr metadata in " + directory, error);
        }
    }

    static String text(JsonObject value, String key, String fallback) {
        return value.has(key) && value.get(key).isJsonPrimitive() ? value.get(key).getAsString() : fallback;
    }

    private static List<String> names(JsonArray values) {
        var names = new ArrayList<String>();
        for (var value : values) {
            var name = Objects.requireNonNull(value.getAsJsonObject().get("name")).getAsString();
            if (!name.matches("[\\p{L}\\p{N}_-]+") || names.contains(name))
                throw new IllegalArgumentException("Invalid or duplicate plate axis name: " + name);
            names.add(name);
        }
        if (names.isEmpty()) throw new IllegalArgumentException("Empty plate axis");
        return List.copyOf(names);
    }

    private static long numeric(String value) {
        try { return Long.parseLong(value); }
        catch (NumberFormatException ignored) { return Long.MAX_VALUE; }
    }
}
