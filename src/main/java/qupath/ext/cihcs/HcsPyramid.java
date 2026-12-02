package qupath.ext.cihcs;

import com.bc.zarr.ZarrArray;
import com.google.gson.JsonArray;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import qupath.lib.images.servers.ImageServerMetadata;

final class HcsPyramid {
    record Level(ZarrArray array, int width, int height, double downsample, double[] scale) {}

    private final Map<String, Integer> axes = new HashMap<>();
    private final Map<String, String> units = new HashMap<>();
    private final List<Level> levels;
    private final int[] shape;
    private final double[] globalScale;

    HcsPyramid(Path group) throws IOException {
        try {
            var multiscale = HcsPlate.attributes(group).getAsJsonArray("multiscales").get(0).getAsJsonObject();
            for (var entry : multiscale.getAsJsonArray("axes")) {
                var axis = entry.getAsJsonObject();
                var name = axis.get("name").getAsString();
                if (axes.putIfAbsent(name, axes.size()) != null || !List.of("x", "y", "c", "z", "t").contains(name))
                    throw new IOException("Unsupported Zarr axis: " + name);
                units.put(name, HcsPlate.text(axis, "unit", ""));
            }
            if (index("x") != axes.size() - 1 || index("y") != axes.size() - 2 || axes.size() < 2)
                throw new IOException("The Zarr image needs Y, X as its final axes.");
            globalScale = scale(multiscale.getAsJsonArray("coordinateTransformations"));
            var items = new ArrayList<Level>();
            for (var entry : multiscale.getAsJsonArray("datasets")) {
                var dataset = entry.getAsJsonObject();
                var array = ZarrArray.open(HcsPlate.group(group, dataset.get("path").getAsString()));
                var size = array.getShape();
                if (size.length != axes.size()) throw new IOException("Zarr dimensions do not match the declared axes.");
                var scale = scale(dataset.getAsJsonArray("coordinateTransformations"));
                var base = items.isEmpty() ? null : items.getFirst();
                double downsample = base == null ? 1 : scale[index("x")] / base.scale()[index("x")];
                if (base != null && (!Double.isFinite(downsample) || downsample <= items.getLast().downsample()
                        || Double.compare(downsample, scale[index("y")] / base.scale()[index("y")]) != 0))
                    break; // The native viewer uses one XY downsample per pyramid level.
                if (base != null) {
                    var firstSize = base.array().getShape();
                    for (int i = 0; i < size.length - 2; i++)
                        if (size[i] != firstSize[i]) throw new IOException("Pyramid levels have inconsistent non-spatial dimensions.");
                    if (base.array().getDataType() != array.getDataType())
                        throw new IOException("Pyramid levels have inconsistent data types.");
                }
                items.add(new Level(array, size[index("x")], size[index("y")], downsample, scale));
            }
            levels = List.copyOf(items);
            shape = levels.getFirst().array().getShape();
        } catch (RuntimeException error) {
            throw new IOException("Invalid image pyramid in " + group, error);
        }
    }

    List<Level> levels() { return levels; }
    int size(String axis) { int i = index(axis); return i < 0 ? 1 : shape[i]; }
    private int index(String axis) { return axes.getOrDefault(axis, -1); }

    Object read(int level, int t, int c, int z, int y, int x, int height, int width) throws IOException {
        var offset = new int[axes.size()];
        var size = new int[axes.size()];
        java.util.Arrays.fill(size, 1);
        set(offset, "t", t);
        set(offset, "c", c);
        set(offset, "z", z);
        set(offset, "y", y);
        set(offset, "x", x);
        set(size, "y", height);
        set(size, "x", width);
        try {
            return levels.get(level).array().read(size, offset);
        } catch (ucar.ma2.InvalidRangeException | RuntimeException error) {
            throw new IOException("Could not read the requested Zarr region.", error);
        }
    }

    void calibrate(ImageServerMetadata.Builder metadata) {
        double x = physical("x", false), y = physical("y", false);
        if (x > 0 && y > 0) metadata.pixelSizeMicrons(x, y);
        double z = physical("z", false);
        if (size("z") > 1 && z > 0) metadata.zSpacingMicrons(z);
        double t = physical("t", true);
        if (size("t") > 1 && t > 0)
            metadata.timepoints(TimeUnit.SECONDS, IntStream.range(0, size("t")).mapToDouble(i -> i * t).toArray());
    }

    private double physical(String axis, boolean time) {
        var i = index(axis);
        if (i < 0) return Double.NaN;
        var unit = units.get(axis);
        double factor = time ? switch (unit) {
            case "second" -> 1; case "millisecond" -> 0.001; case "minute" -> 60; case "hour" -> 3600;
            default -> Double.NaN;
        } : switch (unit) {
            case "micrometer" -> 1; case "nanometer" -> 0.001; case "millimeter" -> 1000; case "meter" -> 1_000_000;
            default -> Double.NaN;
        };
        return levels.getFirst().scale()[i] * globalScale[i] * factor;
    }

    private void set(int[] array, String axis, int value) {
        int i = index(axis);
        if (i >= 0) array[i] = value;
    }

    private double[] scale(JsonArray transforms) {
        var result = new double[axes.size()];
        java.util.Arrays.fill(result, 1);
        if (transforms != null) for (var entry : transforms) {
            var transform = entry.getAsJsonObject();
            if ("scale".equals(HcsPlate.text(transform, "type", ""))) {
                var values = transform.getAsJsonArray("scale");
                if (values.size() != result.length) throw new IllegalArgumentException("Invalid scale transformation.");
                for (int i = 0; i < result.length; i++) {
                    result[i] *= values.get(i).getAsDouble();
                    if (!Double.isFinite(result[i]) || result[i] <= 0)
                        throw new IllegalArgumentException("Zarr scales must be positive.");
                }
            }
        }
        return result;
    }
}
