---
name: qupath-ci-hcs-ome-zarr
description: Use local HCS plates as image sources in QuPath CI Workflow.
---

Use `HCS_PLATE` as a source step with no input ports. Connect its `IMAGES` output to the image input of the next step. A workflow can use this as the only source. Keep a separate `INPUT` step only if a connected branch needs existing project images.

Use `workflow_context` to check `HCS_PLATE` is available and use `workflow_validate` to validate the saved graph. Confirm the local plate path and intended well IDs with the user. Each well can supply multiple fields. The user starts this workflow in the QuPath UI after reviewing the plate editor. Do not call `workflow_run` for graphs with this source.

The settings object has `platePath` containing the local directory path and `wells` keyed by displayed ID such as A01. Each well value contains boolean `selected` and `content` with E, CTL, or C1, C2, and so on. Omitted wells default to unselected E. The editor accepts a plate matrix or a Well,Selected,Content CSV. It can start a blank layout from the plate dimensions and edit either the visual map or list. Selected wells must have images. The run saves the matrix and list and stores HCS well and HCS well content on the project entries.

The optional imageType setting uses a QuPath ImageType enum name, such as FLUORESCENCE or OTHER. A saved workflow supplies that type to new project images. The reader prioritizes valid OME-XML metadata, then a confirmed local per-plate XY calibration, then OME-NGFF calibration.

The optional boolean importCells defaults to false. With CI Workflow 0.1.5 or newer, enable it to import native QuPath cells from the three label masks over all Z/T planes. Connect OBJECTS to Measure Objects or another object input. Successfully checked empty masks also supply object coverage. IMAGES still forwards every selected field. The run writes cell-import.json with counts and fields missing labels.

Use `HCS_PLATE_QUALITY` with IMAGES for raw QC and OBJECTS for object metrics. It checks all acquired fields on each connected plate for unreadable data and measures the readable fields routed to the step. Results lists skipped fields and explains each metric. Valid empty cell masks contribute zero to cell counts when object QC is included.

ImageXpress Pico sources accept the experiment folder, experiment.db or a companion images-N.db path, with all referenced files kept together. The adapter opens selected fields directly. Pico sources can provide IMAGES without segmentation labels.
\nUse HCS_PLATE_QUALITY for sampled raw image QC and a plate overview report. Connect IMAGES to inspect raw data. Connect OBJECTS to include coverage for object QC on those fields. This step forwards images and writes plate-quality.html with CSV tables. Use Results to inspect plots and text.\n
