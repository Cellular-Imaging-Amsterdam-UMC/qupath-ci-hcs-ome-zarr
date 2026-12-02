package qupath.ext.cihcs;

import qupath.lib.images.servers.PixelType;

import java.io.IOException;
import java.util.List;

interface HcsPixels extends AutoCloseable {
    record Resolution(int width, int height, double downsample) {}

    List<Resolution> resolutions();
    PixelType pixelType();
    int size(String axis);
    double physical(String axis, boolean time);
    Object read(int level, int t, int c, int z, int y, int x, int height, int width) throws IOException;
    @Override default void close() throws IOException {}
}
