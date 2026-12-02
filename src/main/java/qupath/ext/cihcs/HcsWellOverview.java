package qupath.ext.cihcs;

import qupath.lib.awt.common.BufferedImageTools;
import qupath.lib.regions.RegionRequest;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CancellationException;

final class HcsWellOverview {
    record Preview(BufferedImage image, int fields) {}
    private static final int WELL_PREVIEW_SIZE = 96;

    static boolean showAllByDefault(HcsPlate plate) {
        return plate.pico() != null
                || plate.fieldsPerWell() > 0 && (long) plate.fieldsPerWell() * plate.wells().size() <= 160;
    }

    static Preview render(HcsPlate plate, HcsPlate.Well well, boolean all) throws IOException {
        var fields = plate.fields(well);
        int count = all ? fields.size() : Math.min(1, fields.size());
        if (count == 0) return new Preview(null, 0);
        int columns = all && plate.pico() != null ? plate.pico().acquisition().sitesX() : (int) Math.ceil(Math.sqrt(count));
        int rows = Math.ceilDiv(count, columns);
        int size = Math.max(WELL_PREVIEW_SIZE, Math.max(columns, rows));
        int tile = Math.max(1, size / Math.max(columns, rows));
        var montage = new BufferedImage(columns * tile, rows * tile, BufferedImage.TYPE_INT_RGB);
        var graphics = montage.createGraphics();
        try {
            if (plate.pico() == null) {
                for (int i = 0; i < count; i++) {
                    checkInterrupted();
                    try (var field = new HcsImageServer(plate, fields.get(i))) {
                        var image = zarrField(field, tile);
                        draw(graphics, image, i, columns, tile);
                    }
                }
            } else {
                drawPico(plate.pico(), fields, count, graphics, columns, tile);
            }
        } finally {
            graphics.dispose();
        }
        return new Preview(montage, fields.size());
    }

    private static BufferedImage zarrField(HcsImageServer field, int target) throws IOException {
        var meta = field.hcsMetadata();
        var levels = field.pixels().resolutions();
        int index = suitableLevel(levels, target);
        var level = levels.get(index);
        var image = Math.max(level.width(), level.height()) <= 1024
                ? field.region(index, meta.t(), meta.z(), 0, 0, level.width(), level.height())
                : field.readRegion(RegionRequest.createInstance(field.getPath(),
                        Math.max(field.getWidth(), field.getHeight()) / 1024.0, 0, 0,
                        field.getWidth(), field.getHeight(), meta.z(), meta.t()));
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
        int x = field % columns * tile + (tile - image.getWidth()) / 2;
        int y = field / columns * tile + (tile - image.getHeight()) / 2;
        graphics.drawImage(image, x, y, null);
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private HcsWellOverview() {}
}
