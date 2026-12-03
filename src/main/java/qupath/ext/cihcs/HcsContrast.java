package qupath.ext.cihcs;

import qupath.lib.display.DirectServerChannelInfo;
import qupath.lib.display.ImageDisplay;
import qupath.lib.gui.viewer.QuPathViewer;

import java.awt.image.Raster;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class HcsContrast {
    record Range(double low, double high) {}
    record Sample(Raster pixels, List<Range> ranges) {}

    static Sample sample(HcsImageServer server) throws IOException {
        return sample(server, server.hcsMetadata().t());
    }

    static Sample sample(HcsImageServer server, int time) throws IOException {
        var resolutions = server.pixels().resolutions();
        var metadata = server.hcsMetadata();
        int index = resolutions.size() - 1;
        while (index > 0 && Math.max(resolutions.get(index).width(), resolutions.get(index).height()) < 128) index--;
        var level = resolutions.get(index);
        int width = Math.min(level.width(), 1024), height = Math.min(level.height(), 1024);
        var raster = server.region(index, time, metadata.z(), 0, 0, width, height).getRaster();
        return new Sample(raster, ranges(raster, metadata.channels(), 16384));
    }

    static List<Range> ranges(Raster raster, List<HcsImageMetadata.Channel> channels, int maxSamples) {
        int width = raster.getWidth(), height = raster.getHeight();
        var ranges = new ArrayList<Range>();
        int stride = Math.max(1, (int) Math.ceil(Math.sqrt((double) width * height / maxSamples)));
        for (int band = 0; band < raster.getNumBands(); band++) {
            var channel = channels.get(band);
            if (channel.hasWindow() && !channel.usesFullRange()) {
                ranges.add(new Range(channel.low(), channel.high()));
                continue;
            }

            var values = new double[((width + stride - 1) / stride) * ((height + stride - 1) / stride)];
            int count = 0;
            for (int y = stride / 2; y < height; y += stride) for (int x = stride / 2; x < width; x += stride) {
                var value = raster.getSampleDouble(x, y, band);
                if (Double.isFinite(value)) values[count++] = value;
            }
            Arrays.sort(values, 0, count);
            var low = count == 0 ? 0 : values[(int) Math.floor((count - 1) * 0.005)];
            var high = count == 0 ? 1 : values[(int) Math.ceil((count - 1) * 0.998)];
            boolean adapt = !channel.hasWindow() || high > low && high - low < (channel.high() - channel.low()) * 0.45;
            ranges.add(adapt ? new Range(low, high > low ? high : low + 1)
                    : new Range(channel.low(), channel.high()));
        }
        return List.copyOf(ranges);
    }

    static void apply(QuPathViewer viewer, HcsImageServer server, boolean restoreSaved) throws IOException {
        var data = viewer.getImageData();
        if (data == null || data.isBrightfield()) return;
        var display = viewer.getImageDisplay();
        boolean saved = restoreSaved && data.getProperty(ImageDisplay.class.getName()) instanceof String;
        if (saved) display.updateFromDisplay(ImageDisplay.create(data));
        var channels = server.hcsMetadata().channels();
        var ranges = server.contrastSample().ranges();
        var hasActive = channels.stream().anyMatch(HcsImageMetadata.Channel::active);
        if (!saved) display.setUseGrayscaleLuts(false);
        for (var option : List.copyOf(display.availableChannels())) {
            if (!(option instanceof DirectServerChannelInfo direct)) continue;
            int index = direct.getChannel();
            if (index < 0 || index >= channels.size()) continue;
            var channel = channels.get(index);
            var range = ranges.get(index);
            boolean legacy = channel.usesFullRange()
                    && option.getMinDisplay() == (float) channel.low() && option.getMaxDisplay() == (float) channel.high();
            if (!saved || legacy)
                display.setMinMaxDisplay(option, (float) range.low(), (float) range.high());
            if (!saved && hasActive) display.setChannelSelected(option, channel.active());
        }
        display.saveChannelColorProperties();
        viewer.repaint();
    }

    private HcsContrast() {}
}
