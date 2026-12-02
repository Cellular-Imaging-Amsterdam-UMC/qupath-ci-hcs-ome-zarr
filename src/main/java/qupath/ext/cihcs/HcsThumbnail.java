package qupath.ext.cihcs;

import java.awt.image.BufferedImage;
import java.io.IOException;

final class HcsThumbnail {
    static BufferedImage render(HcsImageServer server) throws IOException {
        var metadata = server.hcsMetadata();
        var sample = server.contrastSample();
        var raw = sample.pixels();
        int width = raw.getWidth(), height = raw.getHeight();
        double resize = Math.min(1, 96.0 / Math.max(width, height));
        int targetW = Math.max(1, (int) Math.round(width * resize));
        int targetH = Math.max(1, (int) Math.round(height * resize));
        var rgb = new int[targetW * targetH];
        var anyActive = metadata.channels().stream().anyMatch(HcsImageMetadata.Channel::active);
        for (int band = 0; band < raw.getNumBands(); band++) {
            var channel = metadata.channels().get(band);
            if (!channel.active() && anyActive) continue;
            var range = sample.ranges().get(band);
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
