package qupath.ext.cihcs;

import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.ToIntFunction;

final class HcsQuality {
    record Position(String source, String plate, String well, int row, int column, int rows, int columns) {}
    record Field(Position position, String field, String content, boolean objectCoverage, Map<String, Double> metrics) {}
    record Well(Position position, int fields, int objectFields, String content, Map<String, Double> metrics) {}
    record Gradient(String source, String plate, String scope, String metric, int wells, Double rowSlope,
                    Double columnSlope, Double rowR, Double columnR, Double edgeDifference, Double cvPercent) {}
    record Report(List<Field> fields, List<Well> wells, List<Gradient> gradients, List<String> omissions) {}

    static Report plate(HcsPlate plate, Map<String, ProjectImageEntry<BufferedImage>> savedObjects, int patch,
                        BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws IOException {
        var fields = new ArrayList<HcsPlate.Field>();
        for (var well : plate.wells().values()) fields.addAll(plate.fields(well));
        var samples = new ArrayList<Field>();
        var missing = new ArrayList<String>();
        for (int i = 0; i < fields.size(); i++) {
            check(cancelled);
            var field = fields.get(i);
            var entry = savedObjects.get(field.path());
            try (var server = new HcsImageServer(plate, field)) {
                var hierarchy = entry == null ? null : entry.readHierarchy();
                boolean hasObjects = hierarchy != null && !hierarchy.isEmpty();
                samples.add(measure(server, position(plate, field.well()), field.id(), content(entry),
                        hasObjects ? hierarchy : null, patch, cancelled));
            } catch (IOException error) {
                missing.add(field.label(plate) + " · " + error.getMessage());
            }
            progress.accept((i + 1.0) / fields.size(), field.label(plate));
        }
        return aggregate(samples, missing);
    }

    static Report entries(List<ProjectImageEntry<BufferedImage>> entries, Set<String> objectIds, int patch,
                          BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var samples = new ArrayList<Field>();
        var missing = new ArrayList<String>();
        for (int i = 0; i < entries.size(); i++) {
            check(cancelled);
            var entry = entries.get(i);
            ImageData<BufferedImage> data = entry.readImageData();
            try (var server = data.getServer()) {
                if (server instanceof HcsImageServer hcs) {
                    var hierarchy = objectIds.contains(entry.getID()) ? data.getHierarchy() : null;
                    samples.add(measure(hcs, position(hcs.plate(), hcs.field().well()), hcs.field().id(),
                            content(entry), hierarchy, patch, cancelled));
                } else {
                    missing.add(entry.getImageName() + " · no HCS plate position");
                }
            } catch (IOException error) {
                missing.add(entry.getImageName() + " · " + error.getMessage());
            }
            progress.accept((i + 1.0) / entries.size(), entry.getImageName());
        }
        return aggregate(samples, missing);
    }

    private static String content(ProjectImageEntry<BufferedImage> entry) {
        return entry == null ? "" : entry.getMetadata().getOrDefault(HcsProjects.CONTENT, "");
    }

    private static Position position(HcsPlate plate, HcsPlate.Well well) {
        return new Position(plate.root().toUri().toASCIIString(), plate.name(), well.id(),
                plate.rows().indexOf(well.row()) + 1, plate.columns().indexOf(well.column()) + 1,
                plate.rows().size(), plate.columns().size());
    }

    private static Field measure(HcsImageServer server, Position position, String field, String content,
                                 PathObjectHierarchy hierarchy, int patch, BooleanSupplier cancelled) throws IOException {
        var metrics = new LinkedHashMap<String, Double>();
        int n = server.nChannels(), width = Math.min(server.getWidth(), patch), height = Math.min(server.getHeight(), patch);
        var stats = new Stats[n];
        Arrays.setAll(stats, band -> new Stats());
        double ceiling = saturationCeiling(server);
        var x = locations(server.getWidth(), width);
        var y = locations(server.getHeight(), height);
        for (int j = 0; j < y.length; j++) for (int i = 0; i < x.length; i++) {
            check(cancelled);
            var raster = server.region(0, server.hcsMetadata().t(), server.hcsMetadata().z(),
                    x[i], y[j], width, height).getRaster();
            for (int band = 0; band < n; band++)
                stats[band].add(raster, band, ceiling, i, j, x.length, y.length);
        }
        for (int band = 0; band < n; band++) {
            var name = "Ch " + (band + 1) + " " + server.getChannel(band).getName();
            stats[band].write(metrics, name, ceiling);
        }

        if (hierarchy != null) {
            var detections = hierarchy.getDetectionObjects();
            var cells = detections.stream().filter(PathObject::isCell).toList();
            var annotations = hierarchy.getAnnotationObjects();
            metrics.put("Cells", (double) cells.size());
            metrics.put("Other detections", (double) (detections.size() - cells.size()));
            metrics.put("Annotations", (double) annotations.size());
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
        metrics.values().removeIf(value -> !Double.isFinite(value));
        return new Field(position, field, content, hierarchy != null, metrics);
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

    private static Report aggregate(List<Field> fields, List<String> omissions) throws IOException {
        if (fields.isEmpty()) throw new IOException("No readable fields with HCS plate positions. " + String.join(" · ", omissions.stream().limit(3).toList()));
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
        return new Report(List.copyOf(fields), List.copyOf(wells), List.copyOf(gradients), List.copyOf(omissions));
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
        if (cancelled.getAsBoolean()) throw new CancellationException();
    }

    private HcsQuality() {}
}
