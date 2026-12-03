package qupath.ext.cihcs;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

final class HcsThumbnail {
    static final int REQUEST_WINDOW = 6;
    record Preview(BufferedImage image, String error) {}

    static List<CompletableFuture<BufferedImage>> request(HcsPlate plate, List<HcsPlate.Field> fields) {
        var source = plate.remote();
        var requests = new ArrayList<CompletableFuture<BufferedImage>>(fields.size());
        for (var field : fields) requests.add(source.provider().thumbnail(source.images().get(field.path())));
        return requests;
    }

    static Preview preview(CompletableFuture<BufferedImage> remote, HcsPlate plate, HcsPlate.Field field) {
        return preview(remote, plate, field, -1);
    }

    static Preview preview(CompletableFuture<BufferedImage> remote, HcsPlate plate, HcsPlate.Field field, int time) {
        try {
            if (remote != null) {
                var image = remote.get();
                if (image != null) return new Preview(autoContrast(image), null);
            }
            try (var server = new HcsImageServer(plate, field)) {
                if (time < 0) return new Preview(render(server), null);
                if (!server.frameAvailable(time)) return new Preview(null, "No acquired image at T" + (time + 1));
                var sample = HcsContrast.sample(server, time);
                return new Preview(render(sample.pixels(), server.hcsMetadata().channels(), sample.ranges(), 96), null);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (CancellationException error) {
            throw error;
        } catch (ExecutionException error) {
            return new Preview(null, HcsIntegrity.message(error.getCause()));
        } catch (IOException | RuntimeException error) {
            return new Preview(null, HcsIntegrity.message(error));
        }
    }
    static BufferedImage render(HcsImageServer server) throws IOException {
        var metadata = server.hcsMetadata();
        var sample = server.contrastSample();
        return render(sample.pixels(), metadata.channels(), sample.ranges(), 96);
    }

    /** Stretch rendered previews with one RGB scale to keep the OMERO color balance. */
    static BufferedImage autoContrast(BufferedImage image) {
        int width = image.getWidth(), height = image.getHeight();
        var rgb = image.getRGB(0, 0, width, height, null, 0, width);
        var histogram = new int[256];
        for (int color : rgb) histogram[peak(color)]++;
        int dark = percentile(histogram, rgb.length / 100);
        int bright = percentile(histogram, rgb.length * 98 / 100);
        if (bright - dark < 3 || bright >= 220) return image;
        // The gain cap avoids amplifying compression artifacts in nearly black thumbnails.
        double gain = Math.min(20.0, 235.0 / (bright - dark));
        for (int i = 0; i < rgb.length; i++) {
            int color = rgb[i];
            int value = peak(color);
            double ratio = value == 0 ? 0 : Math.clamp((value - dark) * gain / value, 0, 255.0 / value);
            int adjusted = 0;
            for (int shift = 0; shift <= 16; shift += 8)
                adjusted |= (int) Math.round(((color >> shift) & 255) * ratio) << shift;
            rgb[i] = adjusted;
        }
        var result = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        result.setRGB(0, 0, width, height, rgb, 0, width);
        return result;
    }

    private static int peak(int color) {
        return Math.max(color & 255, Math.max((color >> 8) & 255, (color >> 16) & 255));
    }

    private static int percentile(int[] histogram, int rank) {
        for (int i = 0; i < histogram.length; i++) if ((rank -= histogram[i]) < 0) return i;
        return 255;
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
