package qupath.ext.cihcs;

import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.ImageServerBuilder;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;

/** One project entry per field, using a relocatable plate URI and the field path. */
public final class HcsServerBuilder implements ImageServerBuilder<BufferedImage> {
    static final String FIELD_ARG = "--hcs-field";

    @Override
    public UriImageSupport<BufferedImage> checkImageSupport(URI uri, String... args) throws IOException {
        var target = target(uri, args);
        if (target == null) return null;
        var plate = HcsPlate.open(target.location());
        var field = target.field();
        var images = new ArrayList<ServerBuilder<BufferedImage>>();
        if (field != null) {
            images.add(builder(plate, plate.field(field)));
        } else {
            for (var well : plate.wells().values())
                for (var item : plate.fields(well)) images.add(builder(plate, item));
        }
        return images.isEmpty() ? null : UriImageSupport.createInstance(getClass(), 4, images);
    }

    @Override
    public ImageServer<BufferedImage> buildServer(URI uri, String... args) throws IOException {
        var target = target(uri, args);
        if (target == null || target.field() == null) return null;
        var plate = HcsPlate.open(target.location());
        return new HcsImageServer(plate, plate.field(target.field()));
    }

    static ServerBuilder<BufferedImage> builder(HcsPlate plate, HcsPlate.Field field) {
        return DefaultImageServerBuilder.createInstance(HcsServerBuilder.class, plate.location(),
                FIELD_ARG, field.path());
    }

    static URI previewUri(HcsPlate plate, HcsPlate.Field field) {
        return plate.root().resolve(field.path()).toUri();
    }

    static String fieldId(HcsPlate plate, HcsPlate.Field field) {
        return plate.pico() == null && plate.remote() == null ? previewUri(plate, field).toASCIIString()
                : plate.location().toASCIIString() + "#" + field.path();
    }

    static Path root(URI uri) { return Path.of(uri); }

    private record Target(URI location, String field) {}

    private static Target target(URI uri, String[] args) throws IOException {
        var field = args.length == 2 && FIELD_ARG.equals(args[0]) ? args[1] : null;
        if (!"file".equalsIgnoreCase(uri.getScheme())) {
            return field != null && HcsPlate.providers().stream().anyMatch(provider -> provider.supports(uri))
                    ? new Target(uri, field) : null;
        }
        if (uri.getQuery() != null || uri.getFragment() != null) return null;
        var path = root(uri);
        if (PicoPlate.isInput(path)) return new Target(path.toUri(), field);
        for (var candidate = path; candidate != null && candidate.getFileName() != null; candidate = candidate.getParent()) {
            if (!candidate.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".zarr")) continue;
            if (!HcsPlate.isPlate(candidate)) return null;
            if (candidate.equals(path)) {
                return new Target(candidate.toUri(), field);
            }
            var relative = candidate.relativize(path);
            if (relative.getNameCount() != 3) return null;
            return new Target(candidate.toUri(), relative.toString().replace(path.getFileSystem().getSeparator(), "/"));
        }
        return null;
    }

    @Override public String getName() { return "CI HCS"; }
    @Override public String getDescription() { return "Read individual fields in local HCS plates."; }
    @Override public Class<BufferedImage> getImageType() { return BufferedImage.class; }
}
