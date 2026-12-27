package qupath.ext.cihcs;

import qupath.lib.images.servers.ImageChannel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

final class PicoPlate {
    private static final Pattern PIXEL_FILE = Pattern.compile("images-(\\d+)\\.db", Pattern.CASE_INSENSITIVE);
    private static final Pattern WELL_NAME = Pattern.compile("([A-Z]+)0*([1-9]\\d*)");
    record Acquisition(String id, String name, int width, int height, int sitesX, int sitesY, double micron, double objective) {}
    record Time(int id, Path store, long ticks) {}

    private final Path index;
    private final Acquisition acquisition;
    private final List<Time> timepoints;
    private final Map<String, HcsPlate.Well> wells;
    private final Map<String, Integer> zones;
    private final List<HcsImageMetadata.Channel> channels;
    private final List<Integer> channelIds;
    private final Map<String, String> details;

    private PicoPlate(Path index, Acquisition acquisition, List<Time> timepoints, Map<String, HcsPlate.Well> wells,
                      Map<String, Integer> zones, List<HcsImageMetadata.Channel> channels,
                      List<Integer> channelIds, Map<String, String> details) {
        this.index = index;
        this.acquisition = acquisition;
        this.timepoints = List.copyOf(timepoints);
        this.wells = java.util.Collections.unmodifiableMap(wells);
        this.zones = Map.copyOf(zones);
        this.channels = List.copyOf(channels);
        this.channelIds = List.copyOf(channelIds);
        this.details = Map.copyOf(details);
    }

    static boolean isInput(Path path) {
        if (Files.isDirectory(path)) return Files.isRegularFile(path.resolve("experiment.db"));
        var name = path.getFileName();
        return name != null && Files.isRegularFile(path) && (name.toString().equalsIgnoreCase("experiment.db")
                || PIXEL_FILE.matcher(name.toString()).matches());
    }

