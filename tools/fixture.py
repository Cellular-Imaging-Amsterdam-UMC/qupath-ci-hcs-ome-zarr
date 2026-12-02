"""Create a tiny OME-Zarr 0.4 plate for the workflow test."""
import json
from pathlib import Path
import struct
import sys


def metadata(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding="utf-8")


def group(path, attributes=None):
    metadata(path / ".zgroup", {"zarr_format": 2})
    if attributes is not None:
        metadata(path / ".zattrs", attributes)


axes = [
    {"name": "t", "type": "time", "unit": "second"},
    {"name": "c", "type": "channel"},
    {"name": "z", "type": "space", "unit": "micrometer"},
    {"name": "y", "type": "space", "unit": "micrometer"},
    {"name": "x", "type": "space", "unit": "micrometer"},
]
shape = [2, 1, 2, 24, 32]
scale = [{"type": "scale", "scale": [5, 1, 2, 0.5, 0.5]}]
multiscales = [{"version": "0.4", "axes": axes,
                "datasets": [{"path": "0", "coordinateTransformations": scale}]}]


def pixels(path, dtype, code, values):
    metadata(path / ".zarray", {
        "zarr_format": 2, "shape": shape, "chunks": shape, "dtype": dtype,
        "compressor": None, "fill_value": 0, "filters": None, "order": "C",
        "dimension_separator": ".",
    })
    (path / "0.0.0.0.0").write_bytes(struct.pack(f"<{len(values)}{code}", *values))


def masks():
    cell_plane, nucleus_plane, cytoplasm_plane = [], [], []
    for y in range(shape[-2]):
        for x in range(shape[-1]):
            cell = 3 if 3 <= x < 11 and 3 <= y < 12 else 4 if 18 <= x < 27 and 10 <= y < 20 else 0
            nucleus = 30 if 5 <= x < 8 and 5 <= y < 8 else 40 if 21 <= x < 24 and 13 <= y < 16 else 0
            cell_plane.append(cell)
            nucleus_plane.append(nucleus)
            cytoplasm_plane.append(cell if not nucleus else 0)
    return cell_plane, nucleus_plane, cytoplasm_plane


def image(path, labeled):
    group(path, {"multiscales": multiscales,
                 "omero": {"channels": [{"label": "dapi", "color": "5055FF"}]}})
    planes = shape[0] * shape[2]
    pixels(path / "0", "<u2", "H", [x + 2 * y for y in range(shape[-2]) for x in range(shape[-1])] * planes)
    if labeled:
        names = ["labels_cells", "labels_nuclei", "labels_cytoplasm"]
        group(path / "labels", {"labels": names})
        for name, mask in zip(names, masks(), strict=True):
            target = path / "labels" / name
            group(target, {"multiscales": multiscales, "image-label": {"source": {"image": "../../"}, "version": "0.4"}})
            pixels(target / "0", "<u4", "I", mask * planes)


root = Path(sys.argv[1])
wells = [("A", "1", [True]), ("B", "1", [True, False]), ("B", "2", [True])]
group(root, {"plate": {"version": "0.4", "name": "Workflow fixture",
                       "rows": [{"name": "A"}, {"name": "B"}],
                       "columns": [{"name": "1"}, {"name": "2"}],
                       "wells": [{"path": f"{row}/{col}", "rowIndex": int(row == "B"), "columnIndex": int(col) - 1}
                                 for row, col, _ in wells]}})
for row, column, availability in wells:
    group(root / row)
    well = root / row / column
    group(well, {"well": {"version": "0.4", "images": [{"path": str(i)} for i in range(len(availability))]}})
    for i, labeled in enumerate(availability):
        image(well / str(i), labeled)
