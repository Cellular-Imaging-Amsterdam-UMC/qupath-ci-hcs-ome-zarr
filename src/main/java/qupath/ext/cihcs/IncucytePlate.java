package qupath.ext.cihcs;

import org.w3c.dom.Element;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Indexes the original TIFFs in a Sartorius Incucyte archive. */
final class IncucytePlate {
    static final String FRAGMENT = "incucyte=";
    private static final Pattern FILE = Pattern.compile("([A-Z]+)0*([1-9][0-9]*)-([0-9]+)-(.+)\\.tiff?", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPTICS = Pattern.compile("(?is)(\\d+)x:\\s+.{0,2000}?Image Resolution:\\s+([\\d.]+)\\s+microns/pixel");
    private static final Pattern CONTROL = Pattern.compile("(?i)\\b(control|vehicle|untreated|ctrl|ctl)\\b");
    private static final System.Logger LOG = System.getLogger(IncucytePlate.class.getName());
    private record Frame(String well, int site, String channel) {}
    private record Scan(LocalDateTime time, Path directory) {}
    private record Instrument(int wells, double magnification, double pixelSize, String mapId) {}
    private record Layout(Map<String, String> conditions, Map<String, String> codes, int rows, int columns) {}
    private record Cached(long created, Map<String, List<Scan>> scans) {}
    private record Indexed(long created, HcsPlate plate) {}
    private static final LinkedHashMap<Path, Cached> INVENTORIES = new LinkedHashMap<>();
    private static final LinkedHashMap<URI, Indexed> INDEXED = new LinkedHashMap<>();
    private static final long CACHE_NANOS = Duration.ofSeconds(15).toNanos();

    private final String id;
    private final List<LocalDateTime> times;
    private final List<Map<Frame, Path>> files;
    private final List<String> channels;
    private final Map<String, List<HcsPlate.Field>> fields;
    private final Layout layout;
    private final Instrument instrument;

    private IncucytePlate(String id, List<LocalDateTime> times, List<Map<Frame, Path>> files, List<String> channels,
                         Map<String, List<HcsPlate.Field>> fields, Layout layout, Instrument instrument) {
        this.id = id;
        this.times = List.copyOf(times);
        this.files = List.copyOf(files);
        this.channels = List.copyOf(channels);
        this.fields = Map.copyOf(fields);
        this.layout = layout;
        this.instrument = instrument;
    }

    static boolean isInput(Path path) {
        if (Files.isRegularFile(path) && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".icarch"))
            path = path.getParent();
        return path != null && Files.isDirectory(path.resolve("EssenFiles/ScanData"));
    }

    static Path archive(Path path) throws IOException {
        var root = path.toRealPath();
        return Files.isDirectory(root) ? root : root.getParent();
    }

    static List<String> plateIds(Path archive) throws IOException { return List.copyOf(inventory(archive).keySet()); }

    static URI location(Path archive, String id) { return URI.create(archive.toUri().toASCIIString() + "#" + FRAGMENT + id); }

    static HcsPlate open(Path path, String id) throws IOException {
        var archive = archive(path);
        var all = inventory(archive);
        if (id == null) {
            if (all.size() != 1) throw new IOException("Choose an Incucyte plate ID from this archive: " + String.join(", ", all.keySet()));
            id = all.keySet().iterator().next();
        }
        var key = location(archive, id);
        synchronized (INDEXED) {
            var cached = INDEXED.get(key);
            if (cached != null && System.nanoTime() - cached.created() < CACHE_NANOS) return cached.plate();
        }
        var scans = all.get(id);
        if (scans == null) throw new IOException("Incucyte plate " + id + " is absent from " + archive + ".");
        var result = index(archive, id, scans, all.size() == 1);
        synchronized (INDEXED) {
            INDEXED.put(key, new Indexed(System.nanoTime(), result));
            while (INDEXED.size() > 8) INDEXED.pollFirstEntry();
        }
        return result;
    }