    // Only immutable descriptors are shared. Each field reader owns its file channels.
    private record Stamp(long bytes,java.nio.file.attribute.FileTime modified,Object fileKey) {
        static Stamp of(Path path) throws IOException {
            var a=Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class);
            return new Stamp(a.size(),a.lastModifiedTime(),a.fileKey());
        }
    }
    private record Snapshot(Stamp index,List<Stamp> stores,HcsPlate plate) {
        boolean current(Stamp now)throws IOException {
            if(!index.equals(now))return false;
            var times=plate.pico().timepoints;
            for(int i=0;i<times.size();i++)
                if(!stores.get(i).equals(Stamp.of(times.get(i).store())))return false;
            return true;
        }
    }
    private static final Map<Path,Snapshot> RECENT=new LinkedHashMap<>(4,.75f,true);
    private final Map<Integer,PicoPixels.WellIndex> wellIndices=new LinkedHashMap<>(32,.75f,true);
    private int cachedTiles;

    synchronized PicoPixels.WellIndex tiles(HcsPlate.Field field) throws IOException {
        int key=zone(field.well());
        var cached=wellIndices.get(key);
        if(cached!=null)return cached;
        var loaded=PicoPixels.load(this,field);
        int limit=300_000;
        if(loaded.count()<=limit){
            var it=wellIndices.values().iterator();
            while(it.hasNext() && (cachedTiles+loaded.count()>limit || wellIndices.size()>=64)){
                cachedTiles-=it.next().count();
                it.remove();
            }
            wellIndices.put(key,loaded);
            cachedTiles+=loaded.count();
        }
        return loaded;
    }

    static synchronized HcsPlate open(Path path) throws IOException {
        var index = (Files.isDirectory(path) ? path.resolve("experiment.db")
                : path.resolveSibling("experiment.db")).toRealPath();
        var stamp=Stamp.of(index);
        var cached=RECENT.get(index);
        if(cached!=null && cached.current(stamp))return cached.plate();
        RECENT.remove(index);
        var plate=read(index);
        var stores=new ArrayList<Stamp>();
        for(var t:plate.pico().timepoints)stores.add(Stamp.of(t.store()));
        if(!stamp.equals(Stamp.of(index)))throw new IOException("Pico index changed while opening the plate. Reopen it.");
        if(RECENT.size()>=2)RECENT.remove(RECENT.keySet().iterator().next());
        RECENT.put(index,new Snapshot(stamp,List.copyOf(stores),plate));
        return plate;
    }

    private static HcsPlate read(Path index)throws IOException{
        try (var connection = connect(index)) {
            var name = index.getParent().getFileName().toString();
            try (var statement = connection.createStatement();
                 var experiment = statement.executeQuery("SELECT Name FROM ExperimentBase LIMIT 1")) {
                if (experiment.next() && experiment.getString(1) != null && !experiment.getString(1).isBlank())
                    name = experiment.getString(1);
            }

            var timepoints = new ArrayList<Time>();
            String acquisitionId = null;
            // Each acquired time point has an indexed companion image store.
            try (var statement = connection.createStatement();
                 var series = statement.executeQuery("SELECT Id, AcquisitionId, DateCreated FROM TimeSeriesElement "
                         + "WHERE HasImages = 1 ORDER BY Number, Id")) {
                while (series.next()) {
                    int id = series.getInt(1);
                    var store = index.resolveSibling("images-" + id + ".db");
                    if (!Files.isRegularFile(store)) throw new IOException("Missing Pico pixel file: " + store.getFileName());
                    var next = series.getString(2);
                    if (acquisitionId != null && !acquisitionId.equals(next))
                        throw new IOException("This Pico experiment contains multiple acquisition configurations.");
                    acquisitionId = next;
                    timepoints.add(new Time(id, store.toRealPath(), series.getLong(3)));
                }
            }
            if (timepoints.isEmpty()) throw new IOException("The Pico experiment has no acquired images.");

            Acquisition acquisition;
            List<String> rows;
            List<String> columns;
            try (var query = connection.prepareStatement("""
                    SELECT a.Name, a.SensorSizeXPixels, a.SensorSizeYPixels,
                           z.SitesX, z.SitesY, a.PixelSizeUm, a.Objective, t.GeometryX, t.GeometryY
                    FROM AcquisitionExp a
                    LEFT JOIN AutomaticZonesParametersExp z ON z.AcquisitionId = a.Id
                    JOIN TimeSeries t ON t.Id = a.TimeSeriesId
                    WHERE a.Id = ?
                    """)) {
                query.setString(1, acquisitionId);
                try (var result = query.executeQuery()) {
                    if (!result.next()) throw new IOException("Missing Pico acquisition settings.");
                    acquisition = new Acquisition(acquisitionId, result.getString(1), result.getInt(2), result.getInt(3),
                            Math.max(1, result.getInt(4)), Math.max(1, result.getInt(5)), result.getDouble(6), result.getDouble(7));
                    int nx = result.getInt(8), ny = result.getInt(9);
                    if (nx < 1 || ny < 1 || (long) nx * ny > 20_000 || acquisition.width < 1 || acquisition.height < 1
                            || (long) acquisition.sitesX * acquisition.sitesY > 10_000)
                        throw new IOException("Invalid Pico plate or field dimensions.");
                    rows = IntStream.range(0, ny).mapToObj(PicoPlate::rowName).toList();
                    columns = IntStream.rangeClosed(1, nx).mapToObj(Integer::toString).toList();
                }
            }

            var wells = new LinkedHashMap<String, HcsPlate.Well>();
            var zones = new LinkedHashMap<String, Integer>();
            try (var query = connection.prepareStatement("""
                    SELECT Name, ZoneIndex FROM Well WHERE AcquisitionId = ? AND HasImages = 1 ORDER BY CoordY, CoordX
                    """)) {
                query.setString(1, acquisitionId);
                try (var result = query.executeQuery()) {
                    while (result.next()) {
                        var match = WELL_NAME.matcher(result.getString(1).toUpperCase(Locale.ROOT));
                        if (!match.matches() || !rows.contains(match.group(1)) || !columns.contains(match.group(2)))
                            throw new IOException("Invalid Pico well: " + result.getString(1));
                        var well = new HcsPlate.Well(match.group(1), match.group(2), match.group(1) + "/" + match.group(2));
                        if (wells.put(well.id(), well) != null) throw new IOException("Duplicate Pico well: " + well.id());
                        zones.put(well.path(), result.getInt(2));
                    }
                }
            }
            if (wells.isEmpty()) throw new IOException("The Pico experiment has no recorded wells.");

            var channels = new ArrayList<HcsImageMetadata.Channel>();
            var channelIds = new ArrayList<Integer>();
            var details = new LinkedHashMap<String, String>();
            details.put("HCS source format", "ImageXpress Pico");
            if (acquisition.name != null) details.put("HCS acquisition", acquisition.name);
            try (var query = connection.prepareStatement("""
                    SELECT ChannelNumber, Name, Dye, Color, Excitation, Emission, ExposureValue
                    FROM ImageChannelExp WHERE AcquisitionId = ? AND ChannelNumber IN
                    (SELECT DISTINCT ChannelId FROM SourceImageBase WHERE TimeSeriesElementId = ? AND Level = 0)
                    ORDER BY ChannelNumber
                    """)) {
                query.setString(1, acquisitionId);
                query.setInt(2, timepoints.getFirst().id);
                try (var result = query.executeQuery()) {
                    while (result.next()) {
                        int number = result.getInt(1);
                        var dye = result.getString(3);
                        var channel = dye == null || dye.isBlank() ? result.getString(2) : dye.toLowerCase(Locale.ROOT);
                        if (channel == null || channel.isBlank()) channel = "Channel " + (number + 1);
                        var color = result.getString(4);
                        int rgb = color != null && color.matches("#?[0-9a-fA-F]{6}")
                                ? Integer.parseInt(color.replace("#", ""), 16) : ImageChannel.getDefaultChannelColor(channels.size());
                        channels.add(new HcsImageMetadata.Channel(ImageChannel.getInstance(channel, rgb), true, Double.NaN, Double.NaN, false));
                        channelIds.add(number);
                        for (int i = 5; i <= 6; i++) {
                            int wave = result.getInt(i);
                            if (wave > 0) details.put("Pico channel " + channels.size() + (i == 5 ? " excitation" : " emission"), wave + " nm");
                        }
                        double exposure = result.getDouble(7);
                        if (exposure > 0) details.put("Pico channel " + channels.size() + " exposure", Double.toString(exposure));
                    }
                }
            }
            if (channels.isEmpty()) throw new IOException("The Pico experiment has no recorded channels.");
            var pico = new PicoPlate(index, acquisition, timepoints, wells, zones, channels, channelIds, details);
            return new HcsPlate(index, name, rows, columns, pico.wells, Map.of(), Map.of(), pico,
                    acquisition.sitesX() * acquisition.sitesY());
        } catch (SQLException | RuntimeException error) {
            throw new IOException("Could not read the Pico experiment index: " + index.getFileName(), error);
        }
    }

    static Connection connect(Path index) throws SQLException, IOException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException error) {
            throw new IOException("ImageXpress Pico requires the SQLite JDBC driver supplied with QuPath Standalone Full.", error);
        }
        return DriverManager.getConnection("jdbc:sqlite:" + index.toUri().toASCIIString() + "?mode=ro&immutable=1");
    }

    List<HcsPlate.Field> fields(HcsPlate.Well well) {
        return IntStream.range(0, acquisition.sitesX * acquisition.sitesY)
                .mapToObj(i -> new HcsPlate.Field(well, well.path() + "/" + i, Integer.toString(i), null)).toList();
    }

    int zone(HcsPlate.Well well) { return zones.get(well.path()); }
    Path index() { return index; }
    Acquisition acquisition() { return acquisition; }
    List<Time> timepoints() { return timepoints; }
    List<HcsImageMetadata.Channel> channels() { return channels; }
    List<Integer> channelIds() { return channelIds; }
    Map<String, String> details() { return details; }

    private static String rowName(int n) {
        var name = new StringBuilder();
        for (int value = n + 1; value > 0; value = (value - 1) / 26) name.append((char) ('A' + (value - 1) % 26));
        return name.reverse().toString();
    }
}
