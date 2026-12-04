"""finish_pack.finish() on a made-up PMTiles file with an outline: the header bounds become the outline's
box and the centre the middle of its largest part. Needs the `pmtiles` package (packbuilder/map/
requirements.txt); where it cannot be imported the test is skipped.

    python3 -m unittest discover -s packbuilder/map/tests
"""
import gzip
import json
import sys
import tempfile
import unittest
from pathlib import Path

MAP_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(MAP_DIR))

try:
    from pmtiles.reader import MmapSource, Reader
    from pmtiles.tile import Compression, TileType, zxy_to_tileid
    from pmtiles.writer import Writer
except ImportError:
    Writer = None


@unittest.skipIf(Writer is None, "the pmtiles package cannot be imported here (packbuilder/map/requirements.txt)")
class FinishTest(unittest.TestCase):

    def test_header_bounds_and_centre_come_from_the_outline(self):
        import finish_pack
        with tempfile.TemporaryDirectory() as d:
            src, out, clip = Path(d) / "raw.pmtiles", Path(d) / "pack.pmtiles", Path(d) / "outline.geojson"
            with open(src, "wb") as f:
                w = Writer(f)
                w.write_tile(zxy_to_tileid(0, 0, 0), gzip.compress(b"", mtime=0))
                w.finalize({"tile_type": TileType.MVT, "tile_compression": Compression.GZIP,
                            "min_zoom": 0, "max_zoom": 14,
                            "min_lon_e7": -1800000000, "min_lat_e7": -850000000,
                            "max_lon_e7": 1800000000, "max_lat_e7": 850000000,
                            "center_zoom": 0, "center_lon_e7": 0, "center_lat_e7": 0}, {"vector_layers": []})
            # two parts: a large one and a small island south-east of it
            large = [[-80.5, 39.7], [-74.7, 39.7], [-74.7, 42.5], [-80.5, 42.5], [-80.5, 39.7]]
            island = [[-74.2, 39.0], [-74.0, 39.0], [-74.0, 39.2], [-74.2, 39.0]]
            clip.write_text(json.dumps({"type": "FeatureCollection", "features": [{
                "type": "Feature", "properties": {},
                "geometry": {"type": "MultiPolygon", "coordinates": [[large], [island]]}}]}))

            rec = finish_pack.finish(src, out, clip, force=True)

            with open(out, "rb") as f:
                h = Reader(MmapSource(f)).header()
        bounds = [h[k] / 1e7 for k in ("min_lon_e7", "min_lat_e7", "max_lon_e7", "max_lat_e7")]
        for got, want in zip(bounds, [-80.5, 39.0, -74.0, 42.5]):
            self.assertAlmostEqual(want, got, places=6)
        self.assertAlmostEqual(-77.6, h["center_lon_e7"] / 1e7, places=6)
        self.assertAlmostEqual(41.1, h["center_lat_e7"] / 1e7, places=6)
        self.assertEqual([-80.5, 39.0, -74.0, 42.5], rec["clip_bbox"])
        self.assertEqual(1, h["addressed_tiles_count"])


if __name__ == "__main__":
    unittest.main()