    private static Map<String, List<Scan>> inventory(Path archive) throws IOException {
        synchronized (INVENTORIES) {
            var cached = INVENTORIES.get(archive);
            if (cached != null && System.nanoTime() - cached.created() < CACHE_NANOS) return cached.scans();
        }
        var result = new TreeMap<String, List<Scan>>();
        var start = archive.resolve("EssenFiles/ScanData");
        try (var directories = Files.find(start, 4, (path, attrs) -> attrs.isDirectory() && start.relativize(path).getNameCount() == 4)) {
            for (var path : directories.toList()) {
                var part = start.relativize(path);
                var id = part.getName(3).toString();
                var stamp = part.getName(0).toString() + part.getName(1) + part.getName(2);
                if (!id.matches("[A-Za-z0-9_-]+") || !stamp.matches("[0-9]{10}")) continue;
                try {
                    var date = LocalDateTime.of(2000 + Integer.parseInt(stamp.substring(0, 2)),
                            Integer.parseInt(stamp.substring(2, 4)), Integer.parseInt(stamp.substring(4, 6)),
                            Integer.parseInt(stamp.substring(6, 8)), Integer.parseInt(stamp.substring(8, 10)));
                    result.computeIfAbsent(id, key -> new ArrayList<>()).add(new Scan(date, path));
                } catch (java.time.DateTimeException error) {
                    LOG.log(System.Logger.Level.WARNING, "Skipping invalid Incucyte scan date: " + path);
                }
            }
        }
        if (result.isEmpty()) throw new IOException("No Incucyte plate scans were found in " + start + ".");
        result.replaceAll((id, scans) -> scans.stream().sorted(Comparator.comparing(Scan::time)).toList());
        var snapshot = Collections.unmodifiableMap(result);
        synchronized (INVENTORIES) {
            INVENTORIES.put(archive, new Cached(System.nanoTime(), snapshot));
            while (INVENTORIES.size() > 8) INVENTORIES.pollFirstEntry();
        }
        return snapshot;
    }

    private static HcsPlate index(Path root, String id, List<Scan> scans, boolean singlePlate) throws IOException {
        var scansByTime = new TreeMap<LocalDateTime, Map<Frame, Path>>();
        var channelNames = new TreeSet<String>(Comparator.comparing((String c) -> !c.equals("PH")).thenComparing(Comparator.naturalOrder()));
        var sites = new LinkedHashMap<String, TreeSet<Integer>>();
        for (var scan : scans) {
            var atTime = scansByTime.computeIfAbsent(scan.time(), time -> new LinkedHashMap<>());
            try (var items = Files.list(scan.directory())) {
                for (var path : items.filter(Files::isRegularFile).toList()) {
                    var match = FILE.matcher(path.getFileName().toString());
                    if (!match.matches()) continue;
                    var row = match.group(1).toUpperCase(Locale.ROOT);
                    var well = row + HcsPlate.displayColumn(match.group(2));
                    int site = Integer.parseInt(match.group(3));
                    var channel = match.group(4).toUpperCase(Locale.ROOT);
                    if (channel.equals("P")) channel = "PH";
                    if (atTime.putIfAbsent(new Frame(well, site, channel), path) != null)
                        throw new IOException("Duplicate TIFF for " + well + ", field " + site + ", " + channel + " at " + scan.time());
                    channelNames.add(channel);
                    sites.computeIfAbsent(well, key -> new TreeSet<>()).add(site);
                }
            }
        }
        if (sites.isEmpty()) throw new IOException("No original TIFF images found for Incucyte plate " + id + ".");
        var diag = instrument(scans, id);
        var layout = plateMap(root, id, diag.mapId(), singlePlate);
        int[] dimensions = switch (diag.wells()) {
            case 6 -> new int[]{2, 3}; case 12 -> new int[]{3, 4}; case 24 -> new int[]{4, 6};
            case 48 -> new int[]{6, 8}; case 96 -> new int[]{8, 12}; case 384 -> new int[]{16, 24};
            case 1536 -> new int[]{32, 48}; default -> new int[]{0, 0};
        };
        int rowCount = Math.max(dimensions[0], layout.rows()), columnCount = Math.max(dimensions[1], layout.columns());
        for (var well : sites.keySet()) {
            var row = well.replaceFirst("[0-9].*$", "");
            int rowNumber = row.chars().reduce(0, (index, letter) -> index * 26 + letter - 'A' + 1);
            rowCount = Math.max(rowCount, rowNumber);
            columnCount = Math.max(columnCount, Integer.parseInt(well.substring(row.length())));
        }
        if (rowCount < 1 || columnCount < 1 || (long) rowCount * columnCount > 20000)
            throw new IOException("Invalid Incucyte plate dimensions.");
        var rows = java.util.stream.IntStream.range(0, rowCount).mapToObj(HcsPlate::rowLabel).toList();
        var columns = java.util.stream.IntStream.rangeClosed(1, columnCount).mapToObj(Integer::toString).toList();
        var wells = new LinkedHashMap<String, HcsPlate.Well>();
        var fields = new LinkedHashMap<String, List<HcsPlate.Field>>();
        for (var row : rows) for (var column : columns) {
            var wellId = row + HcsPlate.displayColumn(column);
            var available = sites.get(wellId);
            if (available == null) continue;
            var well = new HcsPlate.Well(row, column, row + "/" + column);
            wells.put(wellId, well);
            fields.put(wellId, available.stream().map(site -> new HcsPlate.Field(well, well.path() + "/" + site,
                    site.toString(), null)).toList());
        }
        var source = new IncucytePlate(id, new ArrayList<>(scansByTime.keySet()), new ArrayList<>(scansByTime.values()),
                new ArrayList<>(channelNames), fields, layout, diag);
        return new HcsPlate(root, "Incucyte " + id, rows, columns, Collections.unmodifiableMap(wells), Map.of(), Map.of(),
                null, sites.values().stream().mapToInt(TreeSet::size).max().orElse(0), null, source);
    }

