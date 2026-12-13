package qupath.ext.cihcs;

import com.bc.zarr.ZarrArray;
import com.google.gson.JsonArray;
import qupath.lib.images.servers.PixelType;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class HcsPyramid implements HcsPixels {
    record Level(ZarrArray array, int width, int height, double downsample, double[] scale) {}

    private final Map<String, Integer> axes = new HashMap<>();
    private final Map<String, String> units = new HashMap<>();
    private final List<Level> levels;
    private final int[] shape;
    private final double[] globalScale;
    private final boolean calibratedScale;
    private record Block(int level, int[] start, int[] shape, Object samples) {}
    private java.lang.ref.SoftReference<Block> cached = new java.lang.ref.SoftReference<>(null);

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
            var globalTransforms = multiscale.getAsJsonArray("coordinateTransformations");
            globalScale = scale(globalTransforms);
            var datasetTransforms = multiscale.getAsJsonArray("datasets").get(0).getAsJsonObject()
                    .getAsJsonArray("coordinateTransformations");
            calibratedScale = hasScale(globalTransforms) || hasScale(datasetTransforms);
            var items = new ArrayList<Level>();
            for (var entry : multiscale.getAsJsonArray("datasets")) {
                var dataset = entry.getAsJsonObject();
                var array = HcsZarr.openArray(HcsPlate.group(group, dataset.get("path").getAsString()));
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
    @Override public List<Resolution> resolutions() {
        return levels.stream().map(level -> new Resolution(level.width(), level.height(), level.downsample())).toList();
    }

    @Override public PixelType pixelType() {
        return switch (levels.getFirst().array().getDataType().name()) {
            case "u1" -> PixelType.UINT8;
            case "u2" -> PixelType.UINT16;
            case "i2" -> PixelType.INT16;
            case "i4" -> PixelType.INT32;
            case "f4" -> PixelType.FLOAT32;
            case "f8" -> PixelType.FLOAT64;
            default -> throw new IllegalArgumentException("Unsupported raw image type: " + levels.getFirst().array().getDataType());
        };
    }

    @Override public int size(String axis) { int i = index(axis); return i < 0 ? 1 : shape[i]; }
    private int index(String axis) { return axes.getOrDefault(axis, -1); }

    @Override public Object read(int level, int t, int c, int z, int y, int x, int height, int width) throws IOException {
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
            var array=levels.get(level).array();
            int[] chunk=array.getChunks();
            long bytes=Character.digit(array.getDataType().name().charAt(1),10);
            var start=new int[size.length];
            var extent=new int[size.length];
            for(int i=0;i<chunk.length;i++){
                start[i]=offset[i]/chunk[i]*chunk[i];
                extent[i]=Math.min(chunk[i],array.getShape()[i]-start[i]);
                if(offset[i]+size[i]>start[i]+extent[i] || bytes>(64L<<20)/chunk[i])
                    return array.read(size,offset);
                bytes*=chunk[i];
            }
            if(java.util.Arrays.equals(size,extent))return array.read(size,offset);
            Block block;
            synchronized(this) {
                block=cached.get();
                if(block==null || block.level!=level || !java.util.Arrays.equals(start,block.start)) {
                    block=new Block(level,start,extent,array.read(extent,start));
                    cached=new java.lang.ref.SoftReference<>(block);
                }
            }
            int first=0;
            for(int i=0;i<size.length;i++)first=first*block.shape[i]+offset[i]-start[i];
            var pixels=java.lang.reflect.Array.newInstance(block.samples.getClass().getComponentType(),height*width);
            for(int row=0;row<height;row++)
                System.arraycopy(block.samples,first+row*extent[index("x")],pixels,row*width,width);
            return pixels;
        } catch (ucar.ma2.InvalidRangeException | RuntimeException error) {
            throw new IOException("Could not read the requested Zarr region.", error);
        }
    }

    @Override public double physical(String axis, boolean time) {
        var i = index(axis);
        if (i < 0 || !calibratedScale) return Double.NaN;
        return levels.getFirst().scale()[i] * globalScale[i] * unitFactor(units.get(axis), time);
    }

    static double unitFactor(String unit, boolean time) {
        var normalized = unit.strip().toLowerCase(java.util.Locale.ROOT).replace('μ', 'µ');
        return time ? switch (normalized) {
            case "nanosecond", "ns" -> 0.000000001;
            case "microsecond", "µs", "us" -> 0.000001;
            case "millisecond", "ms" -> 0.001;
            case "second", "s" -> 1;
            case "minute", "min" -> 60;
            case "hour", "h" -> 3600;
            case "day", "d" -> 86400;
            default -> Double.NaN;
        } : switch (normalized) {
            case "angstrom", "ångström", "å" -> 0.0001;
            case "nanometer", "nm" -> 0.001;
            case "micrometer", "micron", "µm", "um" -> 1;
            case "millimeter", "mm" -> 1000;
            case "centimeter", "cm" -> 10000;
            case "meter", "m" -> 1_000_000;
            default -> Double.NaN;
        };
    }

    private static boolean hasScale(JsonArray transforms) {
        if (transforms != null) for (var entry : transforms)
            if ("scale".equals(HcsPlate.text(entry.getAsJsonObject(), "type", ""))) return true;
        return false;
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
