package qupath.ext.cihcs;

import qupath.lib.images.servers.PixelType;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** Reads cropped fields from the indexed tiles of a Pico well mosaic. */
final class PicoPixels implements HcsPixels {
    private record Plane(int time, int channel, int level) {}
    private record Tile(int x, int y, int z, int width, int height, int depth, long offset) {}
    private record UnreadableTile(Plane plane, Tile tile) {}

    private final PicoPlate plate;
    private final int fieldId;
    record WellIndex(Map<Plane,List<Tile>> tiles,List<UnreadableTile> unreadable,
                     List<Resolution> resolutions,List<Integer> levels,int bytes,int bits,int depth,int count){}
    private final Map<Plane,List<Tile>> tiles;
    private final List<UnreadableTile> unreadableTiles;
    private final List<Resolution> resolutions;
    private final List<Integer> nativeLevels;
    private final Map<Path, FileChannel> stores = new ConcurrentHashMap<>();
    private final int byteCount;
    private final int depth;
    private final int significantBits;
    private boolean closed;

    PicoPixels(PicoPlate plate, HcsPlate.Field field) throws IOException {
        this.plate = plate;
        fieldId = Integer.parseInt(field.id());
        var index=plate.tiles(field);
        tiles=index.tiles();unreadableTiles=index.unreadable();
        resolutions=index.resolutions();nativeLevels=index.levels();
        byteCount=index.bytes();significantBits=index.bits();depth=index.depth();
    }

    static WellIndex load(PicoPlate plate,HcsPlate.Field field)throws IOException{
        var acquisition=plate.acquisition();
        var tiles=new HashMap<Plane,List<Tile>>();
        var unreadableTiles=new ArrayList<UnreadableTile>();
        int bytes = 0, planes = 0, storedBits = 0;
        var levels = new TreeSet<Integer>();
        try (var connection = PicoPlate.connect(plate.index())) {
            var columns = new java.util.HashSet<String>();
            try (var statement = connection.createStatement();
                 var info = statement.executeQuery("PRAGMA table_info(SourceImageBase)")) {
                while (info.next()) columns.add(info.getString("name").toLowerCase(java.util.Locale.ROOT));
            }
            String z = columns.contains("coordz") ? "COALESCE(CoordZ, 0)" : "0";
            String sizeZ = columns.contains("sizez") ? "COALESCE(SizeZ, 1)" : "1";
            try (var query = connection.prepareStatement("""
                    SELECT ChannelId, Level, CoordX, CoordY, SizeX, SizeY, ImageIndex, BitsPerPixel,
                    """ + z + ", " + sizeZ + " FROM SourceImageBase WHERE ZoneIndex = ? AND TimeSeriesElementId = ?")) {
                query.setInt(1, plate.zone(field.well()));
                for (int t = 0; t < plate.timepoints().size(); t++) {
                    var timepoint = plate.timepoints().get(t);
                    var storeSize = Files.size(timepoint.store());
                    query.setInt(2, timepoint.id());
                    try (var result = query.executeQuery()) {
                        while (result.next()) {
                            int c = plate.channelIds().indexOf(result.getInt(1)), level = result.getInt(2);
                            if (c < 0 || level < 0 || level > 24) continue;
                            int x = result.getInt(3), y = result.getInt(4), w = result.getInt(5), h = result.getInt(6);
                            long offset = result.getLong(7);
                            int bits = result.getInt(8), tileZ = result.getInt(9), tileDepth = result.getInt(10);
                            int sampleBytes = bits > 0 && bits <= 8 ? 1 : bits <= 16 && bits > 8 ? 2 : 0;
                            if (x < 0 || y < 0 || w < 1 || h < 1 || tileZ < 0 || tileDepth < 1 || sampleBytes == 0
                                    || (bytes != 0 && bytes != sampleBytes))
                                throw new IOException("Unsupported Pico tile dimensions or pixel type.");
                            long length = Math.multiplyExact(Math.multiplyExact((long) w * h, tileDepth), sampleBytes);
                            var key = new Plane(t, c, level);
                            var tile = new Tile(x, y, tileZ, w, h, tileDepth, offset);
                            if (offset < 0 || offset > storeSize || length > storeSize - offset) {
                                unreadableTiles.add(new UnreadableTile(key, tile));
                                continue;
                            }
                            bytes = sampleBytes;
                            storedBits = Math.max(storedBits, bits);
                            planes = Math.max(planes, Math.addExact(tileZ, tileDepth));
                            levels.add(level);
                            tiles.computeIfAbsent(key, ignored -> new ArrayList<>()).add(tile);
                        }
                    }
                }
            }
        } catch (SQLException | ArithmeticException error) {
            throw new IOException("Could not read the tile index for Pico well " + field.well().id(), error);
        }
        if (!levels.contains(0)) throw new IOException("Missing full-resolution Pico tiles for well " + field.well().id());
        var nativeLevels = List.copyOf(levels);
        var resolutions = nativeLevels.stream().map(level -> {
            int factor = 1 << level;
            return new Resolution(Math.ceilDiv(acquisition.height(), factor), Math.ceilDiv(acquisition.width(), factor), factor);
        }).toList();
        tiles.replaceAll((key,list)->List.copyOf(list));
        int count=unreadableTiles.size()+tiles.values().stream().mapToInt(List::size).sum();
        return new WellIndex(Map.copyOf(tiles),List.copyOf(unreadableTiles),resolutions,nativeLevels,bytes,storedBits,planes,count);
    }