    private static Instrument instrument(List<Scan> scans, String id) {
        var experiment = Pattern.compile("(?m)^([^\\r\\n]*)\\bExpID=" + Pattern.quote(id) + ";[^\\r\\n]*?\\bMag=(\\d+)x[^\\r\\n]*");
        var plateSize = Pattern.compile("(\\d+)-well", Pattern.CASE_INSENSITIVE);
        var mapId = Pattern.compile("(?i)\\bPlateMap(?:Id)?\\s*=\\s*(\\d+)");
        for (var scan : scans) {
            var zip = scan.directory().getParent().resolve("Diag.zip");
            if (!Files.isRegularFile(zip)) continue;
            try (var archive = new ZipFile(zip.toFile())) {
                var log = archive.getEntry("Diag.log");
                if (log == null) continue;
                String text;
                try (var input = archive.getInputStream(log)) { text = new String(input.readNBytes(8 * 1024 * 1024), StandardCharsets.ISO_8859_1); }
                var match = experiment.matcher(text);
                if (!match.find()) continue;
                var size = plateSize.matcher(match.group(1));
                var map = mapId.matcher(match.group());
                var objective = match.group(2);
                var optics = OPTICS.matcher(text);
                double pixel = Double.NaN;
                while (optics.find()) if (objective.equals(optics.group(1))) { pixel = Double.parseDouble(optics.group(2)); break; }
                return new Instrument(size.find() ? Integer.parseInt(size.group(1)) : 0,
                        Double.parseDouble(objective), pixel, map.find() ? map.group(1) : "");
            } catch (IOException | RuntimeException error) {
                LOG.log(System.Logger.Level.WARNING, "Unable to read Incucyte instrument metadata from " + zip, error);
            }
        }
        return new Instrument(0, Double.NaN, Double.NaN, "");
    }

