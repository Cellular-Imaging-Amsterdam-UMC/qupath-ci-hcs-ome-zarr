package qupath.ext.cihcs;

import javafx.stage.Window;
import qupath.lib.images.servers.ImageServer;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Optional remote plate source. The provider owns authentication and image transport. */
public interface HcsPlateProvider {
    record Field(int row, int column, int index, URI image) {}
    record Plate(String name, int rows, int columns, List<Field> fields) {}

    default boolean available() { return true; }
    boolean supports(URI plate);
    String buttonLabel();
    void choose(Window owner, Consumer<URI> selected);
    Plate open(URI plate) throws IOException;
    ImageServer<BufferedImage> openImage(URI image) throws IOException;

    /** A display thumbnail from the remote server, or null when the provider has no thumbnail service. */
    default CompletableFuture<BufferedImage> thumbnail(URI image) {
        return CompletableFuture.completedFuture(null);
    }
}
