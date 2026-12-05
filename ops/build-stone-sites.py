"""Select flat, exposed stone faces from the authored campus. Requires numpy and nbtlib."""
import argparse
import io
import zlib
from pathlib import Path

import nbtlib
import numpy as np

# First choice is a change in weathering of the same masonry.
MATERIALS = ["stone_bricks", "deepslate_tiles", "deepslate_bricks", "cobblestone",
             "stone", "andesite", "polished_andesite", "smooth_stone", "tuff_bricks", "granite",
             "polished_tuff_slab", "smooth_stone_slab", "stone_slab", "stone_brick_slab"]
NAMES = {"minecraft:" + name: i + 2 for i, name in enumerate(MATERIALS)}
NAMES.update({"minecraft:air": 1, "minecraft:cave_air": 1})
CELLS = np.arange(4096, dtype=np.intp)
FACES = "UNSEW"


def sections(root):
    result = {}
    for section in root["sections"]:
        states = section.get("block_states")
        if states is None:
            continue
        palette = [NAMES.get(str(entry["Name"]), 0) if not str(entry["Name"]).endswith("_slab")
                   or dict(entry.get("Properties", {})) == {"type": "bottom", "waterlogged": "false"} else 0
                   for entry in states["palette"]]
        if len(palette) == 1:
            values = np.full((16, 16, 16), palette[0], np.uint8)
        else:
            bits = max(4, (len(palette) - 1).bit_length())
            per = 64 // bits
            words = np.asarray(states["data"], dtype=np.uint64)
            indexes = (words[CELLS // per] >> ((CELLS % per) * bits).astype(np.uint64)) & ((1 << bits) - 1)
            values = np.array(palette, dtype=np.uint8)[indexes].reshape(16, 16, 16)
        result[int(section["Y"])] = values
    return result


def sites(root):
    parts = sections(root)
    cx, cz = int(root["xPos"]), int(root["zPos"])
    candidates = {}
    for sy, blocks in parts.items():
        if sy < 2 or not (blocks >= 2).any():
            continue
        # Faces and their next two cells must stay inside the chunk and section.
        # Plane coordinates are z,x for a floor, y,x or y,z for a wall.
        for face, axis, step in zip(FACES, (0, 1, 1, 2, 2), (1, -1, 1, 1, -1)):
            planes = np.moveaxis(blocks, axis, 0)
            start = 0 if step == 1 else 2
            eligible = np.where((planes[start+step:start+step+14] == 1) &
                                (planes[start+2*step:start+2*step+14] == 1),
                                planes[start:start+14], 0)
            for p in np.flatnonzero((eligible >= 2).sum(axis=(1, 2)) >= 24):
                plane = eligible[p]
                hist = np.bincount(plane.ravel(), minlength=len(MATERIALS)+2)
                for material in np.flatnonzero(hist[2:] >= 24):
                    if MATERIALS[material].endswith("_slab") and face != "U":
                        continue
                    positions = np.flatnonzero(plane.ravel() == material + 2)
                    # Prefer a broad planar face, high above ground, with natural weathering.
                    layer = int(p) + start
                    height = sy * 16 + (layer if face == "U" else int(np.median(positions // 16)))
                    score = (int(material < 3), min(80, len(positions)), height)
                    group = face
                    if group in candidates and candidates[group][0] >= score:
                        continue
                    selected = positions[np.linspace(0, len(positions)-1, 24, dtype=int)]
                    candidates[group] = (score, (cx, cz, sy, face, layer, MATERIALS[material],
                                                 "".join(f"{n:02x}" for n in selected)))
    return [row for _, row in candidates.values()]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("region", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    rows = []
    for file in sorted(args.region.glob("r.*.*.mca")):
        data = file.read_bytes()
        for i in range(1024):
            offset = int.from_bytes(data[i*4:i*4+3], "big") * 4096
            if not offset:
                continue
            length = int.from_bytes(data[offset:offset+4], "big")
            compression = data[offset+4]
            raw = data[offset+5:offset+4+length]
            if compression in (1, 2):
                raw = zlib.decompress(raw, 31 if compression == 1 else 15)
            elif compression != 3:
                raise ValueError(f"Unsupported template compression in {file}")
            rows.extend(sites(nbtlib.File.parse(io.BytesIO(raw))))
    args.output.write_text("".join("\t".join(map(str, row)) + "\n" for row in sorted(rows)), encoding="ascii")
    print(f"{len(rows)} surveyed stone faces in {len({r[:2] for r in rows})} chunks")


if __name__ == "__main__":
    main()
