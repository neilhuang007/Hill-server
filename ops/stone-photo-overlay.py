"""Label surveyed stone positions in a screenshot. Requires Pillow and numpy."""
import argparse
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

CATALOG = Path(__file__).resolve().parents[1] / "src/main/resources/campus-stone-sites.tsv"


def transform(anchors):
    matrix, target = [], []
    for u, v, x, y in anchors:
        matrix.extend(([u, v, 1, 0, 0, 0, -x*u, -x*v],
                       [0, 0, 0, u, v, 1, -y*u, -y*v]))
        target.extend((x, y))
    try:
        return np.append(np.linalg.solve(matrix, target), 1).reshape(3, 3)
    except np.linalg.LinAlgError as error:
        raise ValueError("Use four distinct landmarks on the same face with no three in a line.") from error


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("site", type=int)
    parser.add_argument("photo", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--anchor", action="append", required=True, nargs=4, type=float,
                        metavar=("WORLD_U", "WORLD_V", "PIXEL_X", "PIXEL_Y"),
                        help="One known corner on the plane. Floor: X,Z. North/south wall: X,Y. East/west wall: Z,Y.")
    args = parser.parse_args()
    rows = CATALOG.read_text(encoding="ascii").splitlines()
    if not 0 <= args.site < len(rows) or len(args.anchor) != 4:
        parser.error("Choose a catalogued site and exactly four anchors.")
    if args.output.resolve() == args.photo.resolve() or args.output.exists():
        parser.error("Choose a new output file to preserve the original.")
    cx, cz, sy, face, _, _, cells = rows[args.site].split()
    origin_u = 16 * int(cz if face in "EW" else cx)
    origin_v = 16 * int(cz if face == "U" else sy)
    project = transform(args.anchor)
    with Image.open(args.photo) as photo:
        image = photo.convert("RGB")
    draw = ImageDraw.Draw(image)
    for i, cell in enumerate(bytes.fromhex(cells)):
        x, y, depth = project @ [origin_u + cell % 16 + .5, origin_v + cell // 16 + .5, 1]
        if abs(depth) < 1e-9:
            continue
        x, y = x/depth, y/depth
        if 0 <= x < image.width and 0 <= y < image.height:
            draw.ellipse((x-2, y-2, x+2, y+2), outline="white")
            draw.text((x+3, y+2), f"{'ABCDEF'[i//4]}{i%4}", fill="white", stroke_width=2, stroke_fill="black")
    image.save(args.output)


if __name__ == "__main__":
    main()
