package qupath.ext.cihcs;

import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.PixelType;
import qupath.lib.regions.RegionRequest;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class HcsRemotePixels implements HcsPixels {
    final ImageServer<BufferedImage> server;
    private final List<Resolution> resolutions;

    HcsRemotePixels(ImageServer<BufferedImage> server) {
        this.server = server;
        resolutions = server.getMetadata().getLevels().stream()
                .map(level -> new Resolution(level.getWidth(), level.getHeight(), level.getDownsample())).toList();
    }

    @Override public List<Resolution> resolutions() { return resolutions; }
    @Override public PixelType pixelType() { return server.getPixelType(); }
    @Override public int size(String axis) {
        return switch (axis) {
            case "x" -> server.getWidth();
            case "y" -> server.getHeight();
            case "z" -> server.nZSlices();
            case "t" -> server.nTimepoints();
            case "c" -> server.nChannels();
            default -> 1;
        };
    }

    @Override public double physical(String axis, boolean time) {
        var cal = server.getPixelCalibration();
        if (time) return "t".equals(axis) && cal.nTimepoints() > 1
                ? (cal.getTimepoint(1) - cal.getTimepoint(0)) * cal.getTimeUnit().toNanos(1) / TimeUnit.SECONDS.toNanos(1) : Double.NaN;
        return switch (axis) {
            case "x" -> cal.getPixelWidthMicrons();
            case "y" -> cal.getPixelHeightMicrons();
            case "z" -> cal.getZSpacingMicrons();
            default -> Double.NaN;
        };
    }

    BufferedImage region(int level, int t, int z, int y, int x, int height, int width) throws IOException {
        double scale = resolutions.get(level).downsample();
        int left = (int) Math.round(x * scale), top = (int) Math.round(y * scale);
        int right = Math.min(server.getWidth(), (int) Math.round((x + width) * scale));
        int bottom = Math.min(server.getHeight(), (int) Math.round((y + height) * scale));
        return server.readRegion(RegionRequest.createInstance(server.getPath(), scale, left, top, right - left, bottom - top, z, t));
    }

    void validate(java.util.function.BooleanSupplier cancelled) throws IOException {
        for (int level = 0; level < resolutions.size(); level++) {
            var size = resolutions.get(level);
            for (int t = 0; t < server.nTimepoints(); t++) for (int z = 0; z < server.nZSlices(); z++) {
                for (int y = 0; y < size.height(); y += 512) for (int x = 0; x < size.width(); x += 512) {
                    HcsIntegrity.check(cancelled);
                    var image = region(level, t, z, y, x, Math.min(512, size.height() - y), Math.min(512, size.width() - x));
                    if (image == null || image.getRaster().getNumBands() != server.nChannels())
                        throw new IOException("Unreadable OMERO data at level " + level + ", Z " + z + ", T " + t);
                }
            }
        }
    }

    @Override public Object read(int level, int t, int c, int z, int y, int x, int height, int width) throws IOException {
        throw new IOException("Read OMERO fields as multichannel regions.");
    }

    @Override public void close() throws IOException {
        try { server.close(); }
        catch (Exception error) { throw new IOException("Could not close the OMERO field reader.", error); }
    }
}
