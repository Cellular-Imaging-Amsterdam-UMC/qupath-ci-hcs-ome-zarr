package qupath.ext.cihcs;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.Arrays;

final class HcsThumbnail {
    static BufferedImage render(HcsImageServer server) throws IOException {
        var pyramid = server.pyramid();
        var level = pyramid.levels().getLast();
        var metadata = server.hcsMetadata();
        int width = Math.min(level.width(), 1024), height = Math.min(level.height(), 1024);
        var raw = server.region(pyramid.levels().size() - 1, metadata.t(), metadata.z(), 0, 0, width, height).getRaster();
        double resize = Math.min(1, 96.0 / Math.max(width, height));
        int targetW = Math.max(1, (int) Math.round(width * resize));
        int targetH = Math.max(1, (int) Math.round(height * resize));
        var values = new double[targetW * targetH];
        var rgb = new int[values.length];
        var anyActive = metadata.channels().stream().anyMatch(HcsImageMetadata.Channel::active);
        for (int band = 0; band < raw.getNumBands(); band++) {
            var channel = metadata.channels().get(band);
            if (!channel.active() && anyActive) continue;
            for (int y = 0; y < targetH; y++) for (int x = 0; x < targetW; x++)
                values[y * targetW + x] = raw.getSampleDouble(x * width / targetW, y * height / targetH, band);
            double low = channel.low(), high = channel.high();
            if (!channel.hasWindow()) {
                var sorted = Arrays.stream(values).filter(Double::isFinite).sorted().toArray();
                if (sorted.length == 0) continue;
                low = sorted[sorted.length / 20];
                high = sorted[sorted.length * 99 / 100];
                if (high <= low) high = Math.nextUp(low);
            }
            int color = channel.info().getColor();
            for (int i = 0; i < values.length; i++) {
                var weight = Double.isFinite(values[i]) ? Math.clamp((values[i] - low) / (high - low), 0, 1) : 0;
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
