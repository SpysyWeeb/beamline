"""Step: fetch extra open address-point sources listed in sources.json "extra_point_sources".

    python packbuilder/addresses/step_extra.py [--force]

Today one source qualifies: the City of Scranton's 911 address layer (covers all of
Lackawanna County), dedicated to the public domain (PDDL). Only address fields are
requested (house number, street parts, unit, municipality, ZIP, position); the layer
also carries owner names and phone fields, which are never fetched.
Output: data/addresses/work/extra_pa.sqlite  table extra(source, src_id, hn, street, unit, city, zip, lon, lat)

The step stops when a source lists no rows or delivers clearly fewer than it lists (check_rows). The files of
an earlier run are replaced only at the end, when every source is there; until then the new ones are <name>.part.

A state with no source of its own (every state but Pennsylvania today) skips the step: it prints one
line and writes nothing; the build step reads the extra points only when the file exists.
"""
from __future__ import annotations

import json
import sqlite3
import time
import urllib.parse
import urllib.request

from common import DL, SOURCES, STATE_KEY, USER_AGENT, WORK, Step, file_mb

UA = USER_AGENT
MIN_ROWS_RATIO = 0.99  # not 1: a live layer can be edited between its id list and its pages


def call(url, params, retries=6):
    data = urllib.parse.urlencode({**params, "f": "json"}).encode()
    for attempt in range(retries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url + "/query", data=data, headers=UA),
                                        timeout=300) as r:
                d = json.loads(r.read())
            if "error" in d:
                raise RuntimeError(d["error"])
            return d
        except Exception as e:
            print(f"  retry {attempt + 1}: {str(e)[:200]}", flush=True)
            time.sleep(10 * (attempt + 1))
    raise RuntimeError("query failed")


def check_rows(name: str, got: int, listed: int) -> None:
    """Stop when a server listed no rows, or delivered under MIN_ROWS_RATIO of the rows it listed (a page
    limit lowered on the server cuts every page short without an error)."""
    if not listed:
        raise SystemExit(f"{name}: fetch refused, the server lists no rows; nothing old was replaced")
    if got < MIN_ROWS_RATIO * listed:
        raise SystemExit(f"{name}: fetch refused, only {got} of {listed} rows arrived; nothing old was replaced")


def clean(v):
    v = (v or "").strip() if isinstance(v, str) else v
    return v or None


def sources_for(state: str) -> list[dict]:
    """The state's entries of sources.json "extra_point_sources" (by their "state", default pa)."""
    return [s for s in SOURCES["extra_point_sources"] if s.get("state", "pa") == state]


def main():
    sources = sources_for(STATE_KEY)
    if not sources:
        print(f"[extra] skipped: sources.json has no extra point source for {STATE_KEY}", flush=True)
        return
    with Step("extra") as st:
        rows, raws, info = [], [], {}
        for src in sources:
            f = src["fields"]
            ids = sorted(call(src["service"], {"where": "1=1", "returnIdsOnly": "true"})["objectIds"] or [])
            raw = DL / f"extra_{src['tag']}.jsonl"
            raw_part = raw.with_name(raw.name + ".part")
            n = 0
            with open(raw_part, "w", encoding="utf-8") as out:
                for i in range(0, len(ids), 2000):
                    d = call(src["service"], {"objectIds": ",".join(map(str, ids[i:i + 2000])),
                                              "outFields": ",".join(["OBJECTID"] + list(f.values())),
                                              "outSR": "4326", "returnGeometry": "true"})
                    for feat in d["features"]:
                        a, g = feat["attributes"], feat.get("geometry") or {}
                        out.write(json.dumps({"a": a, "g": g}) + "\n")
                        street = " ".join(x for x in (clean(a.get(f["prefix"])), clean(a.get(f["street"])),
                                                      clean(a.get(f["suffix"])), clean(a.get(f["postdir"]))) if x)
                        rows.append((src["tag"], str(a["OBJECTID"]), clean(str(a.get(f["hn"]) or "")), street or None,
                                     clean(a.get(f["unit"])), None, clean(a.get(f["zip"])), g.get("x"), g.get("y"),
                                     clean(a.get(f["municipality"]))))
                    n += len(d["features"])
            check_rows(src["tag"], n, len(ids))
            raws.append((raw_part, raw))
            info[src["tag"]] = {"rows": n, "ids": len(ids), "raw_mb": file_mb(raw_part)}
            print(f"[extra] {src['tag']}: {n} rows", flush=True)

        db = WORK / f"extra_{STATE_KEY}.sqlite"
        db_part = db.with_name(db.name + ".part")
        db_part.unlink(missing_ok=True)
        con = sqlite3.connect(db_part)
        con.execute("CREATE TABLE extra (source TEXT, src_id TEXT, hn TEXT, street TEXT, unit TEXT, city TEXT, "
                    "zip TEXT, lon REAL, lat REAL, municipality TEXT)")
        con.executemany("INSERT INTO extra VALUES (?,?,?,?,?,?,?,?,?,?)", rows)
        con.commit()
        con.close()
        for part, dest in (*raws, (db_part, db)):
            part.replace(dest)
        st.info.update({"sources": info, "work_db_mb": file_mb(db)})


if __name__ == "__main__":
    main()
