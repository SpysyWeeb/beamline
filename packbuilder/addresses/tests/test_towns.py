"""The town of an address row (its mail town, else its ZIP's, else none) and the municipality of a range's edge.

Needs the address builder's environment (numpy, osmium, shapely, pyshp: requirements.txt), because
step_build.py and geoassign.py import them. common.py makes its data folders when it is imported, so
BEAMLINE_ADDR_DATA points at a temporary folder and BEAMLINE_ADDR_INPUTS is removed before the steps are
imported; the folder is deleted at the end. Places, streets and ZIP codes are made up; the two municipalities
are squares laid out at a round-number position.

    <venv>/bin/python -B -m unittest discover -s packbuilder/addresses/tests -p "test_towns.py" -v
"""
import importlib
import os
import shutil
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parents[1]  # packbuilder/addresses
TMP = step_build = geoassign = None

# The columns of the federal address list's work table (step_nad.py), all read as text or numbers.
NAD_COLUMNS = ("OBJECTID", "AddNum_Pre", "Add_Number", "AddNum_Suf", "AddNo_Full", "St_PreMod", "St_PreDir",
               "St_PreTyp", "St_PreSep", "St_Name", "St_PosTyp", "St_PosDir", "St_PosMod", "StNam_Full", "Building",
               "Floor", "Unit", "Room", "SubAddress", "County", "Inc_Muni", "Post_City", "Uninc_Comm", "State",
               "Zip_Code", "Plus_4", "UUID", "Placement", "Addr_Type", "DateUpdate", "NAD_Source", "DataSet_ID",
               "Longitude", "Latitude")
ZIP = "99999"
TOWNSHIP = "Example Township"
MAIL_TOWN = "Exampleton"
COUSUB = "4299999999"


def setUpModule():
    global TMP, step_build, geoassign
    TMP = tempfile.mkdtemp(prefix="address-towns-test-")
    saved = {k: os.environ.get(k) for k in ("BEAMLINE_ADDR_DATA", "BEAMLINE_ADDR_INPUTS")}
    os.environ["BEAMLINE_ADDR_DATA"] = TMP
    os.environ.pop("BEAMLINE_ADDR_INPUTS", None)
    if str(HERE) not in sys.path:
        sys.path.insert(0, str(HERE))
    for name in ("common", "geoassign", "step_build"):
        sys.modules.pop(name, None)
    try:
        step_build = importlib.import_module("step_build")
        geoassign = importlib.import_module("geoassign")
    finally:
        for k, v in saved.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v


def tearDownModule():
    shutil.rmtree(TMP, ignore_errors=True)


def nad_file(name, rows):
    """A work table of the federal list with the given rows (dicts of some columns; the rest empty)."""
    path = Path(TMP) / name
    con = sqlite3.connect(path)
    con.execute(f"CREATE TABLE nad ({', '.join(NAD_COLUMNS)})")
    for i, r in enumerate(rows):
        full = {"OBJECTID": i + 1, "UUID": f"id-{i}", "AddNo_Full": str(10 + 2 * i), "StNam_Full": "Example Street",
                "Zip_Code": ZIP, "Longitude": -77.5, "Latitude": 40.5, **r}
        con.execute(f"INSERT INTO nad VALUES ({', '.join('?' * len(NAD_COLUMNS))})", [full.get(c) for c in NAD_COLUMNS])
    con.commit()
    con.close()
    return path


