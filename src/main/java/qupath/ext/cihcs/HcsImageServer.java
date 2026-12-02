package qupath.ext.cihcs;

import qupath.lib.awt.common.BufferedImageTools;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.AbstractTileableImageServer;
import qupath.lib.images.servers.ImageServerBuilder.ServerBuilder;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.PixelType;
import qupath.lib.images.servers.TileRequest;

import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

final class HcsImageServer extends AbstractTileableImageServer {
    private final HcsPlate plate;
    private final HcsPlate.Field field;
    private final Path group;
    private final HcsPyramid pyramid;
    private final ImageServerMetadata metadata;
    private final HcsImageMetadata hcsMetadata;
    private HcsContrast.Sample contrastSample;

    HcsImageServer(HcsPlate plate, HcsPlate.Field field) throws IOException {
        this.plate = plate;
        this.field = field;
        group = HcsPlate.group(plate.root(), field.path());
        pyramid = new HcsPyramid(group);
        hcsMetadata = new HcsImageMetadata(plate, field, pyramid, HcsPlate.attributes(group));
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
                .channels(hcsMetadata.channels().stream().map(HcsImageMetadata.Channel::info).toList()).levels(levels.build()).preferredTileSize(512, 512).rgb(false);
        hcsMetadata.calibrate(builder);
        metadata = builder.build();
    }

    HcsPlate plate() { return plate; }
    HcsPlate.Field field() { return field; }
    Path group() { return group; }
    HcsPyramid pyramid() { return pyramid; }
    HcsImageMetadata hcsMetadata() { return hcsMetadata; }

    synchronized HcsContrast.Sample contrastSample() throws IOException {
        if (contrastSample == null) contrastSample = HcsContrast.sample(this);
        return contrastSample;
    }

    ImageData<BufferedImage> createImageData(ImageData.ImageType type) {
        var data = new ImageData<BufferedImage>(this, HcsImageTypes.compatible(type, nChannels()));
        hcsMetadata.applyDetails(data);
        data.setChanged(false);
        return data;
    }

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
}
