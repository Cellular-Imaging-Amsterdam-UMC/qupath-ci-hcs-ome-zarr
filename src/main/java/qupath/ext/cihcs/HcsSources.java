package qupath.ext.cihcs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

final class HcsSources {
    record Layout(List<String> rows, List<String> columns) {
        static Layout of(HcsPlate plate) {
            return new Layout(plate.rows(), plate.columns().stream().map(HcsPlate::displayColumn).toList());
        }

        boolean matches(HcsPlate plate) { return equals(of(plate)); }
    }

    record Source(String location, HcsPlate plate, String problem) {
        String title() { return plate == null ? location : plate.name(); }
        @Override public String toString() { return title() + (problem == null ? "" : " (unavailable)"); }
    }

    record Issue(String plate, String well, String field, String reason) {}
    record Spec(List<String> locations, Layout layout, Map<String, HcsSelection.Cell> wells) {}
    record Input(Source source, HcsSelection.Plan plan, int replicate) {}

    static Spec read(JsonObject settings) throws IOException {
        return read(settings, true);
    }

    static Spec read(JsonObject settings, boolean requireWells) throws IOException {
        var locations = settings.has("platePaths") ? strings(settings.get("platePaths"), "platePaths")
                : List.of(HcsPlate.text(settings, "platePath", ""));
        if (locations.isEmpty() || locations.stream().anyMatch(String::isBlank)) throw new IOException("Choose at least one HCS plate.");
        if (locations.stream().distinct().count() != locations.size()) throw new IOException("Remove duplicate HCS plates.");
        Layout layout = null;
        if (settings.has("plateRows") || settings.has("plateColumns")) {
            var rows = strings(settings.get("plateRows"), "plateRows");
            var columns = strings(settings.get("plateColumns"), "plateColumns");
            if (rows.isEmpty() || columns.isEmpty() || (long) rows.size() * columns.size() > 20000
                    || rows.stream().distinct().count() != rows.size() || columns.stream().distinct().count() != columns.size())
                throw new IOException("Invalid HCS plate template dimensions.");
            layout = new Layout(rows, columns);
        }
        var wells = HcsSelection.savedWells(settings);
        var type = settings.get("imageType");
        if (type != null) HcsImageTypes.parse(type.getAsString());
        var labels = settings.get("importCells");
        if (labels != null && (!labels.isJsonPrimitive() || !labels.getAsJsonPrimitive().isBoolean()))
            throw new IOException("Import segmentation labels must be true or false.");
        if (requireWells && wells.values().stream().noneMatch(HcsSelection.Cell::selected)) throw new IOException("Select at least one well.");
        if (layout != null) {
            var ids = new LinkedHashSet<String>();
            for (var row : layout.rows()) for (var col : layout.columns()) ids.add(row + col);
            for (var well : wells.keySet()) if (!ids.contains(well)) throw new IOException("Unknown well " + well + ".");
        }
        return new Spec(locations, layout, wells);
    }

    static List<Source> open(Spec spec, BooleanSupplier cancelled) {
        var layout = spec.layout();
        var sources = new ArrayList<Source>();
        var seen = new LinkedHashSet<java.net.URI>();
        for (var location : spec.locations()) {
            HcsIntegrity.check(cancelled);
            try {
                var plate = HcsPlate.open(location);
                if (!seen.add(plate.location())) throw new IOException("This plate is already selected.");
                if (layout == null) layout = Layout.of(plate);
                if (!layout.matches(plate)) throw new IOException("Plate dimensions or well coordinates do not match the template.");
                sources.add(new Source(location, plate, null));
            } catch (CancellationException error) {
                throw error;
            } catch (IOException | RuntimeException error) {
                sources.add(new Source(location, null, HcsIntegrity.message(error)));
            }
        }
        return sources;
    }

    static List<Input> plans(Spec spec, List<Source> sources, List<Issue> issues, BooleanSupplier cancelled) {
        var inputs = new ArrayList<Input>();
        var expected = new LinkedHashMap<String, Set<String>>();
        var fields = new LinkedHashMap<Source, Map<String, List<HcsPlate.Field>>>();
        for (var source : sources) {
            var plate = source.plate();
            if (plate == null) {
                issues.add(new Issue(source.location(), null, null, source.problem()));
                continue;
            }
            var perWell = new LinkedHashMap<String, List<HcsPlate.Field>>();
            fields.put(source, perWell);
            for (var entry : spec.wells().entrySet()) {
                if (!entry.getValue().selected()) continue;
                HcsIntegrity.check(cancelled);
                var id = entry.getKey();
                try {
                    var well = plate.wells().get(id);
                    if (well == null) throw new IOException("No captured fields in this well.");
                    var recorded = plate.fields(well);
                    if (recorded.isEmpty()) throw new IOException("No captured fields in this well.");
                    perWell.put(id, recorded);
                    var ids = expected.computeIfAbsent(id, key -> new LinkedHashSet<>());
                    recorded.forEach(field -> ids.add(field.id()));
                } catch (CancellationException error) {
                    throw error;
                } catch (IOException | RuntimeException error) {
                    issues.add(new Issue(source.location(), id, null, HcsIntegrity.message(error)));
                }
            }
        }
        for (int i = 0; i < sources.size(); i++) {
            var source = sources.get(i);
            if (source.plate() == null) continue;
            var picks = new ArrayList<HcsSelection.Pick>();
            fields.get(source).forEach((well, recorded) -> {
                var missing = new LinkedHashSet<>(expected.get(well));
                for (var field : recorded) {
                    missing.remove(field.id());
                    picks.add(new HcsSelection.Pick(field, spec.wells().get(well).content()));
                }
                missing.forEach(field -> issues.add(new Issue(source.location(), well, field, "Field is present in another replicate only.")));
            });
            inputs.add(new Input(source, new HcsSelection.Plan(source.plate(), List.copyOf(picks)), i + 1));
        }
        return inputs;
    }

    static JsonArray array(List<String> values) {
        var array = new JsonArray();
        values.forEach(array::add);
        return array;
    }

    private static List<String> strings(JsonElement value, String name) throws IOException {
        if (value == null || !value.isJsonArray()) throw new IOException(name + " must be a list of strings.");
        var result = new ArrayList<String>();
        for (var item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) throw new IOException("Invalid entry in " + name + ".");
            result.add(item.getAsString());
        }
        return List.copyOf(result);
    }

    private HcsSources() {}
}
