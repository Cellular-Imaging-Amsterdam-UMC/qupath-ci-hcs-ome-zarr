package qupath.ext.cihcs;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageChannel;
import qupath.lib.images.servers.ImageServerMetadata;

import java.awt.image.BufferedImage;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

final class HcsImageMetadata {
    private static final String XY_SOURCE = "HCS pixel calibration source";
    private static final String Z_SOURCE = "HCS Z calibration source";
    private static final String TIME_SOURCE = "HCS time calibration source";
    private static final String CORRECTION = "Plate correction";
    record Channel(ImageChannel info, boolean active, double low, double high, boolean usesFullRange) {
        boolean hasWindow() { return Double.isFinite(low) && Double.isFinite(high) && high > low; }
    }

    private final HcsPixels pyramid;
    private final String source;
    private final double objective;
    private final URI plate;
    private final HcsOmeXml.Image ome;
    private final List<Channel> channels;
    private final Map<String, String> details;
    private final int z;
    private final int t;

    HcsImageMetadata(HcsPlate plate, HcsPlate.Field field, HcsPixels pyramid, JsonObject attributes) {
        this.pyramid = pyramid;
        this.plate = plate.location();
        ome = plate.omeImages().get(field.path());
        var pico = plate.pico();
        var incucyte = plate.incucyte();
        var remote = pyramid instanceof HcsRemotePixels value ? value : null;
        source = remote != null ? "OMERO" : incucyte != null ? "Incucyte" : pico == null ? "OME-NGFF" : "ImageXpress Pico";
        objective = remote != null ? remote.server.getMetadata().getMagnification()
                : incucyte != null ? incucyte.magnification()
                : pico != null ? pico.acquisition().objective() : ome != null ? ome.magnification() : Double.NaN;
        if (pyramid instanceof IncucytePixels pixels) {
            channels = incucyte.channels().stream().map(code -> {
                var name = switch (code) { case "PH" -> "Phase contrast"; case "C1" -> "Green"; case "C2" -> "Red"; default -> code; };
                int color = switch (code) { case "C1" -> 0x00ff00; case "C2" -> 0xff0000; default -> 0xffffff; };
                return new Channel(ImageChannel.getInstance(name, color), !code.equals("PH") || incucyte.channels().size() == 1,
                        Double.NaN, Double.NaN, false);
            }).toList();
            var fields = new LinkedHashMap<String, String>();
            fields.put("Incucyte plate ID", incucyte.id());
            fields.put("Incucyte acquisition start", incucyte.times().getFirst().toString());
            var condition = incucyte.condition(field.well().id());
            if (condition != null) fields.put("Incucyte plate map condition", condition);
            var missing = pixels.missing();
            if (!missing.isEmpty()) fields.put("Incucyte missing planes", String.join(", ", missing));
            details = Map.copyOf(fields);
            z = 0;
            t = IntStream.range(0, pixels.size("t")).filter(pixels::available).findFirst().orElse(0);
            return;
        }
        if (remote != null) {
            channels = remote.server.getMetadata().getChannels().stream()
                    .map(channel -> new Channel(channel, true, Double.NaN, Double.NaN, false)).toList();
            details = Map.of("OMERO plate URI", plate.location().toASCIIString(), "OMERO image URI",
                    plate.remote().images().get(field.path()).toASCIIString());
            z = 0;
            t = 0;
            return;
        }
        if (pico != null) {
            channels = pico.channels();
            details = pico.details();
            z = 0;
            t = 0;
            return;
        }
        var omero = object(attributes.get("omero"));
        var records = omero.get("channels");
        var styles = new ArrayList<Channel>();
        for (int c = 0; c < pyramid.size("c"); c++) {
            var info = records != null && records.isJsonArray() && c < records.getAsJsonArray().size()
                    ? object(records.getAsJsonArray().get(c)) : new JsonObject();
            var xml = ome != null && c < ome.channels().size() ? ome.channels().get(c) : null;
            var name = xml != null && !xml.name().isBlank() ? xml.name() : HcsPlate.text(info, "label", "");
            if (name.isBlank()) name = "Channel " + (c + 1);
            String hex = HcsPlate.text(info, "color", "");
            int color = xml != null && xml.color() != null ? xml.color()
                    : hex.matches("#?[0-9a-fA-F]{6}") ? Integer.parseInt(hex.replace("#", ""), 16)
                    : ImageChannel.getDefaultChannelColor(c);
            var active = !"false".equalsIgnoreCase(HcsPlate.text(info, "active", "true"));
            var window = object(info.get("window"));
            var low = number(window.get("start"));
            var high = number(window.get("end"));
            styles.add(new Channel(ImageChannel.getInstance(name, color), active, low, high,
                    low == number(window.get("min")) && high == number(window.get("max"))));
        }
        channels = List.copyOf(styles);
        var render = object(omero.get("rdefs"));
        z = defaultPlane(render.get("defaultZ"), pyramid.size("z"));
        t = defaultPlane(render.get("defaultT"), pyramid.size("t"));

        var fields = new LinkedHashMap<String, String>();
        if (ome != null) fields.putAll(ome.details());
        var name = ome != null && !ome.name().isBlank() ? ome.name() : HcsPlate.text(omero, "name", "");
        if (name.isBlank()) name = HcsPlate.text(object(attributes.getAsJsonArray("multiscales").get(0)), "name", "");
        if (!name.isBlank()) fields.put("OME image name", name);
        var acquisition = field.acquisition();
        if (acquisition == null && plate.acquisitions().size() == 1) acquisition = plate.acquisitions().keySet().iterator().next();
        if (acquisition != null) {
            var entry = plate.acquisitions().get(acquisition);
            if (entry != null) {
                if (!entry.name().isBlank()) fields.put("HCS acquisition", entry.name());
                if (!entry.date().isBlank()) fields.put("HCS acquisition created", entry.date());
            }
        }
        if (sourceX() > 0) fields.put("OME-Zarr pixel width (µm)", Double.toString(sourceX()));
        if (sourceY() > 0) fields.put("OME-Zarr pixel height (µm)", Double.toString(sourceY()));
        if (ome != null && ome.x() > 0) fields.put("OME-XML pixel width (µm)", Double.toString(ome.x()));
        if (ome != null && ome.y() > 0) fields.put("OME-XML pixel height (µm)", Double.toString(ome.y()));
        details = Map.copyOf(fields);
    }

