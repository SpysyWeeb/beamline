"""The state's word at the end of a typed text: 'pizza akron ohio' is pizza in Akron, 'pizza new york' keeps its words;
and a name with a connecting word inside ('Mill-on-River'), with that word and without.

    python packbuilder/search/tests/test_state_words.py

The cases are state_words.json beside this file; the app's StateWordsTest.kt reads the same file. Made-up search
files, one for each state; standard library only.
"""
import json
import os
import sqlite3
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import normalize  # noqa: E402
import query  # noqa: E402

with open(os.path.join(HERE, "state_words.json"), encoding="utf-8") as f:
    DOC = json.load(f)
AT = (41.0, -80.0)


def pack(path: str, s: dict) -> None:
    """The search file of one state of state_words.json; every entry is at one point, but for a poi with its own."""
    db = sqlite3.connect(path)
    for sql in DOC["schema"]:
        db.execute(sql)
    db.execute("INSERT INTO meta VALUES ('schema_version', '1')")
    db.executemany("INSERT INTO meta VALUES (?, ?)", [(k, s[k]) for k in ("state", "state_name") if s[k]])
    for i, t in enumerate(s["terms"], 1):
        db.execute("INSERT INTO category VALUES (?, ?, ?)", (i, t, t))
        db.execute("INSERT INTO category_term VALUES (?, ?, 1.0)", (t, i))
    for i, b in enumerate(s["brands"], 1):
        db.execute("INSERT INTO brand VALUES (?, NULL, ?, 50)", (i, b))
        db.execute("INSERT INTO brand_alias VALUES (?, ?, 50)", (normalize.key(b), i))
    town = {name: i for i, (name, _) in enumerate(s["places"], 1)}
    rows = [(1, n, t, town[n], None, None) for n, t in s["places"]] + [(2, n, "residential", None, None, None) for n in s["streets"]] + \
           [(3, n, c, town.get(place), *more, *[None] * (2 - len(more))) for n, c, place, *more in s["pois"]]
    for i, (kind, name, typ, muni, at, other) in enumerate(rows, 1):
        key, alt, at = normalize.key(name), other and normalize.key(other), at or AT
        db.execute("INSERT INTO entry VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0.5, ?, NULL, NULL, '')", (i, kind, name, key, alt, typ, *at, muni))
        db.execute("INSERT INTO entry_fts(rowid, names) VALUES (?, ?)", (i, f"{key} {alt or ''}"))
        db.execute("INSERT INTO entry_rtree VALUES (?, ?, ?, ?, ?)", (i, at[0], at[0], at[1], at[1]))
        if kind == 3 and typ:
            db.execute("INSERT INTO poi_cat VALUES (?, ?)", (s["terms"].index(typ) + 1, i))
    db.commit()
    db.close()


