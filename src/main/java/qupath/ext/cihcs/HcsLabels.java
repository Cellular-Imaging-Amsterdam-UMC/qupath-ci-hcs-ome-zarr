package qupath.ext.cihcs;

import javafx.application.Platform;
import qupath.lib.analysis.images.ContourTracing;
import qupath.lib.analysis.images.SimpleImages;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.gui.viewer.overlays.PathOverlay;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.regions.ImageRegion;
import qupath.lib.regions.RegionRequest;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/** Reads integer segmentation masks independently of the raw intensity image. */
final class HcsLabels {
    private static final String LABEL_SET = "HCS label set";
    private static final String LABEL_ID = "HCS label ID";

    static List<String> names(HcsImageServer server) throws IOException {
        var folder = server.group().resolve("labels");
        if (!Files.isRegularFile(folder.resolve(".zattrs"))) return List.of();
        var values = HcsPlate.attributes(folder).getAsJsonArray("labels");
        if (values == null) return List.of();
        var labels = new ArrayList<String>();
        for (var item : values) labels.add(item.getAsString());
        return List.copyOf(labels);
    }

    private static HcsPyramid mask(HcsImageServer server, String name) throws IOException {
        var path = HcsPlate.group(server.group(), "labels/" + name);
        var mask = new HcsPyramid(path);
        var image = server.pyramid();
        for (var axis : List.of("x", "y", "z", "t"))
            if (mask.size(axis) != image.size(axis)) throw new IOException("Label grid does not match image axis " + axis + ".");
        if (mask.size("c") != 1) throw new IOException("A label layer needs one channel.");
        var main = HcsPlate.attributes(server.group()).getAsJsonArray("multiscales").get(0).getAsJsonObject();
        var labels = HcsPlate.attributes(path).getAsJsonArray("multiscales").get(0).getAsJsonObject();
        if (!java.util.Objects.equals(main.get("coordinateTransformations"), labels.get("coordinateTransformations"))
                || !java.util.Objects.equals(main.getAsJsonArray("datasets").get(0).getAsJsonObject().get("coordinateTransformations"),
                        labels.getAsJsonArray("datasets").get(0).getAsJsonObject().get("coordinateTransformations")))
            throw new IOException("These labels are on a different coordinate grid.");
        return mask;
    }

    static List<PathObject> objects(HcsImageServer server, String label, int z, int t) throws IOException {
        var mask = mask(server, label);
        int width = mask.size("x"), height = mask.size("y");
        if ((long) width * height > 32_000_000)
            throw new IOException("Object import is limited to 32 million pixels per plane. The label overlay remains available.");
        var ids = integers(mask.read(0, t, 0, z, 0, 0, height, width));
        // QuPath's tracing operates on floats. Dense indices avoid losing exact uint32 instance IDs.
        var index = new HashMap<Integer, Integer>();
        var original = new ArrayList<Integer>();
        original.add(0);
        var pixels = new float[ids.length];
        for (int i = 0; i < ids.length; i++) {
            int id = ids[i];
            if (id == 0) continue;
            var dense = index.computeIfAbsent(id, value -> { original.add(value); return original.size() - 1; });
            if (dense > 16_777_216) throw new IOException("Too many distinct label values for one plane.");
            pixels[i] = dense;
        }
        if (original.size() == 1) return List.of();
        var request = RegionRequest.createInstance(server.getPath(), 1, 0, 0, width, height, z, t);
        return ContourTracing.createObjects(SimpleImages.createFloatImage(pixels, width, height), request,
                1, -1, (roi, value) -> {
                    var object = PathObjects.createDetectionObject(roi);
                    long id = Integer.toUnsignedLong(original.get(value.intValue()));
                    object.setName(label + " " + id);
                    object.getMetadata().put(LABEL_SET, label);
                    object.getMeasurementList().put(LABEL_ID, id);
                    return object;
                });
    }

    static boolean alreadyImported(ImageData<?> data, String label, int z, int t) {
        return data.getHierarchy().getDetectionObjects().stream().anyMatch(object ->
                label.equals(object.getMetadata().get(LABEL_SET)) && object.getROI().getZ() == z && object.getROI().getT() == t);
    }

