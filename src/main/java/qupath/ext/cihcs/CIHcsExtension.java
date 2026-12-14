package qupath.ext.cihcs;

import javafx.application.Platform;
import javafx.scene.control.MenuItem;
import javafx.scene.control.Tab;
import qupath.fx.utils.FXUtils;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;


import java.util.Map;
import java.util.WeakHashMap;

public final class CIHcsExtension implements QuPathExtension {
    public static final String NAME = "CI HCS";
    private static final Map<QuPathGUI, PlateBrowser> BROWSERS = new WeakHashMap<>();

    @Override public void installExtension(QuPathGUI gui) {
        if (!Platform.isFxApplicationThread()) { Platform.runLater(() -> installExtension(gui)); return; }
        if (BROWSERS.containsKey(gui)) return;
        var browser = new PlateBrowser(gui);
        BROWSERS.put(gui, browser);
        var tab = new Tab("Plates", browser);
        tab.setGraphic(HcsUi.icon("plate", 18));
        tab.setClosable(false);
        FXUtils.makeTabUndockable(tab);
        var tabs = gui.getAnalysisTabPane();
        int project = 0;
        for (int i = 0; i < tabs.getTabs().size(); i++)
            if ("Project".equals(tabs.getTabs().get(i).getText())) { project = i; break; }
        tabs.getTabs().add(Math.min(project + 1, tabs.getTabs().size()), tab);
        tab.selectedProperty().addListener((obs, old, selected) -> {
            if (!selected) browser.closePreview();
        });
        var menu = gui.getMenu("Extensions>" + NAME, true);
        menu.setGraphic(HcsUi.icon("plate", 18));
        var open = new MenuItem(HcsUi.OPEN_ZARR, HcsUi.icon("open", 18));
        open.setOnAction(event -> {
            gui.showAnalysisPaneProperty().set(true);
            tabs.getSelectionModel().select(tab);
            browser.choosePlate();
        });
        var experiment = new MenuItem(HcsUi.OPEN_PICO, HcsUi.icon("open", 18));
        experiment.setOnAction(event -> {
            gui.showAnalysisPaneProperty().set(true);
            tabs.getSelectionModel().select(tab);
            browser.chooseExperiment();
        });
        var quality = new MenuItem("HCS Plate Quality…", HcsUi.icon("plate", 18));
        quality.setOnAction(event -> browser.showQuality());
        var incucyte = new MenuItem(HcsUi.OPEN_INCUCYTE, HcsUi.icon("open", 18));
        incucyte.setOnAction(event -> {
            gui.showAnalysisPaneProperty().set(true);
            tabs.getSelectionModel().select(tab);
            browser.chooseIncucyte();
        });
        menu.getItems().addAll(open, experiment, incucyte, quality);
        CiGuide.install(gui, menu);
    }

    static HcsPlate selectedPlate(QuPathGUI gui) {
        if (gui == null) return null;
        var browser = BROWSERS.get(gui);
        var selected = browser == null ? null : browser.activePlate();
        if (selected == null && gui.getImageData() != null && gui.getImageData().getServer() instanceof HcsImageServer server)
            return server.plate();
        return selected;
    }

    @Override public String getName() { return NAME; }
    @Override public String getDescription() { return "Browse, view and select HCS plates for CI Workflow."; }
    @Override public Version getQuPathVersion() { return Version.parse("0.7.0"); }
}
