package qupath.ext.cihcs;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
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
                Map<Integer, Acquisition> acquisitions, Map<String, HcsOmeXml.Image> omeImages, PicoPlate pico, int fieldsPerWell,
                Remote remote, IncucytePlate incucyte) {
    HcsPlate(Path root, String name, List<String> rows, List<String> columns, Map<String, Well> wells,
             Map<Integer, Acquisition> acquisitions, Map<String, HcsOmeXml.Image> omeImages, PicoPlate pico, int fieldsPerWell) {
        this(root, name, rows, columns, wells, acquisitions, omeImages, pico, fieldsPerWell, null, null);
    }

    record Remote(URI location, HcsPlateProvider provider, Map<String, List<Field>> fields, Map<String, URI> images) {}

    URI location() { return remote != null ? remote.location() : incucyte == null ? root.toUri() : IncucytePlate.location(root, incucyte.id()); }
    String storedLocation() { return remote == null && incucyte == null ? root.toString() : location().toASCIIString(); }
    boolean hasZarrLabels() { return root != null && pico == null && incucyte == null; }
    String sourceLabel() { return remote == null ? root.getFileName().toString() : location().getAuthority(); }

    static List<HcsPlateProvider> providers() {
        var providers = new ArrayList<HcsPlateProvider>();
        var loader = java.util.ServiceLoader.load(HcsPlateProvider.class, HcsPlate.class.getClassLoader());
        var iterator = loader.iterator();
        while (iterator.hasNext()) {
            try {
                var provider = iterator.next();
                if (provider.available()) providers.add(provider);
            } catch (java.util.ServiceConfigurationError | LinkageError error) {
                org.slf4j.LoggerFactory.getLogger(HcsPlate.class).warn("Could not load an optional HCS plate provider.", error);
            }
        }
        return List.copyOf(providers);
    }

    static HcsPlate open(String location) throws IOException {
        return location.matches("(?is)^(https?|file):/.*") ? open(URI.create(location)) : open(Path.of(location));
    }

    static HcsPlate open(URI uri) throws IOException {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            var fragment = uri.getFragment();
            return fragment != null && fragment.startsWith(IncucytePlate.FRAGMENT)
                    ? IncucytePlate.open(HcsServerBuilder.root(uri), fragment.substring(IncucytePlate.FRAGMENT.length()))
                    : open(Path.of(uri));
        }
        for (var provider : providers()) {
            if (!provider.supports(uri)) continue;
            var plate = provider.open(uri);
            if (plate.rows() < 1 || plate.columns() < 1 || (long) plate.rows() * plate.columns() > 20000)
                throw new IOException("Invalid remote plate dimensions.");
            var rows = java.util.stream.IntStream.range(0, plate.rows()).mapToObj(HcsPlate::rowLabel).toList();
            var columns = java.util.stream.IntStream.rangeClosed(1, plate.columns()).mapToObj(Integer::toString).toList();
            var wells = new LinkedHashMap<String, Well>();
            var fields = new LinkedHashMap<String, List<Field>>();
            var images = new LinkedHashMap<String, URI>();
            for (var item : plate.fields()) {
                if (item.row() < 0 || item.row() >= rows.size() || item.column() < 0 || item.column() >= columns.size() || item.index() < 0)
                    throw new IOException("Invalid remote well field coordinate.");
                var location = rows.get(item.row()) + "/" + columns.get(item.column());
                var well = new Well(rows.get(item.row()), columns.get(item.column()), location);
                wells.putIfAbsent(well.id(), well);
                var index = Integer.toString(item.index());
                var fieldPath = location + "/" + index;
                if (images.putIfAbsent(fieldPath, item.image()) != null) throw new IOException("Duplicate remote field " + fieldPath);
                fields.computeIfAbsent(location, key -> new ArrayList<>()).add(new Field(well, fieldPath, index, null));
            }
            fields.replaceAll((key, items) -> List.copyOf(items));
            return new HcsPlate(null, plate.name(), rows, columns, Collections.unmodifiableMap(wells), Map.of(), Map.of(), null,
                    fields.values().stream().mapToInt(List::size).max().orElse(0), new Remote(uri, provider, Map.copyOf(fields), Map.copyOf(images)), null);
        }
        throw new IOException("Install CI OMERO and connect to the OMERO server to open this plate.");
    }

    static String rowLabel(int zeroBased) {
        var name = new StringBuilder();
        for (int i = zeroBased + 1; i > 0; i = (i - 1) / 26) name.append((char) ('A' + (i - 1) % 26));
        return name.reverse().toString();
    }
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
        if (IncucytePlate.isInput(root)) return IncucytePlate.open(root, null);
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
        if (remote != null) return remote.fields().getOrDefault(well.path(), List.of());
        if (incucyte != null) return incucyte.fields(well);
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