    private static int[] integers(Object raw) throws IOException {
        if (raw instanceof int[] pixels) return pixels;
        if (raw instanceof short[] pixels) {
            var result = new int[pixels.length];
            for (int i = 0; i < pixels.length; i++) result[i] = pixels[i] & 0xffff;
            return result;
        }
        if (raw instanceof byte[] pixels) {
            var result = new int[pixels.length];
            for (int i = 0; i < pixels.length; i++) result[i] = pixels[i] & 0xff;
            return result;
        }
        throw new IOException("Expected an integer segmentation label array.");
    }

    static final class Overlay implements PathOverlay, AutoCloseable {
        private record View(int x, int y, int width, int height, int level, int z, int t, double scale) {}
        private record Rendered(View view, BufferedImage image) {}

        private final QuPathViewer viewer;
        private final HcsImageServer server;
        private final String label;
        private final HcsPyramid mask;
        private final ExecutorService executor;
        private final java.util.function.Consumer<Exception> onError;
        private volatile Rendered rendered;
        private volatile float opacity = 0.45f;
        private View requested;
        private final AtomicLong generation = new AtomicLong();
        private Future<?> pending;

        Overlay(QuPathViewer viewer, HcsImageServer server, String label, ExecutorService executor,
                java.util.function.Consumer<Exception> onError) throws IOException {
            this.viewer = viewer;
            this.server = server;
            this.label = label;
            this.executor = executor;
            this.onError = onError;
            mask = mask(server, label);
        }

        void opacity(float value) { opacity = value; viewer.repaint(); }

        @Override
        public void paintOverlay(Graphics2D canvas, ImageRegion bounds, double downsample, ImageData<BufferedImage> data,
                                 boolean paintCompletely) {
            if (data == null || data.getServer() != server || opacity <= 0) return;
            int index = 0;
            for (var level : mask.levels())
                if (level.downsample() <= downsample) index++;
            index = Math.max(0, index - 1);
            var level = mask.levels().get(index);
            var scale = level.downsample();
            int x = Math.max(0, ((int) Math.floor(bounds.getX() / scale) / 128) * 128);
            int y = Math.max(0, ((int) Math.floor(bounds.getY() / scale) / 128) * 128);
            int maxX = Math.min(level.width(), ((int) Math.ceil(bounds.getMaxX() / scale / 128)) * 128);
            int maxY = Math.min(level.height(), ((int) Math.ceil(bounds.getMaxY() / scale / 128)) * 128);
            if (maxX <= x || maxY <= y || (long) (maxX-x) * (maxY-y) > 24_000_000) return;
            var view = new View(x, y, maxX-x, maxY-y, index, bounds.getZ(), bounds.getT(), scale);
            if (!view.equals(requested)) enqueue(view);
            var frame = rendered;
            if (frame == null || frame.view.z != view.z || frame.view.t != view.t) return;
            var g = (Graphics2D) canvas.create();
            try {
                var old = frame.view;
                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, opacity));
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
                g.translate(old.x * old.scale, old.y * old.scale);
                g.scale(old.scale, old.scale);
                g.drawImage(frame.image, 0, 0, null);
            } finally { g.dispose(); }
        }

        private void enqueue(View view) {
            requested = view;
            var serial = generation.incrementAndGet();
            if (pending != null) pending.cancel(true);
            pending = executor.submit(() -> {
                try {
                    var pixels = integers(mask.read(view.level, view.t, 0, view.z, view.y, view.x, view.height, view.width));
                    if (generation.get() != serial) return;
                    var colors = new HashMap<Integer, Integer>();
                    for (int i = 0; i < pixels.length; i++)
                        if (pixels[i] != 0) pixels[i] = colors.computeIfAbsent(pixels[i], id -> color(label, id));
                    var image = new BufferedImage(view.width, view.height, BufferedImage.TYPE_INT_ARGB);
                    image.setRGB(0, 0, view.width, view.height, pixels, 0, view.width);
                    if (generation.get() == serial) {
                        rendered = new Rendered(view, image);
                        Platform.runLater(viewer::repaint);
                    }
                } catch (Exception error) {
                    if (generation.get() == serial) Platform.runLater(() -> onError.accept(error));
                }
            });
        }

        @Override public void close() {
            generation.incrementAndGet();
            if (pending != null) pending.cancel(true);
            viewer.getCustomOverlayLayers().remove(this);
            viewer.repaint();
        }
    }

    private static int color(String label, int id) {
        long salted = Integer.toUnsignedLong(id * 0x9E3779B9 + label.hashCode());
        float hue = (float) (salted / 4294967296.0);
        return java.awt.Color.HSBtoRGB(hue, 0.72f, 0.98f);
    }

    private HcsLabels() {}
}
