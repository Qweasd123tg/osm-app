# /// script
# requires-python = ">=3.10"
# dependencies = ["shapely==2.1.2"]
# ///
"""Rebuild the Neva polygon with 'uv run --offline tools/prepare_neva.py neva.json'.

Save the following Overpass query result locally as neva.json:
[out:json][timeout:30];rel(2599821);out geom;

https://www.openstreetmap.org/relation/2599821
© OpenStreetMap contributors, ODbL 1.0 https://www.openstreetmap.org/copyright
"""

import argparse
import hashlib
import json
from pathlib import Path
import struct

import shapely

OUTPUT = Path(__file__).resolve().parents[1] / "app/src/main/assets/vendor/neva.gpb"
# OSM base 2026-12-12T00:27:34Z. Ignore Overpass metadata and member ordering.
MEMBERS_SHA256 = "243862ecf6507bfb7b2f3d49c352bf9866fa50897c82c3cdff944323960544e2"


def polygonize(members, role):
    ways = [
        shapely.LineString([(p["lon"], p["lat"]) for p in m["geometry"]])
        for m in members if m["role"] == role
    ]
    polygons, cuts, dangles, invalid = shapely.polygonize_full(ways)
    if polygons.is_empty or not all(g.is_empty for g in (cuts, dangles, invalid)):
        raise ValueError(f"Incomplete or invalid Neva {role} rings")
    return shapely.union_all(polygons.geoms)


def prepare(data):
    relation, = json.loads(data)["elements"]
    if relation["type"] != "relation" or relation["id"] != 2599821:
        raise ValueError("Expected OSM relation 2599821")
    members = sorted(relation["members"], key=lambda m: (m["role"], m["ref"]))
    canonical = json.dumps(members, sort_keys=True, separators=(",", ":")).encode()
    if hashlib.sha256(canonical).hexdigest() != MEMBERS_SHA256:
        raise ValueError("Unexpected Neva member checksum")

    river = polygonize(members, "outer").difference(polygonize(members, "inner"))
    bounds = shapely.box(30.042, 59.796, 30.630, 60.071)
    river = shapely.intersection(river, bounds, grid_size=0.0000001)
    river = shapely.orient_polygons(shapely.normalize(river))
    if not isinstance(river, shapely.Polygon) or not river.is_valid or not bounds.covers(river):
        raise ValueError("Invalid or out-of-bounds Neva polygon")
    water = [(30.31686, 59.94566), (30.32760, 59.94862), (30.34953, 59.95200)]
    land = [(30.306, 59.944), (30.317, 59.950)]  # Vasilievsky and Zayachy islands
    if not all(river.contains(shapely.Point(p)) for p in water) or any(
        river.covers(shapely.Point(p)) for p in land
    ):
        raise ValueError("Unexpected Neva shoreline")

    # GeoPackageBinary v0, little-endian WGS84, no envelope, followed by XY WKB.
    header = struct.pack("<2sBBi", b"GP", 0, 1, 4326)
    return header + shapely.to_wkb(river, byte_order=1, output_dimension=2)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    blob = prepare(parser.parse_args().source.read_bytes())
    OUTPUT.write_bytes(blob)
    print(f"{OUTPUT} ({len(blob)} bytes, SHA256 {hashlib.sha256(blob).hexdigest()})")
