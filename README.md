# CI HCS OME-Zarr for QuPath

Browse local OME-Zarr 0.4 high-content screening plates in QuPath 0.7.0. Install the release JAR in the QuPath extensions directory and restart QuPath. The reader uses JZarr from QuPath's bundled Bio-Formats dependencies.

## Browse a plate

Open **Plates** beside **Project**, then choose **Open plate…** and select the whole OME-Zarr directory. The tree groups fields by plate, row and well column. Use **Plate map…** to jump to a well. Opening a field shows it in the regular QuPath viewer and adds or reuses its project entry when a writable project is open. The ordinary QuPath image import can also enumerate the fields of a supported plate.

If the field contains segmentation labels, **Show labels** enables individual overlay toggles and opacity. **Import objects** converts a selected label layer on the current Z/T plane to QuPath detections. Imported detections carry the original numeric label ID.

## Select wells in CI Workflow

Install CI Workflow 0.1.4 or newer and add the **HCS Plate** source step. Open its settings, choose the plate and select wells on the plate map or in the well list. Use **Assign content** to label wells. Connect the **Images** output to an image input on the next step. For a plate-only workflow, remove the default **Project images** source and connect the plate directly. The first selected field can preview downstream settings before the workflow runs.

Each selected well forwards all its fields. QuPath saves their well and content codes in project image metadata. The run folder contains both CSV representations of the assignment. Start the workflow from the QuPath dialog after reviewing the selection.

### CSV templates

Use **Blank template** for a plate-shaped editor with every position set to E, then edit in the dialog or export it to CSV. **Open CSV…** accepts the plate matrix or the long list. The header and columns of a matrix match the plate. The list can include any subset of wells.

| Code | Well content | Selected by default in a matrix |
| --- | --- | --- |
| E | Empty | No |
| CTL | Control | Yes |
| C1, C2, … | Compound | Yes |

Use `+E` to select a captured well marked empty, or `-C1` or `-CTL` to record content without selecting that well. List files use `Well,Selected,Content`, for example `A01,true,CTL`. Blank values in a matrix mean E. Comma- and semicolon-delimited CSV and UTF-8 BOM are accepted on import.

## Build and test

Build with Java 25 using `./gradlew jar`. An existing Standalone Full app directory can be passed as `-PqupathAppDir=PATH`. On Windows, use `gradlew.bat`. See the test scripts in `tools` for read-only checks against sample HCS plates.

The initial release supports local OME-Zarr 0.4 plates with Zarr v2 arrays and ordinary spatial pyramids. Label overlays require a matching image grid. Remote stores, Zarr v3 and spatial mosaics are outside this release.
