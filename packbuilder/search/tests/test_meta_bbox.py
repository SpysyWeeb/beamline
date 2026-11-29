"""The pack's meta bbox (audit F56): exactly four finite numbers, else no bbox (out_of_coverage unknown).

    python packbuilder/search/tests/test_meta_bbox.py

A made-up pack file with only the tables query.SearchEngine reads when it opens; standard library only.
"""
import os
import sqlite3
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import query  # noqa: E402


def pack(path: str, bbox):
    db = sqlite3.connect(path)
    db.executescript("""
        CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
        CREATE TABLE category(id INTEGER PRIMARY KEY, code TEXT, label TEXT);
        CREATE TABLE street(entry_id INTEGER PRIMARY KEY, addr_key TEXT);
    """)
    db.execute("INSERT INTO meta VALUES ('schema_version', '1')")
    if bbox is not None:
        db.execute("INSERT INTO meta VALUES ('bbox', ?)", (bbox,))
    db.commit()
    db.close()


class MetaBboxTest(unittest.TestCase):
    def test_a_short_or_broken_bbox_is_no_bbox(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            for i, bad in enumerate(["41.4,41.6,-77.7", "41.4,41.6,-77.7,-77.5,0", "41.4,41.6,-77.7,east",
                                     "41.4,nan,-77.7,-77.5", "41.4,41.6,-77.7,inf", ""]):
                p = os.path.join(d, f"{i}.sqlite")
                pack(p, bad)
                e = query.SearchEngine(p)   # a word in the bbox: today the open fails
                self.assertIsNone(e.bbox, bad)
                self.assertIsNone(e.out_of_coverage((41.5, -77.6)), bad)   # a 3-number bbox: today ValueError
                e.db.close()
            p = os.path.join(d, "ok.sqlite")
            pack(p, " 41.4, 41.6 ,-77.7,-77.5")
            e = query.SearchEngine(p)
            self.assertEqual((41.4, 41.6, -77.7, -77.5), e.bbox)
            self.assertFalse(e.out_of_coverage((41.5, -77.6)))
            self.assertTrue(e.out_of_coverage((40.0, -75.0)))
            e.db.close()
        self.assertIsNone(query.parse_bbox(None))
        self.assertEqual((1.0, 2.0, 3.0, 4.0), query.parse_bbox("1,2,3,4"))


if __name__ == "__main__":
    unittest.main()
