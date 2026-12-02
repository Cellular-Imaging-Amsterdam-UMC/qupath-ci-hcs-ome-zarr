# CI HCS for QuPath

Browse local ImageXpress Pico experiments and OME-Zarr 0.4 high-content screening plates in QuPath 0.7.0. Install the release JAR in the QuPath extensions directory and restart QuPath. The readers use QuPath's bundled JZarr and SQLite JDBC libraries.

## Browse a plate

Open **Plates** beside **Project**, choose **Open OME-Zarr** to select a plate directory. Choose **Open PICO experiment.db** for a Pico experiment file. The file and folder choosers remember the parent of the last plate you opened. Select an image type once for the plate. The tree groups fields by plate, row and well column. Use **Plate map…** to jump to a well. Its **Plate overview** tab loads color previews from the native pyramid and can show all fields or one field per well. Large OME-Zarr plates start with one field per well. The full plate fits the viewport as the dialog resizes. Use **+**, **−** or Ctrl+scroll to zoom at the cursor. Drag the zoomed plate to pan. **Fit plate** restores the full view. The **Plate overview** button opens that tab directly. Click a well preview to load its field thumbnails. Click a field thumbnail to preview it in the main QuPath viewer area. Label options and the project and import actions are below the fields. **Close preview** restores the previously displayed image. **Close plate** closes the selected plate in the browser while its project images remain available. Open the plates you need each session. **Add to project** registers the preview for normal QuPath editing. The ordinary QuPath image import can also enumerate the fields of a supported plate.

If the field contains segmentation labels, **Show labels** enables individual overlay toggles and opacity. After adding the image to the project, **Import objects** converts a selected label layer on the current Z/T plane to QuPath detections. If cell, nucleus and cytoplasm layers are available, **QuPath cells** makes native cell objects from the cell and nuclear masks and adds measured cytoplasm mask area. Imported objects carry their original numeric instance IDs.

QuPath uses OME-XML first for calibrated dimensions, channel names and colors when the plate maps its XML series to fields. **Calibration…** can supply a local XY pixel size for fields that lack the corresponding XML value. QuPath uses NGFF to fill remaining calibration values and preserves manually set contrast windows. For untouched full-range windows dominated by outlying pixels, an image percentile range is used for thumbnails and viewers. The project keeps the source calibration values and useful annotations such as excitation, emission and acquisition metadata.

## Pico experiment files

Open the folder containing the experiment data, the SQLite index **experiment.db** or a companion **images-N.db**. Keep the index and its referenced binary pixel files together. QuPath reads source pixels on demand using their indexed byte positions and native downsampled levels. The viewer presents acquired wells and field images with the acquisition calibration and channel information.

## Select wells in CI Workflow

Install CI Workflow 0.1.6 or newer and add the **HCS Plate** source step. Open its settings, choose the plate and select wells on the plate map or in the well list. Use **Assign content** to label wells. Connect the **Images** output to an image input on the next step. For a plate-only workflow, remove the default **Project images** source and connect the plate directly. The first selected field can preview downstream settings before the workflow runs. The step also saves the image type for newly registered fields.

Each selected well forwards all its fields. With CI Workflow 0.1.5 or newer, **Import QuPath cells** reads the cell, nucleus and cytoplasm masks for each selected field and saves native QuPath cells on the available Z/T planes. **Objects** forwards successfully checked fields, including fields with valid empty masks. Fields missing labels remain available through **Images** and appear in the cell import report. QuPath saves their well and content codes in project image metadata. The run folder contains both CSV representations of the assignment. Start the workflow from the QuPath dialog after reviewing the selection.

### CSV templates

Use **Blank template** for a plate-shaped editor with every position set to E, then edit in the dialog or export it to CSV. **Open CSV…** accepts the plate matrix or the long list. The header and columns of a matrix match the plate. The list can include any subset of wells.

| Code | Well content | Selected by default in a matrix |
| --- | --- | --- |
| E | Empty | No |
| CTL | Control | Yes |
| C1, C2, … | Compound | Yes |

Use `+E` to select a captured well marked empty, or `-C1` or `-CTL` to record content without selecting that well. List files use `Well,Selected,Content`, for example `A01,true,CTL`. Blank values in a matrix mean E. Comma- and semicolon-delimited CSV and UTF-8 BOM are accepted on import.

## HCS Plate Quality

Open **Extensions → CI HCS → HCS Plate Quality…** for all acquired wells in the open plate. Choose whether to include saved project objects. In CI Workflow, add **HCS Plate Quality** and connect **Images** for raw QC. The **Annotations & detections** connection supplies coverage for cell counts and median cell area. The workflow report measures routed fields only and counts valid empty cell masks as zero when object QC is enabled.

Both entry points check every acquired field on each connected plate. OME-Zarr validation decodes stored image and label chunks at all declared pyramid levels. Pico validation reads the full field at every available pyramid level, channel and Z/T plane. Unreadable HCS fields are excluded from the metrics and the step’s **Images** output. The top of **Results** lists each skipped field with its error. The report explains each metric, including how field values are combined into wells and how spatial gradients are calculated.

Use **Results** for the well heatmap, row and column plots and a text summary of spatial gradients, edge differences and variation. The report folder includes field, well and gradient CSV tables. Image focus and clipping checks draw on [Bray et al.](https://doi.org/10.1177/1087057111420292). Spatial summaries follow the motivation of [Identification and correction of spatial bias in HTS](https://www.nature.com/articles/s41598-017-11940-4).

## Build and test

Build with Java 25 using `./gradlew jar`. An existing Standalone Full app directory can be passed as `-PqupathAppDir=PATH`. On Windows, use `gradlew.bat`. See the test scripts in `tools` for read-only checks against sample HCS plates.

The NGFF reader supports local OME-Zarr 0.4 plates with Zarr v2 arrays and spatial pyramids. Label overlays require a matching image grid. Remote stores, Zarr v3 and spatial mosaics are outside this release.
