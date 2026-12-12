# /// script
# requires-python = ">=3.10"
# dependencies = ["shapely==2.1.2"]
# ///
"""Rebuild the offline world overview with 'uv run tools/prepare_world_land.py'.

Natural Earth 1:110m physical land, public domain.
https://www.naturalearthdata.com/about/terms-of-use/
"""

import hashlib
import json
from pathlib import Path
from urllib.request import urlopen

import shapely

SOURCE = "https://raw.githubusercontent.com/nvkelso/natural-earth-vector/v5.1.2/geojson/ne_110m_land.geojson"
SHA256 = "9e0729ee253ca7d7a5c4ae9395fb1902264c5377c52e224d13dd85010e2835d9"
OUTPUT = Path(__file__).resolve().parents[1] / "app/src/main/assets/vendor/world-land.geojson"
LAT_LIMIT = 85.051128  # Inside Web Mercator, at the source's six decimal places.


def prepare(data):
    if hashlib.sha256(data).hexdigest() != SHA256:
        raise ValueError("Unexpected Natural Earth source checksum")

    # Repair a tiny backtracking spike off western Canada. Clip Antarctica
    # geometrically so the coastline can meet the southern edge in two parts.
    polygons = shapely.from_geojson(data).geoms
    land = shapely.make_valid(shapely.MultiPolygon(polygons), method="structure")
    bounds = shapely.box(-180, -LAT_LIMIT, 180, LAT_LIMIT)
    land = shapely.intersection(land, bounds, grid_size=0.000001)
    # Intersecting the box may also return zero-area seam lines.
    land = shapely.MultiPolygon([g for g in land.geoms if isinstance(g, shapely.Polygon)])
    # Subdivide the long closing edge along the southern map limit.
    land = shapely.orient_polygons(shapely.normalize(land.segmentize(90)))
    if not land.is_valid or not bounds.covers(land):
        raise ValueError("Invalid or out-of-bounds land geometry")

    return {
        "type": "FeatureCollection",
        "features": [
            {"type": "Feature", "properties": {}, "geometry": polygon.__geo_interface__}
            for polygon in land.geoms
        ],
    }


if __name__ == "__main__":
    with urlopen(SOURCE, timeout=60) as response:
        collection = prepare(response.read())
    OUTPUT.write_text(json.dumps(collection, separators=(",", ":"), allow_nan=False) + "\n", encoding="utf-8")
    print(f"{OUTPUT} ({OUTPUT.stat().st_size} bytes)")
