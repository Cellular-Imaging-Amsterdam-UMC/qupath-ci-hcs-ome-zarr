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
    /** Return the selected field only. Keep the plate URI for project relocation. */
    public static String acquisitionXml(ImageServer<?> server) throws Exception {
        if (!(server instanceof HcsImageServer hcs) || hcs.group()==null) return null;
        var local=hcs.group().resolve("OME/METADATA.ome.xml");
        if(java.nio.file.Files.isRegularFile(local))return java.nio.file.Files.readString(local);
        var image=hcs.plate().omeImages().get(hcs.field().path());
        return image==null ? null : HcsOmeXml.acquisitionXml(image);
    }
    static final String FIELD_ARG = "--hcs-field";
    static final String INCUCYTE_ARG = "--incucyte-plate";

    @Override
    public UriImageSupport<BufferedImage> checkImageSupport(URI uri, String... args) throws IOException {
        var target = target(uri, args);
        if (target == null) return null;
        var field = target.field();
        var images = new ArrayList<ServerBuilder<BufferedImage>>();
        var location = target.location();
        if (field == null && "file".equalsIgnoreCase(location.getScheme()) && location.getFragment() == null && IncucytePlate.isInput(root(location))) {
            var archive = IncucytePlate.archive(root(location));
            for (var id : IncucytePlate.plateIds(archive)) enumerate(IncucytePlate.open(archive, id), images);
        } else {
            var plate = HcsPlate.open(location);
            if (field == null) enumerate(plate, images);
            else images.add(builder(plate, plate.field(field)));
        }
        return images.isEmpty() ? null : UriImageSupport.createInstance(getClass(), 4, images);
    }

    private static void enumerate(HcsPlate plate, ArrayList<ServerBuilder<BufferedImage>> images) throws IOException {
        for (var well : plate.wells().values()) for (var field : plate.fields(well)) images.add(builder(plate, field));
    }

    @Override
    public ImageServer<BufferedImage> buildServer(URI uri, String... args) throws IOException {
        var target = target(uri, args);
        if (target == null || target.field() == null) return null;
        var plate = HcsPlate.open(target.location());
        return new HcsImageServer(plate, plate.field(target.field()));
    }

    static ServerBuilder<BufferedImage> builder(HcsPlate plate, HcsPlate.Field field) {
        if (plate.incucyte() != null)
            return DefaultImageServerBuilder.createInstance(HcsServerBuilder.class, plate.root().toUri(),
                    FIELD_ARG, field.path(), INCUCYTE_ARG, plate.incucyte().id());
        return DefaultImageServerBuilder.createInstance(HcsServerBuilder.class, plate.location(),
                FIELD_ARG, field.path());
    }

    static boolean hasFieldArgs(String[] args) {
        return args != null && (args.length == 2 || args.length == 4 && INCUCYTE_ARG.equals(args[2])) && FIELD_ARG.equals(args[0]);
    }

    static URI plateLocation(DefaultImageServerBuilder<?> builder) {
        var uri = builder.getURI();
        var args = builder.getArgs();
        return args.length == 4 ? IncucytePlate.location(root(uri), args[3]) : uri;
    }

    static URI previewUri(HcsPlate plate, HcsPlate.Field field) {
        return plate.root().resolve(field.path()).toUri();
    }

    static String fieldId(HcsPlate plate, HcsPlate.Field field) {
        return plate.hasZarrLabels() ? previewUri(plate, field).toASCIIString()
                : plate.location().toASCIIString() + "#" + field.path();
    }

    static Path root(URI uri) {
        return Path.of(uri.getFragment() == null ? uri : URI.create(uri.toASCIIString().split("#", 2)[0]));
    }

    private record Target(URI location, String field) {}

    private static Target target(URI uri, String[] args) throws IOException {
        var field = hasFieldArgs(args) ? args[1] : null;
        if (!"file".equalsIgnoreCase(uri.getScheme())) {
            return field != null && HcsPlate.providers().stream().anyMatch(provider -> provider.supports(uri))
                    ? new Target(uri, field) : null;
        }
        if (uri.getQuery() != null) return null;
        var path = root(uri);
        if (uri.getFragment() != null)
            return uri.getFragment().startsWith(IncucytePlate.FRAGMENT) && IncucytePlate.isInput(path) ? new Target(uri, field) : null;
        if (IncucytePlate.isInput(path)) {
            if (args.length == 4 && field != null) return new Target(IncucytePlate.location(IncucytePlate.archive(path), args[3]), field);
            return new Target(uri, field);
        }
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
