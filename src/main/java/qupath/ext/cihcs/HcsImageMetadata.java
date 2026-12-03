package qupath.ext.cihcs;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageChannel;
import qupath.lib.images.servers.ImageServerMetadata;

import java.awt.image.BufferedImage;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

final class HcsImageMetadata {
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
        var correction = HcsPlateCalibration.preferred(plate);
        var x = axis("x", correction == null ? Double.NaN : correction.width(), ome == null ? Double.NaN : ome.x());
        var y = axis("y", correction == null ? Double.NaN : correction.height(), ome == null ? Double.NaN : ome.y());
        if (x.value() > 0 && y.value() > 0)
            fields.put("HCS pixel calibration source", x.source().equals(y.source()) ? x.source()
                    : "X: " + x.source() + ", Y: " + y.source());
        return Map.copyOf(fields);
    }
    double sourceX() { return pyramid.physical("x", false); }
    double sourceY() { return pyramid.physical("y", false); }
    int z() { return z; }
    int t() { return t; }

    void calibrate(ImageServerMetadata.Builder metadata) {
        var xy = pixelSize();
        if (xy != null) metadata.pixelSizeMicrons(xy.width(), xy.height());
        var zSpacing = finite(ome == null ? Double.NaN : ome.z(), pyramid.physical("z", false));
        if (pyramid.size("z") > 1 && zSpacing > 0) metadata.zSpacingMicrons(zSpacing);
        var interval = finite(ome == null ? Double.NaN : ome.interval(), pyramid.physical("t", true));
        if (pyramid instanceof IncucytePixels pixels && pixels.size("t") > 1)
            metadata.timepoints(TimeUnit.SECONDS, pixels.seconds());
        else if (pyramid instanceof HcsRemotePixels remote && pyramid.size("t") > 1
                && remote.server.getPixelCalibration().nTimepoints() == pyramid.size("t")) {
            var calibration = remote.server.getPixelCalibration();
            metadata.timepoints(calibration.getTimeUnit(), IntStream.range(0, pyramid.size("t")).mapToDouble(calibration::getTimepoint).toArray());
        } else if (pyramid.size("t") > 1 && interval > 0)
            metadata.timepoints(TimeUnit.SECONDS, IntStream.range(0, pyramid.size("t")).mapToDouble(i -> i * interval).toArray());
        if (objective > 0) metadata.magnification(objective);
    }

    void applyDetails(ImageData<BufferedImage> data) {
        details().forEach(data::setProperty);
    }

    void updatePixelSize(ImageData<BufferedImage> data) {
        var xy = pixelSize();
        if (xy != null) {
            var calibration = data.getServer().getPixelCalibration();
            if (calibration.getPixelWidthMicrons() != xy.width() || calibration.getPixelHeightMicrons() != xy.height())
                data.updateServerMetadata(new ImageServerMetadata.Builder(data.getServerMetadata())
                        .pixelSizeMicrons(xy.width(), xy.height()).build());
        }
        applyDetails(data);
    }

    private HcsPlateCalibration.PixelSize pixelSize() {
        var correction = HcsPlateCalibration.preferred(plate);
        var x = axis("x", correction == null ? Double.NaN : correction.width(), ome == null ? Double.NaN : ome.x());
        var y = axis("y", correction == null ? Double.NaN : correction.height(), ome == null ? Double.NaN : ome.y());
        return x.value() > 0 && y.value() > 0 ? new HcsPlateCalibration.PixelSize(x.value(), y.value()) : null;
    }

    private record Axis(double value, String source) {}

    private Axis axis(String name, double correction, double xml) {
        if (xml > 0) return new Axis(xml, "OME-XML");
        if (correction > 0) return new Axis(correction, "Plate correction");
        return new Axis(pyramid.physical(name, false), source);
    }

    private static double finite(double preferred, double fallback) { return preferred > 0 ? preferred : fallback; }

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
