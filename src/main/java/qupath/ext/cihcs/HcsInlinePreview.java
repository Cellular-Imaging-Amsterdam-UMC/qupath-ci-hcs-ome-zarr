package qupath.ext.cihcs;

import javafx.beans.InvalidationListener;
import javafx.beans.value.ChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ZoomEvent;
import javafx.scene.layout.Pane;
import javafx.scene.layout.StackPane;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.prefs.PathPrefs;
import qupath.lib.gui.viewer.QuPathViewer;

/** Displays a native image canvas over one viewer slot without registering an unadded image with QuPath's project browser. */
final class HcsInlinePreview implements AutoCloseable {
    private final QuPathViewer viewer;
    private final Pane host;
    private final StackPane layer;
    private final InvalidationListener resize;
    private final ChangeListener<Scene> moved;
    private double dragX;
    private double dragY;

    HcsInlinePreview(QuPathGUI gui, QuPathViewer underneath, Runnable close) {
        host = underneath.getView();
        viewer = new QuPathViewer(gui.getImageRegionStore(), gui.getOverlayOptions());
        var view = viewer.getView();
        var badge = new Label("HCS preview · Add to project to edit");
        badge.getStyleClass().add("ci-hcs-preview-badge");
        badge.setMouseTransparent(true);
        StackPane.setAlignment(badge, Pos.TOP_LEFT);
        StackPane.setMargin(badge, new Insets(10));
        layer = new StackPane(view, badge);
        layer.setId("ci-hcs-inline-preview");
        HcsUi.style(layer);
        layer.setManaged(false);
        resize = ignored -> layout();
        moved = (observable, old, scene) -> {
            if (scene != old) close.run();
        };
        configureNavigation(close);
        host.getChildren().add(layer);
        host.widthProperty().addListener(resize);
        host.heightProperty().addListener(resize);
        host.sceneProperty().addListener(moved);
        layout();
        layer.applyCss();
        layer.layout();
        top();
    }

    QuPathViewer viewer() { return viewer; }
    void top() {
        layer.toFront();
        viewer.getView().requestFocus();
    }

    private void layout() {
        layer.resizeRelocate(0, 0, host.getWidth(), host.getHeight());
    }

    private void configureNavigation(Runnable close) {
        var view = viewer.getView();
        view.setFocusTraversable(true);
        view.addEventHandler(MouseEvent.MOUSE_PRESSED, event -> {
            view.requestFocus();
            dragX = event.getX();
            dragY = event.getY();
            event.consume();
        });
        view.addEventHandler(MouseEvent.MOUSE_DRAGGED, event -> {
            if (event.isPrimaryButtonDown() || event.getButton() == MouseButton.MIDDLE || event.isMiddleButtonDown()) {
                double scale = viewer.getDownsampleFactor();
                viewer.setCenterPixelLocation(viewer.getCenterPixelX() - (event.getX() - dragX) * scale,
                        viewer.getCenterPixelY() - (event.getY() - dragY) * scale);
                dragX = event.getX();
                dragY = event.getY();
            }
            event.consume();
        });
        layer.addEventHandler(MouseEvent.ANY, event -> event.consume());
        view.setOnScroll(event -> {
            if (!event.isInertia() && viewer.hasServer()) {
                double pixels = event.getDeltaY() * PathPrefs.getScaledScrollSpeed();
                if (PathPrefs.invertScrollingProperty().get()) pixels = -pixels;
                zoom(Math.pow(viewer.getDefaultZoomFactor(), pixels), event.getX(), event.getY());
            }
            event.consume();
        });
        view.addEventFilter(ZoomEvent.ZOOM, event -> {
            if (event.getZoomFactor() > 0) zoom(1.0 / event.getZoomFactor(), event.getX(), event.getY());
            event.consume();
        });
        view.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ESCAPE) close.run();
            event.consume();
        });
    }

    private void zoom(double factor, double x, double y) {
        viewer.setDownsampleFactor(Math.clamp(viewer.getDownsampleFactor() * factor,
                viewer.getMinDownsample(), viewer.getMaxDownsample()), x, y);
    }

    @Override public void close() {
        host.widthProperty().removeListener(resize);
        host.heightProperty().removeListener(resize);
        host.sceneProperty().removeListener(moved);
        host.getChildren().remove(layer);
        viewer.closeViewer();
    }
}