class StateWordsTest(unittest.TestCase):
    def each_state(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            for i, s in enumerate(DOC["states"]):
                path = os.path.join(d, f"{i}.sqlite")
                pack(path, s)
                e = query.SearchEngine(path)
                try:
                    yield s, e
                finally:
                    e.db.close()

    def test_the_words_left_and_whether_the_state_was_named(self):
        for s, e in self.each_state():
            for text, words, dropped, own in s["cases"]:
                with self.subTest(state=s["state"], text=text):
                    p = e.parse(text)
                    self.assertEqual((words, dropped, own), (p["tokens"], p["state_dropped"], p.get("own_state")))

    def test_the_answer_says_it_too(self):
        for s, e in self.each_state():
            for text, own, what, place, *titles in s.get("answers", []):
                with self.subTest(state=s["state"], text=text):
                    r = e.search(text, *AT)
                    named = [x["match"] for x in r["parse"] if x["as"] == "place"]
                    self.assertEqual((own, what, place, titles),
                                     (r.get("own_state"), r.get("what"), named[0] if named else None,
                                      [x["title"] for x in r["results"][:len(titles)]]))

    def test_a_state_s_word_is_looked_up_once_while_the_file_is_open(self):
        for s, e in self.each_state():
            if s["state_name"] != "Ohio":
                continue
            looked_up, lookup = [], e.place_lookup
            e.place_lookup = lambda key, *a, **k: looked_up.append(key) or lookup(key, *a, **k)
            for text in ("pizza exampleton ohio", "delaware ohio", "pizza exampleton oh", "delaware oh"):
                self.assertTrue(e.search(text, *AT)["own_state"], text)
            self.assertEqual({"ohio": 1, "oh": 1}, {w: looked_up.count(w) for w in ("ohio", "oh")})

    def test_one_search_asks_once_what_stands_before_the_state_s_word(self):
        for s, e in self.each_state():
            if s["state_name"] != "Ohio":
                continue
            # with the streets' lines a search reads its text twice, the first time for two streets that meet
            e.has_lines, e.street_lines = True, lambda eid: []
            looked_up, lookup = [], e.place_lookup
            e.place_lookup = lambda key, *a, **k: looked_up.append((key, *a)) or lookup(key, *a, **k)
            read, holding = [], e._names_holding
            e._names_holding = lambda words: read.append(tuple(words)) or holding(words)
            self.assertTrue(e.search("quokka chapel ohio", *AT)["own_state"])
            # this question names no position; the search's own lookups of a place do
            self.assertEqual([("ohio",), ("quokka chapel",), ("chapel",)], [x for x in looked_up if len(x) == 1])
            self.assertEqual([("quokka", "chapel", "ohio")], read)

    def test_only_another_name_of_a_place_is_looked_for_among_all_the_entries(self):
        """The step that reads every entry with a word ('street') runs only for the key of a place's other name, and
        what those names are is read once, at the first lookup that needs it."""
        ohio = next(s for s in DOC["states"] if s["state_name"] == "Ohio")
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            path = os.path.join(d, "ohio.sqlite")
            pack(path, {**ohio, "streets": [f"{n} Wombat Street" for n in ("First", "Second", "Third")]})
            db = sqlite3.connect(path)
            # the second place has the words of the first one's other name, but not that name
            for eid, kind, name, others in ((901, 1, "Quokkaburg", "bilby hill|numbatville"), (902, 1, "Wombatburg", "hill bilby"),
                                            (903, 2, "Dingo Road", "dingo trail")):
                db.execute("INSERT INTO entry VALUES (?, ?, ?, ?, ?, 'hamlet', ?, ?, 0.5, NULL, NULL, NULL, '')",
                           (eid, kind, name, normalize.key(name), others, *AT))
                db.execute("INSERT INTO entry_fts(rowid, names) VALUES (?, ?)", (eid, normalize.key(name) + " " + others.replace("|", " ")))
            db.commit()
            db.close()
            asked, connect = [], sqlite3.connect

            def listening(*a, **k):
                db = connect(*a, **k)
                db.set_trace_callback(asked.append)
                return db
            with mock.patch.object(query.sqlite3, "connect", listening):
                e = query.SearchEngine(path)
            try:
                def count(words):
                    return sum(words in sql for sql in asked)
                self.assertEqual(0, count("alt_keys IS NOT NULL"), "not read when the file is opened")
                self.assertEqual("Exampleton", e.place_lookup("exampleton")[0][query.R_NAME])
                self.assertEqual(0, count("alt_keys IS NOT NULL"), "not read for a place found by its name")
                # 'dingo trail' is another name of a street, 'hill' a part of a place's other name
                for key in ("street", "wombat street", "dingo trail", "hill", ""):
                    self.assertEqual([], e.place_lookup(key), key)
                self.assertEqual(0, count("entry_fts MATCH"), "no lookup of these reads the entries with the word")
                for n, key in enumerate(("bilby hill", "numbatville"), 1):
                    self.assertEqual(["Quokkaburg"], [r[query.R_NAME] for r in e.place_lookup(key)], key)
                    self.assertEqual(n, count("entry_fts MATCH"))
                self.assertEqual(1, count("alt_keys IS NOT NULL"), "the places' other names are read once")
                self.assertTrue(e.search("pizza numbatville ohio", *AT)["own_state"])
            finally:
                e.db.close()


if __name__ == "__main__":
    unittest.main()
