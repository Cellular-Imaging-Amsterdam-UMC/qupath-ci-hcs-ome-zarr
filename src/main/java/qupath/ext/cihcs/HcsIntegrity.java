package qupath.ext.cihcs;

import com.bc.zarr.ZarrArray;
import org.blosc.JBlosc;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.StringJoiner;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Reads the stored pixels without depending on the sample regions used for QC metrics. */
final class HcsIntegrity {
    static void validateSource(HcsImageServer server, BooleanSupplier cancelled) throws IOException {
        check(cancelled);
        if (server.pixels() instanceof IncucytePixels incucyte) incucyte.validate(cancelled);
        else if (server.pixels() instanceof PicoPixels pico) pico.validate(cancelled);
        else if (server.pixels() instanceof HcsRemotePixels) server.contrastSample();
        else validateGroup(server.group(), "Image", cancelled);
    }

    static void validateLabel(HcsImageServer server, String label, BooleanSupplier cancelled) throws IOException {
        validateGroup(HcsPlate.group(server.group(), "labels/" + label), "Label " + label, cancelled);
    }

    static void validateZarr(HcsPlate plate, HcsPlate.Field field, BooleanSupplier cancelled) throws IOException {
        var image = HcsPlate.group(plate.root(), field.path());
        try {
            validateGroup(image, "Image", cancelled);
            for (var label : HcsLabels.names(image))
                validateGroup(HcsPlate.group(image, "labels/" + label), "Label " + label, cancelled);
        } catch (CancellationException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new IOException("Invalid Zarr metadata: " + message(error), error);
        }
    }

    private static void validateGroup(Path group, String name, BooleanSupplier cancelled) throws IOException {
        var scales = HcsPlate.attributes(group).getAsJsonArray("multiscales");
        if (scales == null || scales.isEmpty()) throw new IOException(name + " has no pyramid metadata.");
        for (var scale : scales) {
            var multiscale = scale.getAsJsonObject();
            var datasets = multiscale.getAsJsonArray("datasets");
            if (datasets == null || datasets.isEmpty()) throw new IOException(name + " has no pyramid levels.");
            int channelAxis = -1;
            var axes = multiscale.getAsJsonArray("axes");
            if (axes != null) for (int i = 0; i < axes.size(); i++) {
                var axis = axes.get(i);
                if (axis.isJsonObject() && "c".equals(HcsPlate.text(axis.getAsJsonObject(), "name", ""))) channelAxis = i;
            }
            for (int i = 0; i < datasets.size(); i++) {
                check(cancelled);
                var location = datasets.get(i).getAsJsonObject().get("path").getAsString();
                var description = name + " · pyramid level " + i + " (" + location + ")";
                try {
                    validateArray(HcsPlate.group(group, location), channelAxis, cancelled);
                } catch (CancellationException error) {
                    throw error;
                } catch (IOException | RuntimeException error) {
                    throw new IOException(description + " · " + message(error), error);
                }
            }
        }
    }

    private static void validateArray(Path path, int channelAxis, BooleanSupplier cancelled) throws IOException {
        var array = HcsZarr.openArray(path);
        var shape = array.getShape();
        var chunks = array.getChunks();
        var grid = new int[shape.length];
        long length = Character.digit(array.getDataType().name().charAt(1), 10);
        if (shape.length == 0 || shape.length != chunks.length) throw new IOException("Invalid Zarr dimensions.");
        for (int i = 0; i < grid.length; i++) {
            if (shape[i] < 1 || chunks[i] < 1) throw new IOException("Invalid Zarr dimensions.");
            grid[i] = Math.ceilDiv(shape[i], chunks[i]);
            length = Math.multiplyExact(length, chunks[i]);
        }
        verifyChunks(path, array, grid, Math.toIntExact(length), channelAxis, cancelled);
    }

    private static void verifyChunks(Path path, ZarrArray array, int[] grid, int length, int channelAxis,
                                     BooleanSupplier cancelled) throws IOException {
        var coordinates = new int[grid.length];
        var separator = array.getDimensionSeparator().getSeparatorChar();
        var compressor = array.getCompressor();
        boolean blosc = "blosc".equals(compressor.getId());
        boolean zstd = HcsZarr.zstd(path);
        var decoded = blosc ? ByteBuffer.allocate(length) : null;
        var counter = new DecodedLength(length);
        while (true) {
            check(cancelled);
            var joiner = new StringJoiner(separator);
            for (int coordinate : coordinates) joiner.add(Integer.toString(coordinate));
            var key = joiner.toString();
            try (var raw = Files.newInputStream(path.resolve(key));
                 var input = zstd ? new io.airlift.compress.zstd.ZstdInputStream(raw) : raw) {
                if (blosc) {
                    // jzarr's Blosc wrapper discards the decoder return code. Check it explicitly.
                    var encoded = input.readNBytes(Math.addExact(length, JBlosc.OVERHEAD + 1));
                    verifyBlosc(encoded, decoded);
                } else {
                    counter.count = 0;
                    compressor.uncompress(input, counter);
                    if (counter.count != length) throw new IOException("Unexpected decoded length.");
                }
            } catch (NoSuchFileException ignored) {
                // Zarr v2 permits absent chunks, which read as the array's fill value.
            } catch (IOException | RuntimeException error) {
                var channel = channelAxis >= 0 && channelAxis < grid.length && array.getChunks()[channelAxis] == 1
                        ? " · channel " + (coordinates[channelAxis] + 1) : "";
                throw new IOException("Chunk " + key + channel + " · " + message(error), error);
            }
            int axis = grid.length - 1;
            while (++coordinates[axis] == grid[axis]) {
                coordinates[axis] = 0;
                if (--axis < 0) return;
            }
        }
    }

    private static void verifyBlosc(byte[] bytes, ByteBuffer decoded) throws IOException {
        var encoded = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int length = decoded.capacity();
        if (bytes.length < JBlosc.OVERHEAD || bytes.length > (long) length + JBlosc.OVERHEAD
                || encoded.getInt(4) != length || encoded.getInt(12) != bytes.length)
            throw new IOException("Invalid Blosc block header or length.");
        decoded.clear();
        if (JBlosc.decompressCtx(encoded, decoded, length, 1) != length)
            throw new IOException("Blosc decompression failed.");
    }

    private static final class DecodedLength extends OutputStream {
        private final long expected;
        private long count;

        private DecodedLength(long expected) { this.expected = expected; }
        @Override public void write(int value) throws IOException { writeLength(1); }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException { writeLength(length); }
        private void writeLength(int amount) throws IOException {
            count += amount;
            if (count > expected) throw new IOException("Decoded chunk is larger than expected.");
        }
    }

    static String message(Throwable error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    static void check(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException();
    }

    private HcsIntegrity() {}
}
