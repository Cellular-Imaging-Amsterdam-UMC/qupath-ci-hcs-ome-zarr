package qupath.ext.cihcs;

import qupath.lib.images.servers.ImageServerBuilder.DefaultImageServerBuilder;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.ToIntFunction;

final class HcsQuality {
    record Position(String source, String plate, String well, int row, int column, int rows, int columns) {}
    record Field(Position position, String field, String imageId, String content, boolean objectCoverage,
                 Map<String, Double> metrics, List<TimePoint> timepoints) {}
    record TimePoint(int index, Double seconds, Map<String, Double> metrics) {}
    record Well(Position position, int fields, int objectFields, String content, Map<String, Double> metrics) {}
    record Gradient(String source, String plate, String scope, String metric, int wells, Double rowSlope,
                    Double columnSlope, Double rowR, Double columnR, Double edgeDifference, Double cvPercent) {}
    record Validation(String source, String plate, int checkedFields, int skippedFields) {}
    record Report(List<Field> fields, List<Well> wells, List<Gradient> gradients, List<String> omissions,
                  List<Validation> validations) {}
    private record Outcome(Field sample, String skipped, String warning) {}

    static Report plate(HcsPlate plate, Map<String, ProjectImageEntry<BufferedImage>> savedObjects, int patch,
                        BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var samples = new ArrayList<Field>();
        var missing = new ArrayList<String>();
        var validation = scan(plate, savedObjects, Set.of(), true, patch, cancelled, progress, samples, missing);
        return aggregate(samples, missing, List.of(validation));
    }

    static Report entries(List<ProjectImageEntry<BufferedImage>> entries, Set<String> objectIds, int patch,
                          BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var inputs = new LinkedHashMap<URI, Map<String, ProjectImageEntry<BufferedImage>>>();
        var missing = new ArrayList<String>();
        for (var entry : entries) {
            check(cancelled);
            var builder = plateField(entry);
            if (builder != null) {
                var fields = inputs.computeIfAbsent(HcsServerBuilder.plateLocation(builder), key -> new LinkedHashMap<>());
                fields.merge(builder.getArgs()[1], entry, (first, next) -> objectIds.contains(next.getID()) ? next : first);
            } else {
                missing.add(entry.getImageName() + " · no HCS plate position");
            }
        }
        var samples = new ArrayList<Field>();
        var validations = new ArrayList<Validation>();
        int index = 0;
        for (var input : inputs.entrySet()) {
            check(cancelled);
            final int offset = index++;
            HcsPlate plate;
            try {
                plate = HcsPlate.open(input.getKey());
            } catch (IOException error) {
                missing.add(input.getKey() + " · could not open plate · " + HcsIntegrity.message(error));
                continue;
            }
            validations.add(scan(plate, input.getValue(), objectIds, false, patch, cancelled,
                    (fraction, message) -> progress.accept((offset + fraction) / inputs.size(), message), samples, missing));
        }
        progress.accept(1.0, "Plate validation complete");
        return aggregate(samples, missing, validations);
    }

    static DefaultImageServerBuilder<?> plateField(ProjectImageEntry<BufferedImage> entry) {
        if (entry.getServerBuilder() instanceof DefaultImageServerBuilder<?> builder
                && builder.getURI() != null
                && HcsServerBuilder.hasFieldArgs(builder.getArgs())) return builder;
        return null;
    }

