# CI HCS for QuPath

HCS Plate Quality uses a system sans-serif font in its report and chart labels. The embedded viewer also styles older saved reports.

Read standalone Zstandard chunks in HCS arrays, reuse one bounded decoded chunk, and match plate XML to well samples when the OME series index is absent. [Storage guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#compact-storage)

[QuPath CI catalog and documentation](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/)

Browse local ImageXpress Pico experiments and OME-Zarr 0.4 high-content screening plates in QuPath 0.7.0. Install the release JAR in the QuPath extensions directory and restart QuPath. The readers use QuPath's bundled JZarr and SQLite JDBC libraries.

## Choose wells in CI Workflow

In HCS Plate settings, switch between Plate map, Plate overview and Well list. Open Plate overview to load thumbnails on demand. The displayed plate determines which wells have images. Teal tiles contain images, grey tiles have no data and a mint outline marks selected wells. Select acquired replaces the selection with all wells that have data on this plate. Use Select wells to toggle a well or Assign content to edit its condition. Changes apply to the shared template across replicates. Save Step commits the selection.

## Browse a plate

In **Plates**, the **Plate map…** and **Plate overview** buttons share a full-width row beneath the open buttons. **Image type…**, **Calibration…** and **Close plate** share the row below.

With CI OMERO installed, choose **Open OMERO plate…** to browse screens and plates. The Fields panel and **Plate overview** reuse the same server-rendered thumbnails during your OMERO session and apply automatic contrast to dark previews. Full images use Ice.

Open **Plates** beside **Project**, choose **Open OME-Zarr** to select a plate directory. Choose **Open PICO experiment.db** for a Pico experiment file. The file and folder choosers remember the parent of the last plate you opened. Select an image type once for the plate. The tree groups fields by plate, row and well column. Use **Plate map…** to jump to a well. Its **Plate overview** tab loads color previews from the native pyramid and can show all fields or one field per well. Large OME-Zarr plates start with one field per well. The full plate fits the viewport as the dialog resizes. Use **+**, **−** or the mouse wheel to zoom around the pointer. Drag the zoomed plate to pan. **Fit plate** restores the full view. The **Plate overview** button opens that tab directly. Click a well preview to load its field thumbnails. Click a field thumbnail to preview it in the main QuPath viewer area. Label options and the project and import actions are below the fields. **Close preview** restores the previously displayed image. **Close plate** closes the selected plate in the browser while its project images remain available. Open the plates you need each session. **Add to project** registers the preview for normal QuPath editing. The ordinary QuPath image import can also enumerate the fields of a supported plate.

If the field contains segmentation labels, **Show labels** enables individual overlay toggles and opacity. After adding the image to the project, **Import objects** converts a selected label layer on the current Z/T plane to QuPath detections. If cell, nucleus and cytoplasm layers are available, **QuPath cells** makes native cell objects from the cell and nuclear masks and adds measured cytoplasm mask area. Imported objects carry their original numeric instance IDs.

Choose **Calibration…** to view the effective XY pixel size, Z spacing, and frame timing for the selected plate. Each correction is optional. When an axis has valid OME-XML calibration, that value takes priority. Other axes use a plate correction when selected or the calibration from the source. Recorded time coordinates may be irregular. A frame-interval correction applies uniform spacing, and clearing it restores the recorded times. Click a field in the Plates tree or in the thumbnails to open its preview.

## Pico experiment files

Open the folder containing the experiment data, the SQLite index **experiment.db** or a companion **images-N.db**. Keep the index and its referenced binary pixel files together. QuPath reads source pixels on demand using their indexed byte positions and native downsampled levels. The viewer presents acquired wells and field images with the acquisition calibration and channel information.

## Select wells in CI Workflow

### Incucyte archives

Choose **Open Incucyte** and select the `.icarch` marker next to the `EssenFiles` folder. Choose a plate ID if the archive has several. The QuPath project importer also recognizes `.icarch` markers. Original channel TIFFs are read on demand. A field retains its native site number, channels and ordered time coordinates from the dated scans. Incucyte instrument diagnostics supply XY calibration and objective when available.

The Fields panel and **Plate overview** have time selectors. The inline preview has a scrubber and a registered project image uses QuPath's time navigation. The HCS Plate step starts from the source plate map when a matching map is available. The map assigns treatment codes and preserves cell types, compound names, concentrations and seeding densities in the project image metadata. Missing planes remain blank in the viewer. The workflow records and skips an incomplete field while continuing with readable fields. **HCS Plate Quality** writes per-frame values to `timepoints.csv` and averages raw image metrics across the time series for its heatmaps.

Add the **HCS Plate** source step. The plate names are above the open buttons. Add replicate plates with matching dimensions and well coordinates and select wells once on the shared map or list. The editor shows how many plates have images for each well. Use **Assign content** to label wells. Connect the **Images** output to the next step. For a plate-only workflow, remove the default **Project images** source. The first available selected field can preview downstream settings. The step saves the image type for newly registered fields.

Each selected well forwards its readable fields. Unavailable plates, wells and fields are listed in `hcs-input.json`; when there are no readable images, dependent image steps are skipped. The stored metadata identifies the plate, source, replicate number, well and content. The run folder also contains both CSV representations of the assignment.

**Import segmentation labels as QuPath objects** reads supported OME-Zarr masks across Z and T. A cell mask creates native cells with any readable nucleus and cytoplasm data. When no cells can be created, other usable labels become detections. **Objects** includes fields with successfully imported labels or valid empty masks. **Images** also forwards readable fields whose labels are missing or damaged. `cell-import.json` records label results. Start the workflow from the QuPath dialog after reviewing the selection.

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

## Workflow review in 0.1.21

CI Workflow 0.1.45 uses the planned field count per selected well, including replicates, for volume estimates in Check inputs. One readable field per well supplies example dimensions. Plate Quality reports an error if no readable original HCS fields are available. Connect the original plate images and use the Objects connection to include object counts.

## Batch processing in 0.1.22

For local ImageXpress Pico data, a bounded cache shares plate descriptors and the tile index for all fields of a well. It stores no pixels, open SQLite connections or shared file handles. Reopening checks file identity, size and modification time for the experiment and its image stores. Acquire into a separate directory and reopen a finished acquisition after edits. Reads spanning clipped tile rows use a single bounded block where practical. The integrity check still covers all native resolution levels.
