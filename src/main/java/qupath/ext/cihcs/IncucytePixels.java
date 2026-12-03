package qupath.ext.cihcs;

import qupath.lib.images.servers.PixelType;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.FileImageInputStream;
import java.awt.Rectangle;
import java.awt.image.DataBuffer;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

final class IncucytePixels implements HcsPixels {
    private record Format(int width, int height, PixelType type) {}
    private final IncucytePlate plate;
    private final HcsPlate.Field field;
    private final Format format;
    private final List<Resolution> levels;

    IncucytePixels(IncucytePlate plate, HcsPlate.Field field) throws IOException {
        this.plate = plate;
        this.field = field;
        Format first = null;
        IOException error = null;
        outer: for (int t = 0; t < size("t"); t++) for (int c = 0; c < size("c"); c++) {
            var file = plate.file(field, t, c);
            if (file == null) continue;
            try {
                first = withReader(file, IncucytePixels::format);
                break outer;
            } catch (IOException failure) { error = failure; }
        }
        if (first == null) throw new IOException("No readable TIFF headers for Incucyte field " + field.path() + ".", error);
        format = first;
        var sizes = new ArrayList<Resolution>();
        for (int scale = 1; ; scale *= 2) {
            int width = Math.ceilDiv(format.width(), scale), height = Math.ceilDiv(format.height(), scale);
            sizes.add(new Resolution(width, height, scale));
            if (Math.max(width, height) <= 256) break;
        }
        levels = List.copyOf(sizes);
    }

    @Override public List<Resolution> resolutions() { return levels; }
    @Override public PixelType pixelType() { return format.type(); }
    @Override public int size(String axis) {
        return switch (axis) {
            case "x" -> format.width(); case "y" -> format.height(); case "z" -> 1;
            case "t" -> plate.times().size(); case "c" -> plate.channels().size();
            default -> throw new IllegalArgumentException("Unknown axis " + axis + ".");
        };
    }
    @Override public double physical(String axis, boolean time) {
        return !time && (axis.equals("x") || axis.equals("y")) ? plate.pixelSize() : Double.NaN;
    }

    boolean available(int t) {
        return plate.available(field, t);
    }

    double[] seconds() { return plate.seconds(); }

    List<String> missing() {
        var missing = new ArrayList<String>();
        for (int t = 0; t < size("t"); t++) for (int c = 0; c < size("c"); c++)
            if (plate.file(field, t, c) == null) missing.add(plane(t, c));
        return List.copyOf(missing);
    }

    void validate(BooleanSupplier cancelled) throws IOException {
        var failures = new ArrayList<>(missing());
        for (int t = 0; t < size("t"); t++) for (int c = 0; c < size("c"); c++) {
            HcsIntegrity.check(cancelled);
            var file = plate.file(field, t, c);
            if (file == null) continue;
            try {
                withReader(file, reader -> {
                    checkFormat(reader);
                    var param = reader.getDefaultReadParam();
                    param.setSourceSubsampling(16, 16, 0, 0);
                    reader.read(0, param);
                    return null;
                });
            } catch (IOException error) { failures.add(plane(t, c) + " · " + HcsIntegrity.message(error)); }
        }
        if (!failures.isEmpty()) throw new IOException("Unavailable Incucyte planes: " + String.join(", ", failures));
    }

    private String plane(int t, int c) { return "T" + (t + 1) + " (" + plate.times().get(t) + ") " + plate.channels().get(c); }

    @Override public Object read(int level, int t, int c, int z, int y, int x, int height, int width) throws IOException {
        var file = plate.file(field, t, c);
        // Keep the original timeline readable in the viewer. Workflows validate
        // these gaps before measuring or processing the image.
        if (file == null) return new int[Math.multiplyExact(width, height)];
        return withReader(file, reader -> {
            checkFormat(reader);
            int scale = (int) levels.get(level).downsample();
            var param = reader.getDefaultReadParam();
            int left = x * scale, top = y * scale;
            param.setSourceRegion(new Rectangle(left, top, Math.min(width * scale, format.width() - left),
                    Math.min(height * scale, format.height() - top)));
            param.setSourceSubsampling(scale, scale, 0, 0);
            var raster = reader.read(0, param).getRaster();
            return raster.getSamples(0, 0, width, height, 0, (int[]) null);
        });
    }

    private void checkFormat(ImageReader reader) throws IOException {
        if (!format.equals(format(reader))) throw new IOException("The TIFF dimensions or pixel type changed within the series.");
    }

    private static Format format(ImageReader reader) throws IOException {
        var raw = reader.getRawImageType(0);
        if (raw == null) raw = reader.getImageTypes(0).next();
        var sample = raw.getSampleModel();
        if (sample.getNumBands() != 1) throw new IOException("An Incucyte channel TIFF must have one band.");
        var type = switch (sample.getDataType()) {
            case DataBuffer.TYPE_BYTE -> PixelType.UINT8;
            case DataBuffer.TYPE_USHORT -> PixelType.UINT16;
            default -> throw new IOException("Unsupported Incucyte TIFF sample type " + sample.getDataType() + ".");
        };
        return new Format(reader.getWidth(0), reader.getHeight(0), type);
    }

    private static <T> T withReader(Path path, Read<T> task) throws IOException {
        try (var input = new FileImageInputStream(path.toFile())) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Unknown or damaged TIFF.");
            var reader = readers.next();
            try {
                reader.setInput(input, false, true);
                return task.read(reader);
            } finally { reader.dispose(); }
        } catch (IOException | RuntimeException error) {
            throw new IOException(path.getFileName() + " · " + HcsIntegrity.message(error), error);
        }
    }

    @FunctionalInterface private interface Read<T> { T read(ImageReader reader) throws IOException; }
}