    private static Validation scan(HcsPlate plate, Map<String, ProjectImageEntry<BufferedImage>> entries,
                                   Set<String> objectIds, boolean all, int patch, BooleanSupplier cancelled,
                                   BiConsumer<Double, String> progress, List<Field> samples, List<String> missing) throws Exception {
        var fields = new ArrayList<HcsPlate.Field>();
        for (var well : plate.wells().values()) {
            check(cancelled);
            try {
                fields.addAll(plate.fields(well));
            } catch (IOException error) {
                missing.add(plate.name() + " / " + well.id() + " · could not enumerate fields · " + HcsIntegrity.message(error));
            }
        }
        if (!all) {
            var available = fields.stream().map(HcsPlate.Field::path).collect(java.util.stream.Collectors.toSet());
            entries.keySet().stream().filter(path -> !available.contains(path))
                    .forEach(path -> missing.add(plate.name() + " / " + path + " · field could not be enumerated"));
        }
        int skipped = 0;
        int workers = Math.clamp(Runtime.getRuntime().availableProcessors(), 1, 4);
        try (var executor = Executors.newFixedThreadPool(workers)) {
            var jobs = new ArrayList<Future<Outcome>>(fields.size());
            BooleanSupplier stopped = () -> cancelled.getAsBoolean() || Thread.currentThread().isInterrupted();
            try {
                for (var field : fields) {
                    check(cancelled);
                    var entry = entries.get(field.path());
                    boolean readObjects = all ? !entries.isEmpty() : entry != null && objectIds.contains(entry.getID());
                    jobs.add(executor.submit(() -> inspect(plate, field, entry, all || entry != null,
                            readObjects, all, patch, stopped)));
                }
                for (int i = 0; i < jobs.size(); i++) {
                    check(cancelled);
                    var outcome = jobs.get(i).get();
                    if (outcome.sample() != null) samples.add(outcome.sample());
                    if (outcome.warning() != null) missing.add(outcome.warning());
                    if (outcome.skipped() != null) {
                        skipped++;
                        missing.add(outcome.skipped());
                    }
                    progress.accept((i + 1.0) / jobs.size(), "Checking " + fields.get(i).label(plate));
                }
            } catch (ExecutionException error) {
                if (error.getCause() instanceof CancellationException stoppedRun) throw stoppedRun;
                throw error;
            } finally {
                executor.shutdownNow();
            }
        }
        return new Validation(plate.location().toASCIIString(), plate.name(), fields.size(), skipped);
    }

    private static Outcome inspect(HcsPlate plate, HcsPlate.Field field, ProjectImageEntry<BufferedImage> entry,
                                   boolean measureField, boolean readObjects, boolean savedMode, int patch,
                                   BooleanSupplier cancelled) {
        check(cancelled);
        var label = field.label(plate);
        String warning = null;
        try {
            if (plate.hasZarrLabels()) HcsIntegrity.validateZarr(plate, field, cancelled);
            try (var server = new HcsImageServer(plate, field)) {
                if (server.pixels() instanceof IncucytePixels incucyte) incucyte.validate(cancelled);
                if (server.pixels() instanceof PicoPixels pico) pico.validate(cancelled);
                if (server.pixels() instanceof HcsRemotePixels remote) remote.validate(cancelled);
                if (!measureField) return new Outcome(null, null, null);
                PathObjectHierarchy hierarchy = null;
                if (readObjects) {
                    try {
                        hierarchy = entry == null ? null : entry.readHierarchy();
                        if (savedMode && (hierarchy == null || hierarchy.isEmpty()))
                            hierarchy = HcsLabels.hasEmptyCellMask(server, cancelled) ? new PathObjectHierarchy() : null;
                    } catch (CancellationException error) {
                        throw error;
                    } catch (IOException | RuntimeException error) {
                        hierarchy = null;
                        warning = label + " · object data unavailable · " + HcsIntegrity.message(error);
                    }
                }
                return new Outcome(measure(server, position(plate, field.well()), field.id(),
                        entry == null ? null : entry.getID(), content(entry),
                        hierarchy, patch, cancelled), null, warning);
            }
        } catch (CancellationException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            return new Outcome(null, label + " · " + HcsIntegrity.message(error), null);
        }
    }

    private static String content(ProjectImageEntry<BufferedImage> entry) {
        return entry == null ? "" : entry.getMetadata().getOrDefault(HcsProjects.CONTENT, "");
    }

