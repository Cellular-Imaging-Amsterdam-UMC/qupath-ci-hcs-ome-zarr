package qupath.ext.cihcs;

import qupath.lib.awt.common.BufferedImageTools;
import qupath.lib.regions.RegionRequest;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CancellationException;

final class HcsWellOverview {
    record Preview(BufferedImage image, int fields, int missing) {}
    private static final int WELL_PREVIEW_SIZE = 96;

    static boolean showAllByDefault(HcsPlate plate) {
        return plate.pico() != null
                || plate.fieldsPerWell() > 0 && (long) plate.fieldsPerWell() * plate.wells().size() <= 160;
    }

    static Preview render(HcsPlate plate, HcsPlate.Well well, boolean all) throws IOException {
        return render(plate, well, all, -1);
    }

    static Preview render(HcsPlate plate, HcsPlate.Well well, boolean all, int time) throws IOException {
        var fields = plate.fields(well);
        if (!all && plate.incucyte() != null && time >= 0) {
            var sample = fields.stream().filter(field -> plate.incucyte().available(field, time)).findFirst();
            if (sample.isEmpty()) return new Preview(null, fields.size(), fields.isEmpty() ? 0 : 1);
            var field = sample.get();
            try (var server = new HcsImageServer(plate, field)) {
                return new Preview(pyramidField(server, WELL_PREVIEW_SIZE, time), fields.size(), 0);
            }
        }
        int count = all ? fields.size() : Math.min(1, fields.size());
        if (count == 0) return new Preview(null, 0, 0);
        int columns = all && plate.pico() != null ? plate.pico().acquisition().sitesX() : (int) Math.ceil(Math.sqrt(count));
        int rows = Math.ceilDiv(count, columns);
        int size = Math.max(WELL_PREVIEW_SIZE, Math.max(columns, rows));
        int tile = Math.max(1, size / Math.max(columns, rows));
        var montage = new BufferedImage(columns * tile, rows * tile, BufferedImage.TYPE_INT_RGB);
        var graphics = montage.createGraphics();
        int missing = 0;
        try {
            if (plate.remote() != null) {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                String error = null;
                for (int start = 0; start < count; start += HcsThumbnail.REQUEST_WINDOW) {
                    checkInterrupted();
                    var batch = fields.subList(start, Math.min(start + HcsThumbnail.REQUEST_WINDOW, count));
                    var pending = HcsThumbnail.request(plate, batch);
                    for (int i = 0; i < batch.size(); i++) {
                        var preview = HcsThumbnail.preview(pending.get(i), plate, batch.get(i));
                        if (preview.image() == null) {
                            missing++;
                            error = preview.error();
                        } else draw(graphics, preview.image(), start + i, columns, tile);
                    }
                }
                if (missing == count) throw new IOException(error == null ? "No OMERO thumbnails available." : error);
            } else if (plate.pico() == null) {
                for (int i = 0; i < count; i++) {
                    checkInterrupted();
                    try (var field = new HcsImageServer(plate, fields.get(i))) {
                        if (time >= 0 && !field.frameAvailable(time)) { missing++; continue; }
                        var image = pyramidField(field, tile, time);
                        draw(graphics, image, i, columns, tile);
                    } catch (IOException error) {
                        if (plate.incucyte() == null) throw error;
                        missing++;
                    }
                }
            } else {
                drawPico(plate.pico(), fields, count, graphics, columns, tile);
            }
        } finally {
            graphics.dispose();
        }
        return new Preview(missing == count ? null : montage, fields.size(), missing);
    }

    private static BufferedImage pyramidField(HcsImageServer field, int target, int time) throws IOException {
        var meta = field.hcsMetadata();
        var levels = field.pixels().resolutions();
        int index = suitableLevel(levels, target);
        var level = levels.get(index);
        int frame = time < 0 ? meta.t() : time;
        var image = Math.max(level.width(), level.height()) <= 1024
                ? field.region(index, frame, meta.z(), 0, 0, level.width(), level.height())
                : field.readRegion(RegionRequest.createInstance(field.getPath(),
                        Math.max(field.getWidth(), field.getHeight()) / 1024.0, 0, 0,
                        field.getWidth(), field.getHeight(), meta.z(), frame));
        return colored(image, meta.channels(), target);
    }

    private static void drawPico(PicoPlate plate, List<HcsPlate.Field> fields, int count,
                                 Graphics2D graphics, int columns, int tile) throws IOException {
        // All these fields share the native per-well tile index and pixel files.
        try (var pixels = new PicoPixels(plate, fields.getFirst())) {
            var channels = plate.channels();
            var descriptors = channels.stream().map(HcsImageMetadata.Channel::info).toList();
            var levels = pixels.resolutions();
            int index = suitableLevel(levels, tile);
            var level = levels.get(index);
            var image = BufferedImageTools.createImage(level.width(), level.height(), pixels.pixelType(), descriptors);
            var raster = image.getRaster();
            for (int i = 0; i < count; i++) {
                checkInterrupted();
                int field = Integer.parseInt(fields.get(i).id());
                for (int c = 0; c < channels.size(); c++)
                    raster.setSamples(0, 0, level.width(), level.height(), c,
                            pixels.readField(field, index, 0, c, 0, 0, 0, level.height(), level.width()));
                draw(graphics, colored(image, channels, tile), i, columns, tile);
            }
        }
    }

    private static int suitableLevel(List<HcsPixels.Resolution> levels, int target) {
        int index = levels.size() - 1;
        while (index > 0 && Math.max(levels.get(index).width(), levels.get(index).height()) < target) index--;
        return index;
    }

    private static BufferedImage colored(BufferedImage input, List<HcsImageMetadata.Channel> channels, int size) {
        var raster = input.getRaster();
        var ranges = HcsContrast.ranges(raster, channels, 2048);
        return HcsThumbnail.render(raster, channels, ranges, Math.max(1, size - 1));
    }

    private static void draw(Graphics2D graphics, BufferedImage image, int field, int columns, int tile) {
        double scale = Math.min(1, (double) tile / Math.max(image.getWidth(), image.getHeight()));
        int width = Math.max(1, (int) Math.round(scale * image.getWidth()));
        int height = Math.max(1, (int) Math.round(scale * image.getHeight()));
        int x = field % columns * tile + (tile - width) / 2;
        int y = field / columns * tile + (tile - height) / 2;
        graphics.drawImage(image, x, y, width, height, null);
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private HcsWellOverview() {}
}