class MailTown(unittest.TestCase):

    def test_a_municipality_field_never_becomes_the_mail_town(self):
        rows = step_build.load_nad_rows(nad_file("muni.sqlite", [
            {"Post_City": "", "Inc_Muni": TOWNSHIP},
            {"Post_City": "Not Stated", "Inc_Muni": TOWNSHIP},
            {"Post_City": MAIL_TOWN, "Inc_Muni": TOWNSHIP}]))
        self.assertEqual([None, None, MAIL_TOWN], [r["city"] for r in rows])

    def test_the_zip_town_is_counted_from_mail_towns_only(self):
        rows = step_build.load_nad_rows(nad_file("zip.sqlite", [{"Post_City": "", "Inc_Muni": TOWNSHIP}] * 3
                                                 + [{"Post_City": MAIL_TOWN, "Inc_Muni": TOWNSHIP}] * 2))
        self.assertEqual({ZIP: MAIL_TOWN}, step_build.zip_towns(rows))

    def test_no_mail_town_means_no_town(self):
        rows = []
        cousubs = {COUSUB: (COUSUB, TOWNSHIP, TOWNSHIP, None)}
        locality = step_build.make_locality({}, cousubs, rows)
        locality(ZIP, None, None, COUSUB, "42999")   # a range of a ZIP that has no mail town
        locality(None, None, None, COUSUB, "42999")  # a row with no ZIP
        for lid, z, city, city_key, city_src, muni, muni_key, cf in rows:
            self.assertEqual((None, None, None), (city, city_key, city_src), z)
            self.assertEqual(TOWNSHIP, muni)
        locality = step_build.make_locality({ZIP: MAIL_TOWN}, cousubs, rows)
        lid = locality(ZIP, None, None, COUSUB, "42999")
        self.assertEqual((MAIL_TOWN, "zip", TOWNSHIP), (rows[lid - 1][2], rows[lid - 1][4], rows[lid - 1][5]))


class EdgeMunicipality(unittest.TestCase):
    """Two municipalities side by side, each 0.01 degrees square, sharing the border x = X0. Index 0 is the west
    one, index 1 the east one. Edges are lists of (lon, lat)."""

    X0, Y0 = -77.0, 40.5

    def setUp(self):
        import shapely
        kx = geoassign.KX
        west = shapely.box((self.X0 - 0.01) * kx, self.Y0, self.X0 * kx, self.Y0 + 0.01)
        east = shapely.box(self.X0 * kx, self.Y0, (self.X0 + 0.01) * kx, self.Y0 + 0.01)
        self.polys = [("4299900001", "West", "West Example Township", west),
                      ("4299900002", "East", "East Example Township", east)]

    def middle_vertex_in_none(self, edge):
        mid = edge[len(edge) // 2]
        self.assertEqual(-1, geoassign.assign(self.polys, [mid[0]], [mid[1]])[0], "the middle vertex lies in none")

    def test_a_border_edge_takes_the_municipality_with_most_of_its_length(self):
        y = self.Y0 + 0.005
        # 40 m in the west one, the middle vertex on the border, 160 m in the east one
        edge = [(self.X0 - 0.0004, y), (self.X0, y), (self.X0 + 0.0016, y)]
        self.middle_vertex_in_none(edge)
        # the mirror image: most of its length in the west one
        mirror = [(self.X0 + 0.0004, y), (self.X0, y), (self.X0 - 0.0016, y)]
        self.middle_vertex_in_none(mirror)
        self.assertEqual([1, 0], list(geoassign.assign_lines(self.polys, [edge, mirror])))

    def test_an_edge_outside_takes_the_nearest_within_200_m(self):
        y = self.Y0 + 0.01 + 150 / geoassign.M_PER_DEG  # 150 m north of the west one
        edge = [(self.X0 - 0.004, y), (self.X0 - 0.003, y), (self.X0 - 0.002, y)]
        self.middle_vertex_in_none(edge)
        self.assertEqual([0], list(geoassign.assign_lines(self.polys, [edge])))

    def test_an_edge_far_from_any_stays_without(self):
        y = self.Y0 + 0.01 + 250 / geoassign.M_PER_DEG  # 250 m north of both
        edge = [(self.X0 - 0.001, y), (self.X0, y), (self.X0 + 0.001, y)]
        self.middle_vertex_in_none(edge)
        self.assertEqual([-1], list(geoassign.assign_lines(self.polys, [edge])))


if __name__ == "__main__":
    unittest.main()
