package qupath.ext.cihcs;

import javafx.scene.control.ChoiceDialog;
import javafx.stage.Window;
import qupath.lib.gui.prefs.PathPrefs;
import qupath.lib.images.ImageData.ImageType;

import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

final class HcsImageTypes {
    static final List<ImageType> OPTIONS = List.of(ImageType.FLUORESCENCE, ImageType.OTHER, ImageType.UNSET,
            ImageType.BRIGHTFIELD_H_E, ImageType.BRIGHTFIELD_H_DAB, ImageType.BRIGHTFIELD_OTHER);

    static ImageType preferred(URI plate) {
        return parse(PathPrefs.getUserPreferences().get(key("ci-hcs-type-", plate), ImageType.FLUORESCENCE.name()));
    }

    static ImageType preferred(HcsPlate plate) {
        if (plate.incucyte() == null || !plate.incucyte().channels().equals(List.of("PH"))) return preferred(plate.location());
        return parse(PathPrefs.getUserPreferences().get(key("ci-hcs-type-", plate.location()), ImageType.OTHER.name()));
    }

    static ImageType compatible(ImageType type, int channels) {
        return type.name().startsWith("BRIGHTFIELD") && channels != 3 ? ImageType.OTHER : type;
    }

    static ImageType parse(String value) { return ImageType.valueOf(value); }

    static List<ImageType> options(HcsPlate plate) throws java.io.IOException {
        for (var well : plate.wells().values()) {
            var fields = plate.fields(well);
            if (!fields.isEmpty()) {
                try (var image = new HcsImageServer(plate, fields.getFirst())) {
                    return image.nChannels() == 3 ? OPTIONS : OPTIONS.subList(0, 3);
                }
            }
        }
        return OPTIONS.subList(0, 3);
    }

    static Optional<ImageType> choose(Window owner, HcsPlate plate, List<ImageType> options) {
        var previous = preferred(plate);
        var dialog = new ChoiceDialog<>(options.contains(previous) ? previous : ImageType.FLUORESCENCE, options);
        if (owner != null) dialog.initOwner(owner);
        dialog.setTitle("HCS plate image type");
        dialog.setHeaderText(plate.name());
        dialog.setContentText("Image type for this plate");
        HcsUi.style(dialog.getDialogPane());
        HcsUi.windowIcon(dialog);
        var selected = dialog.showAndWait();
        selected.ifPresent(type -> remember(plate.location(), type));
        return selected;
    }

    static void remember(URI plate, ImageType type) {
        PathPrefs.getUserPreferences().put(key("ci-hcs-type-", plate), type.name());
    }

    static String key(String prefix, URI plate) {
        try {
            var path = plate.normalize().toASCIIString().getBytes(StandardCharsets.UTF_8);
            return prefix + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(path));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private HcsImageTypes() {}
}