    private static Position position(HcsPlate plate, HcsPlate.Well well) {
        return new Position(plate.location().toASCIIString(), plate.name(), well.id(),
                plate.rows().indexOf(well.row()) + 1, plate.columns().indexOf(well.column()) + 1,
                plate.rows().size(), plate.columns().size());
    }

    private static Field measure(HcsImageServer server, Position position, String field, String imageId, String content,
                                 PathObjectHierarchy hierarchy, int patch, BooleanSupplier cancelled) throws IOException {
        var metrics = new LinkedHashMap<String, Double>();
        int n = server.nChannels(), width = Math.min(server.getWidth(), patch), height = Math.min(server.getHeight(), patch);
        double ceiling = saturationCeiling(server);
        var x = locations(server.getWidth(), width);
        var y = locations(server.getHeight(), height);
        var frames = new ArrayList<TimePoint>();
        var means = new LinkedHashMap<String, java.util.DoubleSummaryStatistics>();
        var calibration = server.getPixelCalibration();
        for (int t = 0; t < server.nTimepoints(); t++) {
            var stats = new Stats[n];
            Arrays.setAll(stats, band -> new Stats());
            for (int j = 0; j < y.length; j++) for (int i = 0; i < x.length; i++) {
                check(cancelled);
                var raster = server.region(0, t, server.hcsMetadata().z(), x[i], y[j], width, height).getRaster();
                for (int band = 0; band < n; band++) stats[band].add(raster, band, ceiling, i, j, x.length, y.length);
            }
            var temporal = new LinkedHashMap<String, Double>();
            for (int band = 0; band < n; band++) {
                var name = "Ch " + (band + 1) + " " + server.getChannel(band).getName();
                stats[band].write(temporal, name, ceiling);
            }
            temporal.values().removeIf(value -> !Double.isFinite(value));
            temporal.forEach((name, value) -> means.computeIfAbsent(name, key -> new java.util.DoubleSummaryStatistics()).accept(value));
            if (server.nTimepoints() > 1) {
                if (hierarchy != null) objectMetrics(server, hierarchy, temporal, t);
                double seconds = calibration.nTimepoints() > t
                        ? calibration.getTimepoint(t) * calibration.getTimeUnit().toNanos(1) / 1e9 : Double.NaN;
                frames.add(new TimePoint(t + 1, Double.isFinite(seconds) ? seconds : null, temporal));
            }
        }
        means.forEach((name, values) -> metrics.put(name, values.getAverage()));
        if (hierarchy != null) objectMetrics(server, hierarchy, metrics, -1);
        return new Field(position, field, imageId, content, hierarchy != null, metrics, List.copyOf(frames));
    }

    private static void objectMetrics(HcsImageServer server, PathObjectHierarchy hierarchy, Map<String, Double> metrics, int time) {
        var detections = hierarchy.getDetectionObjects().stream()
                .filter(object -> time < 0 || object.hasROI() && object.getROI().getT() == time).toList();
        var cells = detections.stream().filter(PathObject::isCell).toList();
        long annotations = hierarchy.getAnnotationObjects().stream()
                .filter(object -> time < 0 || object.hasROI() && object.getROI().getT() == time).count();
        metrics.put("Cells", (double) cells.size());
        metrics.put("Other detections", (double) (detections.size() - cells.size()));
        metrics.put("Annotations", (double) annotations);
        var areas = cells.stream().filter(object -> object.hasROI() && object.getROI().isArea())
                .mapToDouble(object -> object.getROI().getArea()).toArray();
        if (areas.length > 0) {
            var calibration = server.getPixelCalibration();
            if (calibration.hasPixelSizeMicrons())
                metrics.put("Median cell area (µm²)", median(areas)
                        * calibration.getPixelWidthMicrons() * calibration.getPixelHeightMicrons());
            else metrics.put("Median cell area (px²)", median(areas));
        }
    }

