package qupath.ext.cihcs;

import javafx.concurrent.Task;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;
import qupath.lib.gui.QuPathGUI;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

final class HcsQualityDialog {
    static void show(QuPathGUI gui, HcsPlate plate) {
        var owner = gui.getStage();
        var project = gui.getProject();
        var saved = project == null ? Map.<String, qupath.lib.projects.ProjectImageEntry<java.awt.image.BufferedImage>>of()
                : Map.copyOf(HcsProjects.fields(project, plate));
        var dialog = HcsUi.<Void>dialog(owner, "HCS Plate Quality");
        var objects = new CheckBox("Include saved project objects");
        objects.setDisable(saved.isEmpty());
        objects.setSelected(!saved.isEmpty());
        var note = new Label("Checks all acquired wells in " + plate.name()
                + ", including every stored image and label level. Unreadable fields are skipped and listed in Results.");
        note.setWrapText(true);
        var progress = new ProgressBar(0);
        progress.setMaxWidth(Double.MAX_VALUE);
        var status = new Label();
        status.setWrapText(true);
        var run = HcsUi.button("Run plate QC", "plate");
        var results = HcsUi.button("Results", "open");
        results.setDisable(true);
        var content = new VBox(10, note, objects, progress, status, new FlowPane(8, 6, run, results));
        var pane = dialog.getDialogPane();
        pane.setContent(content);
        pane.setPrefWidth(490);
        pane.getButtonTypes().setAll(ButtonType.CLOSE);
        var runner = new Object() {
            Task<Path> task;
            Path report;

            void start() {
                run.setDisable(true);
                results.setDisable(true);
                objects.setDisable(true);
                var use = objects.isSelected() ? saved : Map.<String, qupath.lib.projects.ProjectImageEntry<java.awt.image.BufferedImage>>of();
                task = new Task<>() {
                    @Override protected Path call() throws Exception {
                        var quality = HcsQuality.plate(plate, use, 48, this::isCancelled, (fraction, message) -> {
                            updateProgress(fraction, 1);
                            updateMessage(message);
                        });
                        if (isCancelled()) return null;
                        Path base = project == null ? null : Files.createDirectories(project.getPath().getParent().resolve("ci-hcs-quality"));
                        Path folder = base == null ? Files.createTempDirectory("qupath-hcs-quality-")
                                : Files.createTempDirectory(base, "run-");
                        return HcsQualityReport.write(quality, folder, 48);
                    }
                };
                progress.progressProperty().bind(task.progressProperty());
                status.textProperty().bind(task.messageProperty());
                task.setOnSucceeded(event -> {
                    report = task.getValue();
                    stop("Quality report ready.");
                    results.setDisable(report == null);
                });
                task.setOnFailed(event -> stop(task.getException().getMessage()));
                Thread.ofVirtual().name("hcs-plate-quality").start(task);
            }

            void stop(String message) {
                progress.progressProperty().unbind();
                status.textProperty().unbind();
                status.setText(message);
                objects.setDisable(saved.isEmpty());
                run.setDisable(false);
            }
        };
        run.setOnAction(event -> runner.start());
        results.setOnAction(event -> WorkflowHcsPlateQuality.showResults(gui, pane.getScene().getWindow(), runner.report));
        dialog.setOnHidden(event -> { if (runner.task != null) runner.task.cancel(); });
        dialog.show();
    }

    private HcsQualityDialog() {}
}
