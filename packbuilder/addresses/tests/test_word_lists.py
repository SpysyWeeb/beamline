"""The two word lists that the app and the maps share are as they were released.

The maps are made with these lists and the app has its own copy. The fingerprint (key_fingerprint.py)
does not notice every new word: the app then spells a street in another way than the maps on the phone,
and does not find it. This test reports every change. Standard library only:

    python3 -m unittest discover -s packbuilder/addresses/tests -p "test_word_lists.py" -v
"""
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "packbuilder" / "addresses"))
from key_fingerprint import lf_sha256  # noqa: E402

# SHA-256 with LF line ends. A new table gets its own line here when it is released.
RELEASED = {
    "packbuilder/addresses/addrlib/us_street_norm.json":
        "07793bc384e30797a56790a270ddc393479579637046fdac2d6cdb76b8db64a5",
    "packbuilder/search/abbreviations.json":
        "928c43827f6f1bd444c0da240412d3ae66fdf1b56ad3612cf75c044128fcfeb8",
}

WHAT_TO_DO = """{name} has changed.
A released word list is not edited: the maps on the phones were made with it.
Put the new words into a new table beside it, for the next pack version.
If they cannot wait, a person decides, and knows that a few addresses are missed until new maps are there. Then:
- keep "version" in us_street_norm.json, and check that key_fingerprint.py prints the same value as before the
  change: if one of the two differs, search is off wherever the app and the maps do not have the same list;
- know that neither of the two covers abbreviations.json (the names of streets and places): after a change there
  the app can miss such names, and nothing says so;
- put the new value into RELEASED in this test: {sha}"""


def problem(root: Path, name: str) -> str | None:
    """What to do about a list that is not the released one; None when it is."""
    sha = lf_sha256(root / name)
    return None if sha == RELEASED[name] else WHAT_TO_DO.format(name=name, sha=sha)


class WordLists(unittest.TestCase):
    def test_the_lists_are_as_released(self):
        for name in RELEASED:
            with self.subTest(name):
                why = problem(REPO, name)
                if why:
                    self.fail(why)

    def test_a_new_word_is_reported_and_other_line_ends_are_not(self):
        for name, old, new in (
                ("packbuilder/addresses/addrlib/us_street_norm.json", b'"aly":  [', b'"aly":  ["zorv", '),
                ("packbuilder/search/abbreviations.json", b'"rd": "road",', b'"rd": "road", "zorv": "road",')):
            with self.subTest(name), tempfile.TemporaryDirectory() as folder:
                copy = Path(folder) / name
                copy.parent.mkdir(parents=True)
                data = (REPO / name).read_bytes().replace(b"\r\n", b"\n")
                copy.write_bytes(data.replace(b"\n", b"\r\n"))
                self.assertEqual(lf_sha256(copy), lf_sha256(REPO / name))
                self.assertIn(old, data)
                copy.write_bytes(data.replace(old, new))
                self.assertIn("A released word list is not edited", problem(Path(folder), name) or "nothing")


if __name__ == "__main__":
    unittest.main()
