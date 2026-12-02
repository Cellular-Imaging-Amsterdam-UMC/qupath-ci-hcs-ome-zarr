package qupath.ext.cihcs;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.util.List;
import java.io.IOException;

final class HcsThumbnail {
    static BufferedImage render(HcsImageServer server) throws IOException {
        var metadata = server.hcsMetadata();
        var sample = server.contrastSample();
        return render(sample.pixels(), metadata.channels(), sample.ranges(), 96);
    }

    static BufferedImage render(Raster raw, List<HcsImageMetadata.Channel> channels,
                                List<HcsContrast.Range> ranges, int maxSize) {
        int width = raw.getWidth(), height = raw.getHeight();
        double resize = Math.min(1, (double) maxSize / Math.max(width, height));
        int targetW = Math.max(1, (int) Math.round(width * resize));
        int targetH = Math.max(1, (int) Math.round(height * resize));
        var rgb = new int[targetW * targetH];
        var anyActive = channels.stream().anyMatch(HcsImageMetadata.Channel::active);
        for (int band = 0; band < raw.getNumBands(); band++) {
            var channel = channels.get(band);
            if (!channel.active() && anyActive) continue;
            var range = ranges.get(band);
            int color = channel.info().getColor();
            for (int y = 0; y < targetH; y++) for (int x = 0; x < targetW; x++) {
                int i = y * targetW + x;
                var value = raw.getSampleDouble(x * width / targetW, y * height / targetH, band);
                var weight = Double.isFinite(value)
                        ? Math.clamp((value - range.low()) / (range.high() - range.low()), 0, 1) : 0;
                rgb[i] = add(rgb[i], color, weight);
            }
        }
        var thumbnail = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
        thumbnail.setRGB(0, 0, targetW, targetH, rgb, 0, targetW);
        return thumbnail;
    }

    private static int add(int old, int color, double weight) {
        int result = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            int value = ((old >> shift) & 255) + (int) Math.round(((color >> shift) & 255) * weight);
            result |= Math.min(255, value) << shift;
        }
        return result;
    }

    private HcsThumbnail() {}
}
