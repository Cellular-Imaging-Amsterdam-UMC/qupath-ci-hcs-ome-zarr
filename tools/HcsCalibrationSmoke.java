package qupath.ext.cihcs;

import qupath.lib.images.ImageData.ImageType;

import java.nio.file.Files;
import java.nio.file.Path;

public final class HcsCalibrationSmoke {
    public static void main(String[] args) throws Exception {
        var fixture = Path.of(args[0]);
        var plate = HcsPlate.open(fixture);
        var field = plate.fields(plate.wells().get("A01")).getFirst();
        try (var server = new HcsImageServer(plate, field)) {
            var data = server.createImageData(ImageType.OTHER);
            check(server.nZSlices() == 2 && server.nTimepoints() == 2, "Fixture has independent Z and T axes");
            check(server.getPixelCalibration().getZSpacingMicrons() == 2, "Read NGFF Z spacing");
            check(server.getPixelCalibration().getTimepoint(1) == 5, "Read NGFF time spacing");

            HcsPlateCalibration.remember(plate.location(), new HcsPlateCalibration.PixelSize(.8, .9));
            check(HcsPlateCalibration.corrections(plate.location()).xy().width() == .8, "Read legacy XY preference");
            HcsPlateCalibration.rememberCorrections(plate.location(), new HcsPlateCalibration.Corrections(null, 3.75, 120.0));
            server.hcsMetadata().updateCalibration(data);
            check(server.getPixelCalibration().getPixelWidthMicrons() == .5, "Restore XY from NGFF");
            check(server.getPixelCalibration().getZSpacingMicrons() == 3.75, "Apply Z correction to open field");
            check(server.getPixelCalibration().getTimepoint(1) == 120, "Apply time correction to open field");
            try (var reopened = new HcsImageServer(plate, field)) {
                check(reopened.getPixelCalibration().getZSpacingMicrons() == 3.75, "Persist Z correction");
                check(reopened.getPixelCalibration().getTimepoint(1) == 120, "Persist time correction");
            }
            HcsPlateCalibration.rememberCorrections(plate.location(), new HcsPlateCalibration.Corrections(null, null, null));
            server.hcsMetadata().updateCalibration(data);
            check(server.getPixelCalibration().getZSpacingMicrons() == 2, "Reset to source Z spacing");
            check(server.getPixelCalibration().getTimepoint(1) == 5, "Reset to source time spacing");
        }

        var ome = Files.createDirectories(fixture.resolve("OME"));
        Files.writeString(ome.resolve(".zattrs"), "{\"series\":[\"A/1/0\"]}");
        Files.writeString(ome.resolve("METADATA.ome.xml"), """
                <OME xmlns="http://www.openmicroscopy.org/Schemas/OME/2016-06">
                  <Image ID="Image:0"><Pixels SizeT="2" PhysicalSizeX="0.34" PhysicalSizeY="0.35" PhysicalSizeZ="1.7" TimeIncrement="99">
                    <Plane TheT="0" TheC="0" TheZ="0" DeltaT="0" DeltaTUnit="min"/>
                    <Plane TheT="1" TheC="0" TheZ="0" DeltaT="2" DeltaTUnit="min"/>
                    <Plane TheT="1" TheC="0" TheZ="1" DeltaT="2.1" DeltaTUnit="min"/>
                  </Pixels></Image>
                </OME>
                """);
        var withXml = HcsPlate.open(fixture);
        try {
            HcsPlateCalibration.rememberCorrections(withXml.location(),
                    new HcsPlateCalibration.Corrections(new HcsPlateCalibration.PixelSize(.9, .9), 4.0, 5.0));
            try (var server = new HcsImageServer(withXml, field)) {
                var c = server.getPixelCalibration();
                check(c.getPixelWidthMicrons() == .34 && c.getPixelHeightMicrons() == .35, "OME-XML has XY priority");
                check(c.getZSpacingMicrons() == 1.7, "OME-XML has Z priority");
                check(c.getTimepoint(0) == 0 && c.getTimepoint(1) == 120, "OME-XML plane DeltaT has time priority and correct units");
            }
        } finally {
            HcsPlateCalibration.rememberCorrections(withXml.location(), new HcsPlateCalibration.Corrections(null, null, null));
        }

        var incucyte = HcsPlate.open(Path.of(args[1]));
        var incucyteField = incucyte.fields(incucyte.wells().get("A03")).getFirst();
        try (var server = new HcsImageServer(incucyte, incucyteField)) {
            var data = server.createImageData(ImageType.OTHER);
            check(server.nZSlices() == 1 && server.nTimepoints() == 7, "Incucyte dimensionality");
            check(server.getPixelCalibration().getTimepoint(1) == 43200, "Incucyte recorded frame interval");
            HcsPlateCalibration.rememberCorrections(incucyte.location(), new HcsPlateCalibration.Corrections(null, 7.0, 30.0));
            server.hcsMetadata().updateCalibration(data);
            check(server.getPixelCalibration().getTimepoint(6) == 180, "Incucyte uses selected frame interval");
            check(!server.getPixelCalibration().hasZSpacingMicrons(), "Single-Z field remains uncalibrated in Z");
            HcsPlateCalibration.rememberCorrections(incucyte.location(), new HcsPlateCalibration.Corrections(null, null, null));
            server.hcsMetadata().updateCalibration(data);
            check(server.getPixelCalibration().getTimepoint(6) == 259200, "Restore Incucyte acquisition times");
        } finally {
            HcsPlateCalibration.rememberCorrections(incucyte.location(), new HcsPlateCalibration.Corrections(null, null, null));
        }
        System.out.println("HCS_XY_Z_TIME_CALIBRATION_OK");
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