    private static int[] locations(int extent, int patch) {
        return java.util.stream.IntStream.of(0, (extent - patch) / 2, extent - patch).distinct().toArray();
    }

    private static double saturationCeiling(HcsImageServer server) {
        if (server.pixels() instanceof PicoPixels pico) return Math.pow(2, pico.significantBits()) - 1;
        var bits = server.hcsMetadata().details().get("OME significant bits");
        if (bits != null) {
            try {
                double ceiling = Math.pow(2, Integer.parseInt(bits)) - 1;
                if (ceiling > 0 && ceiling <= server.getPixelType().getUpperBound().doubleValue()) return ceiling;
            } catch (NumberFormatException ignored) {}
        }
        return server.getPixelType().isFloatingPoint() ? Double.NaN : server.getPixelType().getUpperBound().doubleValue();
    }

    private static final class Stats {
        long count, high, focusCount;
        double sum, squares, laplace, laplace2;
        final double[] border = new double[4];
        final long[] borderCount = new long[4];

        void add(Raster raster, int band, double ceiling, int tileX, int tileY, int nx, int ny) {
            double block = 0;
            long blockCount = 0;
            int w = raster.getWidth(), h = raster.getHeight();
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                double value = raster.getSampleDouble(x, y, band);
                if (!Double.isFinite(value)) continue;
                block += value;
                blockCount++;
                sum += value;
                squares += value * value;
                count++;
                if (value >= ceiling) high++;
                if (x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                    double l = raster.getSampleDouble(x - 1, y, band) + raster.getSampleDouble(x + 1, y, band)
                            + raster.getSampleDouble(x, y - 1, band) + raster.getSampleDouble(x, y + 1, band) - 4 * value;
                    if (Double.isFinite(l)) {
                        laplace += l;
                        laplace2 += l * l;
                        focusCount++;
                    }
                }
            }
            if (nx > 1 && tileX == 0) addBorder(0, block, blockCount);
            if (nx > 1 && tileX == nx - 1) addBorder(1, block, blockCount);
            if (ny > 1 && tileY == 0) addBorder(2, block, blockCount);
            if (ny > 1 && tileY == ny - 1) addBorder(3, block, blockCount);
        }

        private void addBorder(int i, double block, long count) { border[i] += block; borderCount[i] += count; }

        void write(Map<String, Double> output, String name, double ceiling) {
            if (count == 0) return;
            double mean = sum / count;
            double variance = Math.max(0, squares / count - mean * mean);
            output.put(name + " mean intensity", mean);
            output.put(name + " intensity SD", Math.sqrt(variance));
            if (Double.isFinite(ceiling)) output.put(name + " saturated (%)", 100.0 * high / count);
            if (focusCount > 0 && variance > 0) {
                double focusMean = laplace / focusCount;
                output.put(name + " focus score", Math.max(0, laplace2 / focusCount - focusMean * focusMean) / variance);
            }
            writeGradient(output, name + " field left-right (%)", 0, 1, mean);
            writeGradient(output, name + " field top-bottom (%)", 2, 3, mean);
        }

