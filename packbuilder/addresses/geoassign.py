"""Build-time spatial helpers: county / county-subdivision assignment and nearest-edge
queries with shapely (BSD-3). Coordinates are degrees; distances use a local
equirectangular projection (x = lon * KX, KX = cos of the state's middle latitude from the
state table, common.py; 41 deg for PA), good to a few percent in PA.
"""
from __future__ import annotations

import numpy as np
import shapefile  # pyshp
import shapely
from shapely.geometry import shape

from common import KX, SOURCES, dl_file

M_PER_DEG = 111_320.0
LINE_NEAREST_M = 200.0  # assign_lines: an edge in no polygon takes the nearest one within this distance


def to_xy(lon, lat):
    return np.asarray(lon, dtype="f8") * KX, np.asarray(lat, dtype="f8")


def load_counties():
    """[(fips5, name, aland_m2, polygon_xy)] for the state's counties (cartographic boundary 1:500k)."""
    r = shapefile.Reader(str(dl_file("cb_2025_us_county_500k.zip")))
    fields = [f[0] for f in r.fields[1:]]
    out = []
    for sr in r.iterShapeRecords():
        rec = dict(zip(fields, sr.record))
        if rec["STATEFP"] != SOURCES["state"]["fips"]:
            continue
        geom = shapely.transform(shape(sr.shape.__geo_interface__), lambda c: c * np.array([KX, 1.0]))
        out.append((rec["GEOID"], rec["NAME"], int(rec["ALAND"]), geom))
    return out


def load_cousubs():
    """[(geoid, name, namelsad, polygon_xy)] for the state's county subdivisions."""
    r = shapefile.Reader(str(dl_file(f"tl_2026_{SOURCES['state']['fips']}_cousub.zip")))
    fields = [f[0] for f in r.fields[1:]]
    out = []
    for sr in r.iterShapeRecords():
        rec = dict(zip(fields, sr.record))
        if rec["COUSUBFP"] == "00000":  # undefined/water
            continue
        geom = shapely.transform(shape(sr.shape.__geo_interface__), lambda c: c * np.array([KX, 1.0]))
        out.append((rec["GEOID"], rec["NAME"], rec["NAMELSAD"], geom))
    return out


def assign(polys, lon, lat):
    """Index into polys (list of tuples whose last item is a polygon) for each point, -1 if none."""
    x, y = to_xy(lon, lat)
    pts = shapely.points(x, y)
    tree = shapely.STRtree([p[-1] for p in polys])
    pi, gi = tree.query(pts, predicate="within")
    res = np.full(len(pts), -1, dtype=np.int64)
    res[pi] = gi  # a point on a shared border is within neither: -1
    return res


def assign_lines(polys, lines):
    """Index into polys for each line (one list of (lon, lat) per line), -1 if none: the polygon that holds the
    largest share of the line's length; with none, the nearest within LINE_NEAREST_M metres. For a street edge whose
    middle vertex lies in no polygon (on a shared border, `assign` finds none)."""
    res = np.full(len(lines), -1, dtype=np.int64)
    if not len(lines):
        return res
    geoms = np.array([shapely.LineString(np.column_stack(to_xy([p[0] for p in ln], [p[1] for p in ln])))
                      for ln in lines], dtype=object)
    shapes = np.array([p[-1] for p in polys], dtype=object)
    tree = shapely.STRtree(shapes)
    li, pi = tree.query(geoms, predicate="intersects")
    if len(li):
        inside = shapely.length(shapely.intersection(geoms[li], shapes[pi]))
        order = np.lexsort((-inside, li))  # per line, the longest share first
        first = np.ones(len(order), dtype=bool)
        first[1:] = li[order][1:] != li[order][:-1]
        best = order[first & (inside[order] > 0)]
        res[li[best]] = pi[best]
    rest = np.flatnonzero(res < 0)
    if len(rest):
        ri, pi = tree.query_nearest(geoms[rest], max_distance=LINE_NEAREST_M / M_PER_DEG, all_matches=False)
        res[rest[ri]] = pi
    return res
