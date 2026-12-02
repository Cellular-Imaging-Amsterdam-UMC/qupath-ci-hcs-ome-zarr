package qupath.ext.cihcs;

import com.google.gson.JsonObject;
import qupath.lib.awt.common.BufferedImageTools;
import qupath.lib.images.servers.AbstractTileableImageServer;
import qupath.lib.images.servers.ImageChannel;
import qupath.lib.images.servers.ImageServerBuilder.ServerBuilder;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.PixelType;
import qupath.lib.images.servers.TileRequest;

import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

final class HcsImageServer extends AbstractTileableImageServer {
    private final HcsPlate plate;
    private final HcsPlate.Field field;
    private final Path group;
    private final HcsPyramid pyramid;
    private final ImageServerMetadata metadata;

    HcsImageServer(HcsPlate plate, HcsPlate.Field field) throws IOException {
        this.plate = plate;
        this.field = field;
        group = HcsPlate.group(plate.root(), field.path());
        pyramid = new HcsPyramid(group);
        var base = pyramid.levels().getFirst();
        var type = switch (base.array().getDataType().name()) {
            case "u1" -> PixelType.UINT8;
            case "u2" -> PixelType.UINT16;
            case "i2" -> PixelType.INT16;
            case "i4" -> PixelType.INT32;
            case "f4" -> PixelType.FLOAT32;
            case "f8" -> PixelType.FLOAT64;
            default -> throw new IOException("Unsupported raw image type: " + base.array().getDataType());
        };
        var levels = new ImageServerMetadata.ImageResolutionLevel.Builder(base.width(), base.height());
        for (var level : pyramid.levels()) levels.addLevel(level.downsample(), level.width(), level.height());
        var builder = new ImageServerMetadata.Builder().width(base.width()).height(base.height())
                .name(field.label(plate)).pixelType(type).sizeZ(pyramid.size("z")).sizeT(pyramid.size("t"))
                .channels(channels()).levels(levels.build()).preferredTileSize(512, 512).rgb(false);
        pyramid.calibrate(builder);
        metadata = builder.build();
    }

    HcsPlate plate() { return plate; }
    HcsPlate.Field field() { return field; }
    Path group() { return group; }
    HcsPyramid pyramid() { return pyramid; }

    @Override public ImageServerMetadata getOriginalMetadata() { return metadata; }
    @Override public String getServerType() { return "CI HCS OME-Zarr"; }
    @Override public Collection<URI> getURIs() { return List.of(plate.root().toUri()); }
    @Override protected String createID() { return HcsServerBuilder.previewUri(plate, field).toASCIIString(); }
    @Override protected ServerBuilder<BufferedImage> createServerBuilder() { return HcsServerBuilder.builder(plate, field); }

    @Override
    protected BufferedImage readTile(TileRequest tile) throws IOException {
        return region(tile.getLevel(), tile.getT(), tile.getZ(), tile.getTileX(), tile.getTileY(),
                tile.getTileWidth(), tile.getTileHeight());
    }

    BufferedImage region(int level, int t, int z, int x, int y, int w, int h) throws IOException {
        var image = BufferedImageTools.createImage(w, h, getPixelType(), metadata.getChannels());
        for (int c = 0; c < nChannels(); c++)
            samples(image.getRaster(), c, pyramid.read(level, t, c, z, y, x, h, w));
        return image;
    }

    private void samples(WritableRaster raster, int band, Object values) throws IOException {
        var w = raster.getWidth();
        var h = raster.getHeight();
        switch (values) {
            case byte[] a -> {
                var integers = new int[a.length];
                for (int i = 0; i < a.length; i++) integers[i] = a[i] & 0xff;
                raster.setSamples(0, 0, w, h, band, integers);
            }
            case short[] a -> {
                var integers = new int[a.length];
                boolean unsigned = getPixelType() == PixelType.UINT16;
                for (int i = 0; i < a.length; i++) integers[i] = unsigned ? a[i] & 0xffff : a[i];
                raster.setSamples(0, 0, w, h, band, integers);
            }
            case int[] a -> raster.setSamples(0, 0, w, h, band, a);
            case float[] a -> raster.setSamples(0, 0, w, h, band, a);
            case double[] a -> raster.setSamples(0, 0, w, h, band, a);
            default -> throw new IOException("Unsupported Zarr array: " + values.getClass());
        }
    }

    private List<ImageChannel> channels() throws IOException {
        var attributes = HcsPlate.attributes(group);
        var omero = attributes.getAsJsonObject("omero");
        var records = omero == null ? null : omero.getAsJsonArray("channels");
        var channels = new ArrayList<ImageChannel>();
        for (int c = 0; c < pyramid.size("c"); c++) {
            var info = records != null && c < records.size() ? records.get(c).getAsJsonObject() : new JsonObject();
            var name = HcsPlate.text(info, "label", "Channel " + (c + 1));
            String hex = HcsPlate.text(info, "color", "");
            int color = hex.matches("[0-9a-fA-F]{6}") ? Integer.parseInt(hex, 16) : ImageChannel.getDefaultChannelColor(c);
            channels.add(ImageChannel.getInstance(name, color));
        }
        return List.copyOf(channels);
    }
}