    @Override public List<Resolution> resolutions() { return resolutions; }
    int significantBits() { return significantBits; }
    @Override public PixelType pixelType() { return byteCount == 1 ? PixelType.UINT8 : PixelType.UINT16; }
    @Override public int size(String axis) {
        return switch (axis) {
            case "x" -> plate.acquisition().height();
            case "y" -> plate.acquisition().width();
            case "z" -> depth;
            case "t" -> plate.timepoints().size();
            case "c" -> plate.channels().size();
            default -> 1;
        };
    }

    @Override public double physical(String axis, boolean time) {
        if (!time && (axis.equals("x") || axis.equals("y"))) return plate.acquisition().micron();
        if (time && axis.equals("t") && size("t") > 1) {
            var all = plate.timepoints();
            double interval = (all.get(1).ticks() - all.getFirst().ticks()) / 10_000_000.0;
            if (interval > 0 && java.util.stream.IntStream.range(2, all.size()).allMatch(i ->
                    Math.abs((all.get(i).ticks() - all.get(i-1).ticks()) / 10_000_000.0 - interval) < 0.01))
                return interval;
        }
        return Double.NaN;
    }

    @Override public Object read(int level, int t, int c, int z, int y, int x, int height, int width) throws IOException {
        return readField(fieldId, level, t, c, z, y, x, height, width);
    }

    void validate(BooleanSupplier cancelled) throws IOException {
        for (var missing : unreadableTiles) {
            HcsIntegrity.check(cancelled);
            var plane = missing.plane();
            var tile = missing.tile();
            var acquisition = plate.acquisition();
            int scale = 1 << plane.level();
            int left = fieldId % acquisition.sitesX() * acquisition.width() / scale;
            int top = fieldId / acquisition.sitesX() * acquisition.height() / scale;
            if (left < (long) tile.x() + tile.width() && (long) left + Math.ceilDiv(acquisition.width(), scale) > tile.x()
                    && top < (long) tile.y() + tile.height() && (long) top + Math.ceilDiv(acquisition.height(), scale) > tile.y())
                throw new IOException("Pico level " + plane.level() + " · channel " + (plane.channel() + 1)
                        + " · Z " + tile.z() + " · T " + plane.time() + " · indexed tile is outside the image store.");
        }
        int block = 512;
        for (int level = 0; level < resolutions.size(); level++) {
            var resolution = resolutions.get(level);
            int width = resolution.width(), height = resolution.height();
            for (int t = 0; t < size("t"); t++) for (int c = 0; c < size("c"); c++) for (int z = 0; z < depth; z++) {
                for (int y = 0; y < height; y += block) for (int x = 0; x < width; x += block) {
                    HcsIntegrity.check(cancelled);
                    try {
                        readField(fieldId, level, t, c, z, y, x, Math.min(height - y, block), Math.min(width - x, block));
                    } catch (IOException error) {
                        throw new IOException("Pico level " + nativeLevels.get(level) + " · channel " + (c + 1)
                                + " · Z " + z + " · T " + t + " · x " + x + ", y " + y + " · " + error.getMessage(), error);
                    }
                }
            }
        }
    }

