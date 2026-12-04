#!/usr/bin/env python3
"""Check the state table against the services the builders fetch from. Run by hand, before the table
is relied on; never part of the weekly build.

    python3 packbuilder/states/check_online.py [--table PATH] [--only geofabrik|cousub|addrfeat|relations]
                                               [--geofabrik-base URL]

Four parts, with a pause of one second between requests and the weekly build's User-Agent:
  geofabrik  HEAD <base>/<slug>/<slug>-latest.osm.pbf of every state: 200 or a redirect (not followed);
             the base is packs-repo/build/config.json "geofabrik_base" unless --geofabrik-base is given;
  cousub     HEAD the Census TIGER/Line 2026 county subdivision file tl_2026_<fips>_cousub.zip of every
             state: the same;
  addrfeat   one GET of the Census ADDRFEAT folder listing (packbuilder/addresses/sources.json
             "tiger_addrfeat_index"): the tl_2026_<fips><county>_addrfeat.zip names of the table's FIPS
             codes must be exactly the table's counties;
  relations  one Overpass query for the table's relation ids: each must carry its state's ISO3166-2 tag.
Prints every mismatch and exits 1 on any; exits 0 with a one-line summary otherwise. Standard library only.
"""
from __future__ import annotations

import argparse
import http.client
import json
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
TABLE = REPO / "packbuilder" / "states" / "states.json"
UA = {"User-Agent": "beamline-packs-build"}             # the same as packs-repo/build/weekly.py UA
OVERPASS = "https://overpass-api.de/api/interpreter"     # the same as packbuilder/routing/fetch_boundaries.py
COUSUB_URL = "https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_{fips}_cousub.zip"
ADDRFEAT_NAME = re.compile(r"tl_2026_(\d{2})(\d{3})_addrfeat\.zip")
PARTS = ("geofabrik", "cousub", "addrfeat", "relations")
PAUSE_S = 1.0
FAILED = (OSError, http.client.HTTPException)   # a request that got no usable answer


# ------------------------------------------------------------------ pure parts (tested without the network)

def geofabrik_url(base: str, slug: str) -> str:
    return f"{base.rstrip('/')}/{slug}/{slug}-latest.osm.pbf"


def status_ok(status) -> bool:
    """200 or a redirect; anything else (another code, or the text of an error) is a mismatch."""
    return isinstance(status, int) and (status == 200 or 300 <= status < 400)


def listing_counties(text: str) -> dict[str, set[str]]:
    """FIPS code -> the county codes of the tl_2026_<fips><county>_addrfeat.zip names in a folder listing."""
    out: dict[str, set[str]] = {}
    for fips, county in ADDRFEAT_NAME.findall(text):
        out.setdefault(fips, set()).add(county)
    return out


def compare_counties(states: dict, listed: dict[str, set[str]]) -> list[str]:
    """The mismatches between the table's counties and those of the listing, for the table's FIPS codes."""
    out = []
    for key, st in sorted(states.items()):
        have, got = set(st["counties"]), listed.get(st["fips"], set())
        out += [f"addrfeat {key}: tl_2026_{st['fips']}{c}_addrfeat.zip is listed, county {c} is not in the table"
                for c in sorted(got - have)]
        out += [f"addrfeat {key}: county {c} of the table has no tl_2026_{st['fips']}{c}_addrfeat.zip in the listing"
                for c in sorted(have - got)]
    return out


def overpass_query(ids) -> str:
    return f"[out:json][timeout:120];relation(id:{','.join(str(i) for i in sorted(ids))});out tags;"


def compare_relations(states: dict, answer: dict) -> list[str]:
    """The mismatches between the table's relation ids and an Overpass answer ([out:json], out tags)."""
    tags = {e["id"]: e.get("tags", {}) for e in answer.get("elements", []) if e.get("type") == "relation"}
    out = []
    for key, st in sorted(states.items()):
        rid = st["osm_relation"]
        if rid not in tags:
            out.append(f"relations {key}: relation {rid} is not in the answer")
        elif tags[rid].get("ISO3166-2") != st["iso"]:
            out.append(f"relations {key}: relation {rid} has ISO3166-2 {tags[rid].get('ISO3166-2')!r}, "
                       f"expected {st['iso']!r}")
    return out


# ------------------------------------------------------------------ requests

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None   # a redirect answers the question; it is not followed


_OPENER = urllib.request.build_opener(_NoRedirect)
_sent = 0


def _wait_turn() -> None:
    global _sent
    if _sent:
        time.sleep(PAUSE_S)
    _sent += 1


def head(url: str):
    """The HTTP status of a HEAD request, or the text of the error when there is none."""
    _wait_turn()
    try:
        with _OPENER.open(urllib.request.Request(url, headers=UA, method="HEAD"), timeout=60) as r:
            return r.status
    except urllib.error.HTTPError as e:
        e.close()
        return e.code
    except FAILED as e:
        return f"{type(e).__name__}: {e}"


def get(url: str, data: bytes | None = None) -> bytes:
    _wait_turn()
    try:
        with urllib.request.urlopen(urllib.request.Request(url, data=data, headers=UA), timeout=180) as r:
            return r.read()
    except urllib.error.HTTPError as e:
        e.close()
        raise


def check_heads(what: str, urls: dict[str, str]) -> list[str]:
    out = []
    for key, url in sorted(urls.items()):
        status = head(url)
        if not status_ok(status):
            out.append(f"{what} {key}: {url} answered {status}")
    return out


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--table", type=Path, default=TABLE)
    ap.add_argument("--only", choices=PARTS, help="run only this part")
    ap.add_argument("--geofabrik-base", help="default: packs-repo/build/config.json geofabrik_base")
    a = ap.parse_args(argv)
    states = json.loads(a.table.read_text(encoding="utf-8"))["states"]
    parts = [a.only] if a.only else list(PARTS)
    problems: list[str] = []

    def note(found: list[str]) -> None:
        for line in found:
            print(line, flush=True)
        problems.extend(found)

    if "geofabrik" in parts:
        base = a.geofabrik_base or json.loads(
            (REPO / "packs-repo" / "build" / "config.json").read_text(encoding="utf-8"))["geofabrik_base"]
        note(check_heads("geofabrik", {k: geofabrik_url(base, s["slug"]) for k, s in states.items()}))
    if "cousub" in parts:
        note(check_heads("cousub", {k: COUSUB_URL.format(fips=s["fips"]) for k, s in states.items()}))
    if "addrfeat" in parts:
        index = json.loads((REPO / "packbuilder" / "addresses" / "sources.json").read_text(encoding="utf-8"))[
            "tiger_addrfeat_index"]
        try:
            found = compare_counties(states, listing_counties(get(index).decode("utf-8", "replace")))
        except FAILED as e:
            found = [f"addrfeat: {index} cannot be read ({type(e).__name__}: {e})"]
        note(found)
    if "relations" in parts:
        query = overpass_query(s["osm_relation"] for s in states.values())
        try:
            answer = json.loads(get(OVERPASS, urllib.parse.urlencode({"data": query}).encode()))
            found = compare_relations(states, answer)
        except (*FAILED, ValueError) as e:
            found = [f"relations: the Overpass query failed ({type(e).__name__}: {e})"]
        note(found)
    if problems:
        print(f"check_online: {len(problems)} mismatch(es) in {', '.join(parts)}")
        return 1
    print(f"check_online: {len(states)} states, no mismatch ({', '.join(parts)})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