    List<Channel> channels() { return channels; }
    Map<String, String> details() {
        var fields = new LinkedHashMap<>(details);
        var axes = calibration();
        var x = axes.x();
        var y = axes.y();
        if (x.value() > 0 && y.value() > 0)
            fields.put(XY_SOURCE, x.source().equals(y.source()) ? x.source()
                    : "X: " + x.source() + ", Y: " + y.source());
        if (axes.slices() > 1 && axes.z().value() > 0) fields.put(Z_SOURCE, axes.z().source());
        if (axes.time().seconds().length > 0) fields.put(TIME_SOURCE, axes.time().source());
        return Map.copyOf(fields);
    }
    double sourceX() { return pyramid.physical("x", false); }
    double sourceY() { return pyramid.physical("y", false); }
    int z() { return z; }
    int t() { return t; }

    void calibrate(ImageServerMetadata.Builder metadata) {
        var axes = calibration();
        if (axes.hasXY()) metadata.pixelSizeMicrons(axes.x().value(), axes.y().value());
        if (axes.slices() > 1 && axes.z().value() > 0) metadata.zSpacingMicrons(axes.z().value());
        if (axes.time().seconds().length > 0) metadata.timepoints(TimeUnit.SECONDS, axes.time().seconds());
        if (objective > 0) metadata.magnification(objective);
    }

    void applyDetails(ImageData<BufferedImage> data) {
        details().forEach(data::setProperty);
    }

    void updateCalibration(ImageData<BufferedImage> data) {
        var axes = calibration();
        var current = data.getServer().getPixelCalibration();
        var builder = new ImageServerMetadata.Builder(data.getServerMetadata());
        if (axes.hasXY() || wasCorrection(data, XY_SOURCE))
            builder.pixelSizeMicrons(axes.hasXY() ? axes.x().value() : Double.NaN, axes.hasXY() ? axes.y().value() : Double.NaN);
        if (axes.slices() > 1 && (isPriority(axes.z().source()) || !current.hasZSpacingMicrons() || wasCorrection(data, Z_SOURCE)))
            builder.zSpacingMicrons(axes.z().value());
        if (axes.frames() > 1 && (isPriority(axes.time().source()) || current.nTimepoints() != axes.frames() || wasCorrection(data, TIME_SOURCE))) {
            var effective = axes.time().seconds();
            // Preserve the time unit when its recorded coordinates already match.
            if (!Arrays.equals(effective, seconds(current))) builder.timepoints(TimeUnit.SECONDS, effective);
        }
        var updated = builder.build();
        if (!updated.getPixelCalibration().equals(current)) data.updateServerMetadata(updated);
        if (!axes.hasXY()) data.removeProperty(XY_SOURCE);
        if (axes.slices() <= 1 || !(axes.z().value() > 0)) data.removeProperty(Z_SOURCE);
        if (axes.time().seconds().length == 0) data.removeProperty(TIME_SOURCE);
        applyDetails(data);
    }