    int[] readField(int field, int level, int t, int c, int z, int y, int x, int height, int width) throws IOException {
        var acquisition = plate.acquisition();
        int fieldX = Math.multiplyExact(field % acquisition.sitesX(), acquisition.width());
        int fieldY = Math.multiplyExact(field / acquisition.sitesX(), acquisition.height());
        int nativeLevel = nativeLevels.get(level), bin = 1 << nativeLevel;
        // The native index places fields in mosaic order. Pixels inside each field
        // use the transposed axes also exposed by the Pico OME export.
        int left = fieldX / bin + y, top = fieldY / bin + x;
        var plane = tiles.getOrDefault(new Plane(t, c, nativeLevel), List.of());
        var values = new int[Math.multiplyExact(width, height)];
        int read = 0;
        for (var tile : plane) {
            if (z < tile.z || z >= tile.z + tile.depth) continue;
            int x0 = Math.max(left, tile.x), x1 = Math.min(left + height, tile.x + tile.width);
            int y0 = Math.max(top, tile.y), y1 = Math.min(top + width, tile.y + tile.height);
            if (x1 <= x0 || y1 <= y0) continue;
            readTile(store(t), tile, z, left, top, width, x0, x1, y0, y1, values);
            read += (x1 - x0) * (y1 - y0);
        }
        if (read != values.length) throw new IOException("The Pico store does not cover the requested field region at level " + nativeLevel + ".");
        return values;
    }

    private void readTile(FileChannel channel, Tile tile, int z, int left, int top, int width,
                          int x0, int x1, int y0, int y1, int[] values) throws IOException {
        int count = x1 - x0;
        int rowBytes = count * byteCount;
        int rows = y1 - y0;
        // For a clipped tile combine rows into a single bounded read. Do not fetch
        // a huge intervening area from an unusually wide tile for a narrow ROI.
        long stride=(long)tile.width*byteCount;
        long span=(rows-1L)*stride+rowBytes;
        int packed=Math.multiplyExact(rowBytes,rows);
        boolean contiguous=span<=4_194_304L && span<=Math.max(262_144L,4L*packed);
        var pixels=ByteBuffer.allocate(contiguous?(int)span:packed).order(ByteOrder.LITTLE_ENDIAN);
        long origin=tile.offset+(((long)(z-tile.z)*tile.height+y0-tile.y)*tile.width+x0-tile.x)*byteCount;
        if(contiguous)readFully(channel,pixels,origin);
        else for(int row=0;row<rows;row++){
            pixels.limit((row+1)*rowBytes);
            readFully(channel,pixels,origin+row*stride);
        }
        pixels.flip();
        for(int y=y0;y<y1;y++){
            if(contiguous)pixels.position((int)((y-y0)*stride));
            int at = (x0 - left) * width + y - top;
            for (int x = x0; x < x1; x++, at += width)
                values[at] = byteCount == 1 ? Byte.toUnsignedInt(pixels.get()) : Short.toUnsignedInt(pixels.getShort());
        }
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long offset) throws IOException {
        while (buffer.hasRemaining()) {
            int count = channel.read(buffer, offset);
            if (count <= 0) throw new EOFException("The Pico image file ends inside a tile.");
            offset += count;
        }
    }

    private synchronized FileChannel store(int time) throws IOException {
        if (closed) throw new IOException("The Pico field reader is closed.");
        var path = plate.timepoints().get(time).store();
        var current = stores.get(path);
        if (current != null) return current;
        var channel = FileChannel.open(path, StandardOpenOption.READ);
        stores.put(path, channel);
        return channel;
    }

    @Override public synchronized void close() throws IOException {
        closed = true;
        IOException failure = null;
        for (var channel : stores.values()) {
            try { channel.close(); }
            catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        stores.clear();
        if (failure != null) throw failure;
    }
}
