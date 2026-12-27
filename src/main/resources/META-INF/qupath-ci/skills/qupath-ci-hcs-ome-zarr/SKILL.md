---
name: qupath-ci-hcs-ome-zarr
description: Use one or more HCS plates as image sources in QuPath CI Workflow.
---

Use `HCS_PLATE` as a source step with no input ports. Connect its `IMAGES` output to the image input of the next step. A workflow can use this as the only source. Keep a separate `INPUT` step only if a connected branch needs existing project images.

Use `workflow_context` to check `HCS_PLATE` is available and use `workflow_validate` to validate the saved graph. Confirm the plate locations, replicate order and well IDs with the user. A well can supply multiple fields. The user starts this workflow in the QuPath UI after reviewing the plate editor. Do not call `workflow_run` for graphs with this source.

For CI HCS 0.1.14+, use one `HCS_PLATE` for replicates with matching plate dimensions and well coordinates. Set `platePaths` to the ordered list of local paths or connected OMERO plate URLs. A legacy single `platePath` also works. When known, include `plateRows` and `plateColumns` as ordered string arrays, using the displayed coordinates such as `A` and `01`. Apply one shared `wells` map keyed by displayed ID such as `A01`. Each entry has boolean `selected` and `content` (`E`, `CTL`, `C1`, `C2`, and so on). The editor accepts matrix or Well,Selected,Content CSV. Compare acquired wells across replicates and tell the user about differences. Missing or unreadable wells, fields and source plates are skipped and listed in `hcs-input.json`. A size mismatch is rejected in the editor and skipped if discovered during a saved run. Valid siblings still reach the next step. If all sources are unavailable, steps fed only by that source are skipped. The run records the plate, source location, one-based replicate number, well and content on each project image. Retain the replicate identifier when grouping or comparing results.

The optional imageType setting uses a QuPath ImageType enum name, such as FLUORESCENCE or OTHER. A saved workflow supplies that type to new project images. On each axis, the reader prioritizes valid OME-XML calibration, then a local plate correction, then the source calibration. The plate dialog displays XY, Z and time and permits independent corrections. Keep the recorded acquisition times unless the user requests a uniform frame interval.

The optional boolean `importCells` defaults to false and controls **Import segmentation labels as QuPath objects**. For available OME-Zarr masks, use the cell mask for native cells and attach readable nucleus and cytoplasm data. When the cell mask is absent, unreadable or has zero cells, import other usable label layers as detections across all Z/T planes. Count those detections separately from whole cells. Connect `OBJECTS` to Measure Objects or other object inputs and account for successfully read empty masks. Fields with usable pixels remain on `IMAGES` even if their label import fails. `cell-import.json` records import counts and missing or damaged labels. The OMERO and Pico sources do not expose OME-Zarr masks to this step.

Use `HCS_PLATE_QUALITY` with IMAGES for raw QC and OBJECTS for object metrics. It checks all acquired fields on each connected plate for unreadable data and measures the readable fields routed to the step. Results lists skipped fields and explains each metric. Valid empty cell masks contribute zero to cell counts when object QC is included.

ImageXpress Pico sources accept the experiment folder, experiment.db or a companion images-N.db path, with all referenced files kept together. The adapter opens selected fields directly. Pico sources can provide IMAGES without segmentation labels.

CI HCS 0.1.15+ reads Incucyte archive folders containing `EssenFiles/ScanData`, or their `.icarch` markers. An archive with multiple plate IDs needs the specific location selected in the editor, for example `file:///T:/data/archive/#incucyte=2516`. Use the source plate map when available. It supplies default treatment codes and records the original conditions on the project images. Each field is one T series with the actual elapsed times from its plate's scans. Keep time and replicate IDs in analyses. Missing TIFFs remain blank in the viewer timeline, but a field with missing or unreadable time/channel planes is skipped by HCS Plate and reported in `hcs-input.json`. `HCS_PLATE_QUALITY` reports the readable frames in `timepoints.csv` and summarizes image metrics across time in its heatmaps.
Use `HCS_PLATE_QUALITY` Results to inspect plots, text and CSV-backed metrics in `plate-quality.html`.

Use the smallest suitable resolution for overviews. HCS branches in CI Workflow 0.1.21 use up to four levels with Blosc Zstandard, usually one chunk per field and time point up to 64 MiB. Keep in-place OMERO data in place.


## Reference

https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#hcs-ome-zarr

- HCS_PLATE (source → IMAGES, OBJECTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-hcs-plate
- HCS_PLATE_QUALITY (IMAGES, OBJECTS → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-hcs-plate-quality

In HCS Plate settings, Plate overview loads thumbnails for the displayed replicate. Plate map uses teal for acquired wells, grey for missing data and a mint outline for selection. Select acquired replaces the selection with the displayed plate's acquired wells. The selection applies across replicates. Switching the displayed replicate does not replace the selection.

HCS Plate Quality uses a system sans-serif font in its report and chart labels. The embedded viewer also styles older saved reports.

## Workflow review in 0.1.21

CI Workflow 0.1.45 uses the planned field count per selected well, including replicates, for volume estimates in Check inputs. One readable field per well supplies example dimensions. Plate Quality reports an error if no readable original HCS fields are available. Connect the original plate images and use the Objects connection to include object counts.

## Batch processing in 0.1.22

For local ImageXpress Pico data, a bounded cache shares plate descriptors and the tile index for all fields of a well. It stores no pixels, open SQLite connections or shared file handles. Reopening checks file identity, size and modification time for the experiment and its image stores. Acquire into a separate directory and reopen a finished acquisition after edits. Reads spanning clipped tile rows use a single bounded block where practical. The integrity check still covers all native resolution levels.