        private void writeGradient(Map<String, Double> output, String name, int a, int b, double mean) {
            if (borderCount[a] > 0 && borderCount[b] > 0 && mean != 0)
                output.put(name, 100 * (border[b] / borderCount[b] - border[a] / borderCount[a]) / Math.abs(mean));
        }
    }

    private static Report aggregate(List<Field> fields, List<String> omissions, List<Validation> validations) {
        var groups = new LinkedHashMap<String, List<Field>>();
        for (var field : fields) groups.computeIfAbsent(field.position().source() + '\0' + field.position().well(),
                ignored -> new ArrayList<>()).add(field);
        var wells = new ArrayList<Well>();
        for (var list : groups.values()) {
            var first = list.getFirst();
            int coverage = (int) list.stream().filter(Field::objectCoverage).count();
            var byMetric = new LinkedHashMap<String, List<Double>>();
            for (var field : list) field.metrics().forEach((name, value) ->
                    byMetric.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value));
            var metrics = new LinkedHashMap<String, Double>();
            byMetric.forEach((key, values) -> metrics.put(key, median(values.stream().mapToDouble(Double::doubleValue).toArray())));
            if (coverage > 0) {
                metrics.put("Cells / measured field", metrics.remove("Cells"));
                metrics.put("Cells in measured fields", byMetric.get("Cells").stream().mapToDouble(Double::doubleValue).sum());
            }
            wells.add(new Well(first.position(), list.size(), coverage, first.content(), metrics));
        }
        var plates = new LinkedHashMap<String, List<Well>>();
        wells.forEach(well -> plates.computeIfAbsent(well.position().source(), ignored -> new ArrayList<>()).add(well));
        var gradients = new ArrayList<Gradient>();
        for (var list : plates.values()) {
            gradients.addAll(gradients(list, "All sampled wells"));
            var controls = list.stream().filter(well -> "CTL".equalsIgnoreCase(well.content())).toList();
            if (controls.size() >= 3 && controls.size() < list.size()) gradients.addAll(gradients(controls, "CTL wells"));
        }
        return new Report(List.copyOf(fields), List.copyOf(wells), List.copyOf(gradients), List.copyOf(omissions), List.copyOf(validations));
    }

    private static List<Gradient> gradients(List<Well> wells, String scope) {
        var position = wells.getFirst().position();
        var result = new ArrayList<Gradient>();
        var metrics = new java.util.LinkedHashSet<String>();
        wells.forEach(well -> metrics.addAll(well.metrics().keySet()));
        for (var metric : metrics) {
            var available = wells.stream().filter(well -> well.metrics().containsKey(metric)).toList();
            if (available.size() < 3) continue;
            var row = slope(available, metric, p -> p.row());
            var col = slope(available, metric, p -> p.column());
            var edges = available.stream().filter(well -> isEdge(well.position())).mapToDouble(well -> well.metrics().get(metric)).toArray();
            var interior = available.stream().filter(well -> !isEdge(well.position())).mapToDouble(well -> well.metrics().get(metric)).toArray();
            var values = available.stream().mapToDouble(well -> well.metrics().get(metric)).toArray();
            double sum = Arrays.stream(values).sum(), mean = sum / values.length;
            double var = Arrays.stream(values).map(v -> (v - mean) * (v - mean)).sum() / (values.length - 1);
            result.add(new Gradient(position.source(), position.plate(), scope, metric, available.size(),
                    row[0], col[0], row[1], col[1], edges.length == 0 || interior.length == 0 ? null : median(edges) - median(interior),
                    mean == 0 ? null : 100 * Math.sqrt(var) / Math.abs(mean)));
        }
        return result;
    }

    private static boolean isEdge(Position p) {
        return p.row() == 1 || p.row() == p.rows() || p.column() == 1 || p.column() == p.columns();
    }

    private static Double[] slope(List<Well> wells, String metric, ToIntFunction<Position> axis) {
        double sx = 0, sy = 0, sxx = 0, syy = 0, sxy = 0;
        for (var well : wells) {
            double x = axis.applyAsInt(well.position()), y = well.metrics().get(metric);
            sx += x; sy += y; sxx += x*x; syy += y*y; sxy += x*y;
        }
        int n = wells.size();
        double xx = sxx - sx * sx / n, yy = syy - sy * sy / n, xy = sxy - sx * sy / n;
        return new Double[]{xx <= 0 ? null : xy / xx, xx <= 0 || yy <= 0 ? null : Math.clamp(xy / Math.sqrt(xx * yy), -1, 1)};
    }

    private static double median(double[] values) {
        Arrays.sort(values);
        return (values[values.length / 2] + values[(values.length - 1) / 2]) / 2;
    }

    private static void check(BooleanSupplier cancelled) {
        HcsIntegrity.check(cancelled);
    }

    private HcsQuality() {}
}