    boolean hasOmeCalibration() {
        return ome != null && (ome.x() > 0 || ome.y() > 0 || ome.z() > 0 || ome.interval() > 0 || !ome.seconds().isEmpty());
    }

    Calibration calibration() {
        var corrections = HcsPlateCalibration.corrections(plate);
        var correction = corrections.xy();
        var x = axis("x", correction == null ? Double.NaN : correction.width(), ome == null ? Double.NaN : ome.x());
        var y = axis("y", correction == null ? Double.NaN : correction.height(), ome == null ? Double.NaN : ome.y());
        var spacing = axis("z", corrections.z() == null ? Double.NaN : corrections.z(), ome == null ? Double.NaN : ome.z());
        return new Calibration(x, y, spacing, timeline(corrections.seconds()), pyramid.size("z"), pyramid.size("t"));
    }

    record Calibration(Axis x, Axis y, Axis z, Timeline time, int slices, int frames) {
        boolean hasXY() { return x.value() > 0 && y.value() > 0; }
    }

    record Axis(double value, String source) {}

    record Timeline(double[] seconds, String source) {
        double interval() {
            if (seconds.length < 2) return Double.NaN;
            double interval = seconds[1] - seconds[0];
            for (int i = 2; i < seconds.length; i++)
                if (Math.abs(seconds[i] - seconds[i - 1] - interval) > Math.max(1e-9, interval * 1e-6)) return Double.NaN;
            return interval;
        }
    }

    private Axis axis(String name, double correction, double xml) {
        if (xml > 0) return new Axis(xml, "OME-XML");
        if (correction > 0) return new Axis(correction, CORRECTION);
        return new Axis(pyramid.physical(name, false), source);
    }

    private Timeline timeline(Double correction) {
        int frames = pyramid.size("t");
        if (frames < 2) return new Timeline(new double[0], source);
        if (ome != null && ome.seconds().size() == frames)
            return new Timeline(ome.seconds().stream().mapToDouble(Double::doubleValue).toArray(), "OME-XML");
        if (ome != null && ome.interval() > 0) return regular(frames, ome.interval(), "OME-XML");
        if (correction != null) return regular(frames, correction, CORRECTION);
        if (pyramid instanceof IncucytePixels pixels) return new Timeline(pixels.seconds(), source);
        if (pyramid instanceof HcsRemotePixels remote) {
            var raw = seconds(remote.server.getPixelCalibration());
            return new Timeline(raw.length == frames ? raw : new double[0], source);
        }
        var interval = pyramid.physical("t", true);
        return interval > 0 ? regular(frames, interval, source) : new Timeline(new double[0], source);
    }

    private static Timeline regular(int frames, double interval, String source) {
        return new Timeline(IntStream.range(0, frames).mapToDouble(i -> i * interval).toArray(), source);
    }

    private static double[] seconds(qupath.lib.images.servers.PixelCalibration calibration) {
        var times = new double[calibration.nTimepoints()];
        for (int i = 0; i < times.length; i++) {
            times[i] = calibration.getTimepoint(i) * calibration.getTimeUnit().toNanos(1) / 1e9;
            if (!Double.isFinite(times[i]) || i > 0 && times[i] <= times[i - 1]) return new double[0];
        }
        return times;
    }

    private static boolean wasCorrection(ImageData<?> data, String key) {
        return data.getProperty(key) instanceof String source && source.contains(CORRECTION);
    }

    private static boolean isPriority(String source) { return CORRECTION.equals(source) || "OME-XML".equals(source); }

    private static JsonObject object(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
    }

    private static int defaultPlane(JsonElement element, int size) {
        double plane = number(element);
        return plane >= 0 && plane < size && plane == (int) plane ? (int) plane : 0;
    }

    private static double number(JsonElement element) {
        if (element == null || !element.isJsonPrimitive()) return Double.NaN;
        try {
            var value = element.getAsDouble();
            return Double.isFinite(value) ? value : Double.NaN;
        } catch (NumberFormatException ignored) { return Double.NaN; }
    }
}