    private static Layout plateMap(Path root, String id, String diagnosticMap, boolean singlePlate) throws IOException {
        var empty = new Layout(Map.of(), Map.of(), 0, 0);
        var directory = root.resolve("EssenFiles/PlateMaps");
        if (!Files.isDirectory(directory)) return empty;
        List<Path> maps;
        try (var paths = Files.list(directory)) {
            maps = paths.filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".platemap")).toList();
        }
        var match = maps.stream().filter(path -> path.getFileName().toString().equalsIgnoreCase(id + ".PlateMap")
                || !diagnosticMap.isBlank() && path.getFileName().toString().equalsIgnoreCase(diagnosticMap + ".PlateMap")).findFirst();
        var file = match.orElse(singlePlate && maps.size() == 1 ? maps.getFirst() : null);
        if (file == null) return empty;
        try {
            var xml = DocumentBuilderFactory.newDefaultInstance();
            xml.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            xml.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            xml.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            xml.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var wells = xml.newDocumentBuilder().parse(file.toFile()).getElementsByTagName("well");
            int rows = 0, columns = 0;
            var conditions = new LinkedHashMap<String, String>();
            var codes = new LinkedHashMap<String, String>();
            var compounds = new LinkedHashMap<String, String>();
            for (int i = 0; i < wells.getLength(); i++) {
                var well = (Element) wells.item(i);
                int row = Integer.parseInt(well.getAttribute("row")), col = Integer.parseInt(well.getAttribute("col"));
                if (row < 0 || col < 0 || row >= 384 || col >= 384) continue;
                rows = Math.max(row + 1, rows);
                columns = Math.max(col + 1, columns);
                var name = HcsPlate.rowLabel(row) + HcsPlate.displayColumn(Integer.toString(col + 1));
                var items = well.getElementsByTagName("wellItem");
                var descriptions = new ArrayList<String>();
                var treatments = new ArrayList<String>();
                boolean control = false;
                for (int j = 0; j < items.getLength(); j++) {
                    var item = (Element) items.item(j);
                    var reference = (Element) item.getElementsByTagName("referenceItem").item(0);
                    if (reference == null || reference.getAttribute("displayName").isBlank()) continue;
                    var type = item.getAttribute("type");
                    var dose = item.getAttribute("concentration");
                    var density = item.getAttribute("seedingDensity");
                    var description = reference.getAttribute("displayName");
                    if (!dose.isBlank()) description += " (" + dose + " " + item.getAttribute("concentrationUnits") + ")";
                    if (!density.isBlank()) description += " (" + density + " " + item.getAttribute("seedingDensityUnits") + ")";
                    descriptions.add(type + ": " + description);
                    if (type.equalsIgnoreCase("Compound")) treatments.add(description);
                    if (!type.equalsIgnoreCase("CellType")) control |= CONTROL.matcher(type + " " + reference.getAttribute("displayName")).find();
                }
                if (!descriptions.isEmpty()) {
                    conditions.put(name, String.join("; ", descriptions));
                    var assignment = treatments.isEmpty() ? descriptions : treatments;
                    codes.put(name, control ? "CTL" : compounds.computeIfAbsent(
                            String.join(" + ", assignment.stream().sorted().toList()), key -> "C" + (compounds.size() + 1)));
                }
            }
            return new Layout(Map.copyOf(conditions), Map.copyOf(codes), rows, columns);
        } catch (Exception error) {
            LOG.log(System.Logger.Level.WARNING, "Unable to read Incucyte plate map " + file, error);
            return empty;
        }
    }

    String id() { return id; }
    List<HcsPlate.Field> fields(HcsPlate.Well well) { return fields.getOrDefault(well.id(), List.of()); }
    List<String> channels() { return channels; }
    List<LocalDateTime> times() { return times; }
    double[] seconds() { return times.stream().mapToDouble(time -> Duration.between(times.getFirst(), time).toSeconds()).toArray(); }
    double pixelSize() { return instrument.pixelSize(); }
    double magnification() { return instrument.magnification(); }
    String condition(String well) { return layout.conditions().get(well); }
    Map<String, String> codes() { return layout.codes(); }
    boolean available(HcsPlate.Field field, int t) {
        for (int c = 0; c < channels.size(); c++) if (file(field, t, c) != null) return true;
        return false;
    }
    Path file(HcsPlate.Field field, int t, int c) {
        return files.get(t).get(new Frame(field.well().id(), Integer.parseInt(field.id()), channels.get(c)));
    }
}
