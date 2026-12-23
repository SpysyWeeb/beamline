"""How well search answers in a state: questions drawn from the state's own pack, asked of the reference search.

    python3 packbuilder/search/quality.py PACK [PACK ...] [--n 100] [--json FILE] [--draws FILE]

PACK is a folder with a state's search.sqlite and addresses.sqlite. The tool draws up to --n questions of each kind
from it, each with the answer it must give, asks query.py and prints for each kind the share answered right by the
first result, the share with the right one in the first five, and the share without it in the first ten ("not found").

- The figures are the reference search's, not the phone's: the phone has steps of its own around the same search.
- The draw: every row of the pack that can give a question of a kind gets sha256(state | kind | what the row is on the
  map), and the smallest come first. It leaves no area out and treats no place specially. It hangs on the state and not
  on the pack's date, so next week's pack is asked nearly the same questions.
- With two or more packs, a second table asks about towns near the line between two of them. The reference search knows
  one pack at a time and does not join answers as the phone does: the table counts what the phone has to choose between.
- A house number with its street is somebody's home. Printed and written are counts and shares only. --draws writes the
  questions themselves, house numbers among them, for a look on one's own PC; it is refused on GitHub.

What the rules take for right is in README.md, "Drawn questions". Standard library only.
"""
from __future__ import annotations

import argparse
import collections
import hashlib
import heapq
import itertools
import json
import math
import os
import re
import statistics
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import normalize  # noqa: E402
import query  # noqa: E402

km = query.haversine_km
ABOUT = ("Figures of the reference search (packbuilder/search/query.py), not of the phone. The phone's search has steps "
         "of its own around it: one for house numbers, which knows every state's name, and one that joins the answers "
         "of several states.")

TOWN_TYPES = ("city", "town", "borough", "village", "township", "municipality")
# the word people type -> the pack's category
KINDS = (("pizza", "pizza"), ("gas station", "fuel"), ("coffee", "coffee"), ("grocery store", "grocery"),
         ("pharmacy", "pharmacy"), ("bank", "bank"), ("hotel", "hotel"), ("restaurant", "restaurant"),
         ("car wash", "car_wash"), ("hardware store", "hardware"), ("post office", "post_office"), ("library", "library"))
BRAND_MIN = 10           # a brand is asked for when it has this many branches in the state
NEAR_TOWN_KM = 6.0       # a shop in no municipality is in the nearest town within this (as in build.py)
TOWN_REACH_KM = 5.0      # a shop this near a town's middle is in the town, whatever its municipality
WELL_KNOWN = 1000        # the public places and businesses of the highest importance
ROAD_MIN_KM = 3.0        # shorter numbered roads are mostly stubs without a sign
SAME_NAME_KM = 15.0      # streets of one name this near each other are easily confused
HOUSE_KM = 0.1           # a house is found when its point is this near
NOT_ASKED = "no such street in the search file (not asked)"     # no way for the search to find these houses
LINE_KM = 25.0           # a town is near the state line when the other state has a town this near
STATE_ROADS = ("state route", "state highway", "state road")
COUNTY_ROADS = ("county road", "county highway", "county route")
ROAD_FORMS = ("route {n}", "rt {n}", "state route {n}", "sr {n}", "state road {n}", "highway {n}", "state highway {n}",
              "{st} {n}", "{st}-{n}", "{st} route {n}", "{state} {n}", "{state} route {n}")
NOT_TYPED = ("motorway", "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link", "service",
             "track", "busway", "pedestrian")
ROAD_KEY = re.compile(r"([a-z ]+) (\d+[a-z]?)")
NUMBERED_NAME = re.compile(r"\d+(st|nd|rd|th)\b")     # '5th avenue': a name, not a road number
TOWN_OF = re.compile(r"^(village|town|city|township|borough) of ")

# at: (lat, lon) it is typed at; right(result): is this result the answer?
Question = collections.namedtuple("Question", "kind text at right")
Place = collections.namedtuple("Place", "id typed lat lon osm")
# cat (a category code) or brand (its name's key), and the place the shop is asked for in
Shop = collections.namedtuple("Shop", "typed cat brand lat lon postcode place")
Street = collections.namedtuple("Street", "name zip city at ids")
House = collections.namedtuple("House", "number street city zip lat lon")


def half_typed(text: str) -> str | None:
    """The text with only the first half of its last word, three letters at least; None when that word is too short."""
    words = text.split()
    keep = max(3, (len(words[-1]) + 1) // 2)
    return " ".join(words[:-1] + [words[-1][:keep]]) if keep < len(words[-1]) else None


class Places:
    """The places of a state one can name in a question (known towns, or hamlets)."""

    def __init__(self, rows):
        self.rows = rows
        self.by_id = {p.id: p for p in rows}
        self.by_key = collections.defaultdict(list)
        for p in rows:
            self.by_key[normalize.key(p.typed)].append(p)

    def near(self, lat: float, lon: float, max_km: float = math.inf) -> Place | None:
        near = [(km(lat, lon, p.lat, p.lon), i) for i, p in enumerate(self.rows) if abs(p.lat - lat) * 110 <= max_km]
        d, i = min(near, default=(None, None))
        return self.rows[i] if d is not None and d <= max_km else None


class Pack:
    """One state's pack: the reference search on it, and what the questions are drawn from."""

    def __init__(self, folder: str):
        files = [os.path.join(folder, f) for f in ("search.sqlite", "addresses.sqlite")]
        for f in files:
            if not os.path.isfile(f):
                raise SystemExit(f"no such file: {f}")
        self.engine = query.SearchEngine(files[0], addresses_path=files[1])
        self.folder = os.path.basename(os.path.normpath(folder))
        self.map_data = self.engine.meta["osm_timestamp"]
        self.st, self.state = self.engine.meta["state"].lower(), self.engine.meta["state_name"].lower()
        self.facts = {}                            # figures about the draw, for the report
        places = [(Place(eid, TOWN_OF.sub("", normalize.fold(name)), lat, lon, osm), kind)
                  for eid, name, kind, lat, lon, osm in self.all(
                      "SELECT e.id, e.name, e.type, e.lat, e.lon, p.osm FROM entry e JOIN place p ON p.entry_id = e.id "
                      "WHERE e.kind = 1 AND e.name_key != ''")]
        self.towns = Places([p for p, kind in places if kind in TOWN_TYPES])
        # a hamlet with a town's name is left out: whoever types that name means the town
        self.hamlets = Places([p for p, kind in places if kind == "hamlet" and normalize.key(p.typed) not in self.towns.by_key])
        self.zips = {p.typed: p for p, kind in places if kind == "zip"}
        self.brand_key = {i: normalize.key(name or "") for i, name in self.all("SELECT id, name FROM brand")}
        streets = self.all("SELECT lat, lon FROM entry WHERE kind = 2")
        middle = [statistics.median(axis) for axis in zip(*streets)]
        town = self.towns.near(*middle)
        self.middle = (town.lat, town.lon) if town else tuple(middle)   # where most questions are typed
        self.facts["known towns"], self.facts["hamlets (without a town's name)"] = len(self.towns.rows), len(self.hamlets.rows)

    def all(self, sql: str, *args) -> list[tuple]:
        return self.engine.db.execute(sql, args).fetchall()

    def one(self, sql: str, *args):
        row = self.engine.db.execute(sql, args).fetchone()
        return row[0] if row else None

    def rank(self, kind: str, what) -> bytes:
        return hashlib.sha256(f"{self.st}|{kind}|{what}".encode()).digest()

    def draw(self, kind: str, rows: list, what) -> list:
        """The rows in the order they are drawn; what(row) names a row by what stays the same from week to week."""
        return sorted(rows, key=lambda r: self.rank(kind, what(r)))

    def keys(self, eid: int) -> set[str]:
        """Every search key of an entry."""
        row = self.all("SELECT name_key, alt_keys FROM entry WHERE id = ?", eid)
        return {k.lstrip("~") for k in f"{row[0][0]}|{row[0][1] or ''}".split("|") if k} if row else set()

    # ------------------------------------------------------------ shops
    def drawn_shops(self, group: str, place_of, where: str, value, make):
        """The shops of one kind (or all of brands) in the order they are drawn. place_of(municipality, lat, lon, postcode)
        gives the place a shop is asked for in, or None: then it is passed over."""
        rows = self.all("SELECT e.lat, e.lon, e.muni_id, p.addr_postcode, p.osm, b.name FROM entry e "
                        f"JOIN poi p ON p.entry_id = e.id LEFT JOIN brand b ON b.id = e.brand_id WHERE {where}", value)
        for lat, lon, muni, postcode, _, brand in self.draw(group, rows, lambda r: r[4]):
            postcode = (postcode or "")[:5]
            place = place_of(muni, lat, lon, postcode)
            if place:
                yield Shop(*make(brand), lat, lon, postcode, place)

    def brand_shops(self, group: str, n: int, place_of) -> list[Shop]:
        return list(itertools.islice(self.drawn_shops(f"{group}|brand", place_of, "b.poi_count >= ?", BRAND_MIN,
                                                      lambda name: (name.lower(), None, normalize.key(name))), n))

    def shops(self, group: str, n: int, place_of) -> list[Shop]:
        """n shops: half by the everyday word for them (each word in turn), half by their brand."""
        by_word = [self.drawn_shops(f"{group}|{word}", place_of, "e.id IN (SELECT entry_id FROM poi_cat WHERE cat_id = ?)",
                                    self.engine.cat_id_by_code.get(cat), lambda _, word=word, cat=cat: (word, cat, None))
                   for word, cat in KINDS]
        in_turn = (shop for some in itertools.zip_longest(*by_word) for shop in some if shop)
        return list(itertools.islice(in_turn, n - n // 2)) + self.brand_shops(group, n // 2, place_of)

    def is_shop(self, shop: Shop, r: dict) -> bool:
        """Is this result of the kind or brand asked for?"""
        if r["kind"] != "poi":
            return False
        if shop.brand:
            return self.brand_key.get(r["brand_id"]) == shop.brand
        return shop.cat in (self.one("SELECT cats FROM poi WHERE entry_id = ?", r["id"]) or "").split()

    def in_place(self, shop: Shop, group: Places):
        """right(result): a shop of the kind or brand asked for, in the place asked for. Every place of the group with that
        name counts; in it is in its municipality, or as near its middle as the drawn shop (TOWN_REACH_KM at least).
        A ZIP the search file does not have has no id: a shop in no municipality must not match that."""
        same_name = group.by_key[normalize.key(shop.place.typed)]
        reach = max(TOWN_REACH_KM, km(shop.place.lat, shop.place.lon, shop.lat, shop.lon) + 0.5)

        def right(r):
            return self.is_shop(shop, r) and (
                self.one("SELECT muni_id FROM entry WHERE id = ?", r["id"]) in {p.id for p in same_name if p.id}
                or any(km(p.lat, p.lon, r["lat"], r["lon"]) <= reach for p in same_name))
        return right

    def town_of(self, muni, lat, lon, _postcode=None) -> Place | None:
        return self.towns.by_id.get(muni) or self.towns.near(lat, lon, NEAR_TOWN_KM)

    # ------------------------------------------------------------ streets and houses
    def addresses_beside(self, addr_key: str, box) -> list[tuple]:
        """(zip, city, lat, lon) of the address file beside a street: its address points, and its number ranges by their
        one stored position, so that a street without a point can be asked for too."""
        m = 0.002
        at = (addr_key, box[0] - m, box[1] + m, box[2] - m, box[3] + m)
        return self.all("SELECT zip, city, lat, lon FROM addr.address_rows WHERE street_key = ? AND lat BETWEEN ? AND ? "
                        "AND lon BETWEEN ? AND ?", *at) + self.all(
            "SELECT l.zip, l.city, s.lat_e6 / 1e6, s.lon_e6 / 1e6 FROM addr.streets s JOIN addr.localities l "
            "ON l.id = s.locality_id WHERE s.street_key = ? AND s.n_ranges > 0 AND s.lat_e6 / 1e6 BETWEEN ? AND ? "
            "AND s.lon_e6 / 1e6 BETWEEN ? AND ?", *at)

    def streets(self, n: int, inside: bool) -> tuple[list[Street], list[Street]]:
        """n streets with the most common ZIP and postal town of the addresses beside them, and n of those that have a
        street of the same name in another ZIP nearby. A road is cut at municipal borders: every piece of that name with
        an address of that ZIP beside it is a right answer (ids)."""
        where = "inside a town" if inside else "outside a town"
        rows = [r for r in self.all(
            "SELECT e.id, e.name, e.name_key, e.lat, e.lon, s.addr_key, s.osm_way FROM entry e "
            "JOIN street s ON s.entry_id = e.id "
            f"WHERE e.kind = 2 AND s.addr_key IS NOT NULL AND e.muni_id IS {'NOT ' if inside else ''}NULL "
            f"AND e.type NOT IN ({','.join('?' * len(NOT_TYPED))})", *NOT_TYPED)
            if not re.search(r"\d", r[1]) or NUMBERED_NAME.match(normalize.fold(r[1]))]
        plain, twins, no_zip = [], [], 0
        for eid, name, key, lat, lon, addr_key, _ in self.draw(f"street {where}", rows, lambda r: f"{r[6]}|{r[2]}")[:60 * n]:
            beside = [a for a in self.addresses_beside(addr_key, self.engine.bbox_of(eid)) if a[0]]
            if not beside:
                continue
            zip_ = collections.Counter(a[0] for a in beside).most_common(1)[0][0]
            beside = [a for a in beside if a[0] == zip_]
            city = collections.Counter(a[1] for a in beside if a[1]).most_common(1)
            ids, elsewhere = {eid}, False
            for i, la, lo, k in self.all("SELECT e.id, e.lat, e.lon, s.addr_key FROM entry e JOIN street s ON s.entry_id = e.id "
                                         "WHERE e.kind = 2 AND e.name_key = ? AND e.id != ?", key, eid):
                if km(lat, lon, la, lo) <= SAME_NAME_KM:
                    if any(a[0] == zip_ for a in self.addresses_beside(k or addr_key, self.engine.bbox_of(i))):
                        ids.add(i)
                    else:
                        elsewhere = True
            street = Street(normalize.fold(name), zip_, normalize.fold(city[0][0]) if city else None, beside[0][2:4], ids)
            if len(plain) < n:
                plain.append(street)
                no_zip += zip_ not in self.zips
            if elsewhere and len(twins) < n:
                twins.append(street)
            if len(plain) == len(twins) == n:
                break
        self.facts[f"streets asked for {where}: % whose ZIP the search file does not have"] = percent(no_zip, len(plain))
        return plain, twins

    def houses(self, n: int) -> dict[str, list[House]]:
        """n houses on a street inside a town, n outside one, and n on a street whose name ends in a direction. A house's
        street is the entry of its street key whose box, with the search's own margin, holds the house."""
        streets = {i: (key, name, city, zip_) for i, key, name, city, zip_ in self.all(
            "SELECT s.id, s.street_key, s.street, l.city, l.zip FROM addr.streets s "
            "JOIN addr.localities l ON l.id = s.locality_id")}
        directions = {w for pair in normalize.tables()["directional"].items() for w in pair}
        rows = self.engine.db.execute("SELECT street_id, hn, lat_e6 / 1e6, lon_e6 / 1e6 FROM addr.addresses")
        ranked = ((self.rank("house", f"{streets[s][0]}|{streets[s][3]}|{hn}"), s, hn, lat, lon) for s, hn, lat, lon in rows)
        out = {"inside a town": [], "outside a town": [], "street ends in a direction": []}
        beside, last, m = collections.Counter(), None, self.engine.rk["addresses"]["house_margin_deg"]
        for rank, s, hn, lat, lon in heapq.nsmallest(400 * n, ranked):
            key, name, city, zip_ = streets[s]
            if rank == last or not (city and zip_ and re.fullmatch(r"\d+[a-z]?", hn)):
                continue                           # another flat of the same house, or no whole address
            last = rank
            munis = [mu for mu, in self.all(
                "SELECT e.muni_id FROM street s JOIN entry e ON e.id = s.entry_id JOIN entry_rtree b ON b.id = e.id "
                "WHERE +s.addr_key = ? AND b.minlat <= ? AND b.maxlat >= ? AND b.minlon <= ? AND b.maxlon >= ?",  # +: box first
                key, lat + m, lat - m, lon + m, lon - m)]
            where = "inside a town" if any(munis) else "outside a town" if munis else NOT_ASKED
            beside[where] += 1
            if not munis:
                continue
            house = House(hn, name, city, zip_, lat, lon)
            ends_in = set(normalize.fold(name).split()[-1:])
            for group in [where] + (["street ends in a direction"] if ends_in & directions else []):
                if len(out[group]) < n:
                    out[group].append(house)
            if all(len(h) == n for h in out.values()):
                break
        for where in ("inside a town", "outside a town", NOT_ASKED):
            self.facts[f"addresses looked at: % {where}"] = percent(beside[where], sum(beside.values()))
        return out


# ---------------------------------------------------------------- the questions
def with_state(pack: Pack, kind: str, text: str):
    """The question as it is, with the state's letters and with its name."""
    return ((kind, text), (f"{kind} + letters", f"{text} {pack.st}"), (f"{kind} + state name", f"{text} {pack.state}"))


def town_questions(pack: Pack, n: int):
    """A kind or brand in a town, and the town alone; hamlets are a group of their own."""
    def hamlet_of(_muni, lat, lon, _postcode):
        return pack.hamlets.near(lat, lon, NEAR_TOWN_KM)

    for word, group, place_of in (("town", pack.towns, pack.town_of), ("hamlet", pack.hamlets, hamlet_of)):
        for shop in pack.shops(f"shop in a {word}", n, place_of):
            right = pack.in_place(shop, group)
            text = f"{shop.typed} {shop.place.typed}"
            for kind, typed in with_state(pack, f"kind or brand + {word}", text):
                yield Question(kind, typed, pack.middle, right)
                yield Question(f"{kind}, typed there", typed, (shop.place.lat, shop.place.lon), right)
            if word == "town" and half_typed(text):
                yield Question("kind or brand + town, half typed", half_typed(text), pack.middle, right)
        for place in pack.draw(word, group.rows, lambda p: p.osm)[:n]:
            def right(r, key=normalize.key(place.typed)):
                return r["kind"] == "place" and r["type"] != "zip" and \
                    normalize.key(TOWN_OF.sub("", normalize.fold(r["title"]))) == key
            for kind, typed in with_state(pack, word, place.typed):
                yield Question(kind, typed, pack.middle, right)
            if word == "town" and half_typed(place.typed):
                yield Question("town, half typed", half_typed(place.typed), pack.middle, right)


def shop_questions(pack: Pack, n: int):
    """A kind or brand with a ZIP, and a brand typed in its town."""
    def zip_of(_muni, lat, lon, postcode):         # a ZIP the search file does not have is asked for too
        return re.fullmatch(r"\d{5}", postcode) and (pack.zips.get(postcode) or Place(None, postcode, lat, lon, None))

    for shop in pack.shops("shop in a ZIP", n, zip_of):
        def right(r, shop=shop, near=pack.in_place(shop, Places([shop.place]))):
            return near(r) or pack.is_shop(shop, r) and \
                (pack.one("SELECT addr_postcode FROM poi WHERE entry_id = ?", r["id"]) or "")[:5] == shop.postcode
        yield Question("kind or brand + ZIP", f"{shop.typed} {shop.postcode}", pack.middle, right)

    for shop in pack.brand_shops("brand in its town", n, pack.town_of):
        same = [i for i, k in pack.brand_key.items() if k == shop.brand]
        nearest = min(km(shop.place.lat, shop.place.lon, lat, lon) for lat, lon in pack.all(
            f"SELECT lat, lon FROM entry WHERE brand_id IN ({','.join('?' * len(same))})", *same))

        def right(r, shop=shop, nearest=nearest):
            return pack.is_shop(shop, r) and km(shop.place.lat, shop.place.lon, r["lat"], r["lon"]) <= nearest + 0.5
        yield Question("brand, typed in the town", shop.typed, (shop.place.lat, shop.place.lon), right)
        yield Question("brand near town", f"{shop.typed} near {shop.place.typed}", pack.middle, pack.in_place(shop, pack.towns))


def name_questions(pack: Pack, n: int):
    """A well-known public place or business by its name, with the state and no town; and one by another of its names."""
    rows = pack.all("SELECT e.name, e.name_key, e.alt_keys, e.importance, p.osm FROM entry e JOIN poi p ON p.entry_id = e.id "
                    "WHERE e.kind = 3 AND e.name_key != ''")
    stateless = [r for r in rows if " " in r[1] and f" {pack.state} " not in f" {normalize.fold(r[0])} "
                 and pack.st not in normalize.fold(r[0]).split()]
    known = sorted(pack.draw("public place", stateless, lambda r: r[4]), key=lambda r: -r[3])[:WELL_KNOWN]
    names = [(normalize.fold(r[0]), r[1]) for r in pack.draw("public place", known, lambda r: r[4])]
    for typed, key in list(dict.fromkeys(names))[:n]:        # the branches of a chain are one question
        def right(r, key=key):
            return r["kind"] == "poi" and normalize.key(r["title"]) == key
        for kind, text in with_state(pack, "well-known place", typed):
            yield Question(kind, text, pack.middle, right)
        if half_typed(typed):
            yield Question("well-known place, half typed", half_typed(typed), pack.middle, right)

    brands = {alias for alias, in pack.all("SELECT alias FROM brand_alias")}
    other = []
    for name, key, alt, _, osm in rows:
        names = [k for k in (alt or "").split("|") if k and k[0] != "~" and k not in brands
                 and k.replace(" ", "") != key.replace(" ", "")]
        if names:
            other.append((names[0], osm))
    for name in list(dict.fromkeys(name for name, _ in pack.draw("another name", other, lambda r: r[1])))[:n]:
        yield Question("place by another of its names", name, pack.middle,
                       lambda r, name=name: r["kind"] == "poi" and name in pack.keys(r["id"]))


def road_questions(pack: Pack, n: int):
    """The numbered roads, typed in the town nearest to their longest piece: the state's own as they are typed in many
    ways, and interstates and county roads as 'route N'."""
    pieces = collections.defaultdict(list)         # (prefix, number) -> (length, lat, lon, county id, county)
    for key, alt, length, lat, lon, cid, county in pack.all(
            "SELECT e.name_key, e.alt_keys, s.length_m, e.lat, e.lon, e.county_id, c.name FROM entry e "
            "JOIN street s ON s.entry_id = e.id LEFT JOIN entry c ON c.id = e.county_id WHERE e.kind = 2"):
        for m in filter(None, (ROAD_KEY.fullmatch(k) for k in f"{key}|{alt or ''}".split("|"))):
            pieces[m[1], m[2]].append((length, lat, lon, cid, county or ""))

    def long_enough(roads):
        return sum(p[0] for p in roads) >= ROAD_MIN_KM * 1000

    def beside(roads):
        _, lat, lon, *_ = max(roads)
        town = pack.towns.near(lat, lon)
        return (town.lat, town.lon) if town else (lat, lon)

    # the state's own roads: 'md 2' in Maryland, 'state route 8' in Ohio; the one this pack has most of
    counts = collections.Counter()
    for (prefix, _), roads in pieces.items():
        counts[prefix] += len(roads)
    own = max((normalize.key(f"{pack.st} 1")[:-2], *STATE_ROADS), key=lambda p: counts[p])
    state = {num for (prefix, num), roads in pieces.items() if prefix == own and long_enough(roads)}
    us, interstate = ({num for prefix, num in pieces if prefix == p} for p in ("us", "interstate"))
    asked = sorted(state - us - interstate, key=lambda num: pack.rank("state road", num))[:n]
    pack.facts[f"state roads of {ROAD_MIN_KM:g} km or more, without the numbers of US roads and interstates"] = \
        len(state - us - interstate)
    for num in asked:
        wanted, at = {f"{p} {num}" for p in (own, *STATE_ROADS)}, beside(pieces[own, num])

        def right(r, wanted=wanted):
            return r["kind"] == "street" and bool(pack.keys(r["id"]) & wanted)
        for form in ROAD_FORMS:
            kind = form.format(n="N", st="ST", state="Statename")
            yield Question(f"state road: {kind}", form.format(n=num, st=pack.st, state=pack.state), at, right)
        yield Question("state road: route N and a space", f"route {num} ", at, right)
        yield Question("state road: route N, from the state's middle", f"route {num}", pack.middle, right)

    for num in sorted(interstate, key=lambda num: pack.rank("interstate", num))[:n]:
        def right(r, key=f"interstate {num}"):
            return r["kind"] == "street" and key in pack.keys(r["id"])
        shared = ", a state or US road has the number too" if num in state | us else ""
        at = beside(pieces["interstate", num])
        yield Question("interstate: i N", f"i {num}", at, right)
        yield Question(f"interstate: route N{shared}", f"route {num}", at, right)

    county = collections.defaultdict(list)         # the same number is another road in another county
    for (prefix, num), roads in pieces.items():
        if prefix in COUNTY_ROADS and num not in state | us | interstate:
            for p in roads:
                if p[3]:                           # in no known county: nothing says which road of that number it is
                    county[num, p[3]].append(p)
    drawn = pack.draw("county road", [road for road in county.items() if long_enough(road[1])],
                      lambda road: f"{road[0][0]}|{road[1][0][4]}")
    for (num, cid), roads in drawn[:n]:
        def right(r, wanted={f"{p} {num}" for p in COUNTY_ROADS}, cid=cid):
            return r["kind"] == "street" and bool(pack.keys(r["id"]) & wanted) and \
                pack.one("SELECT county_id FROM entry WHERE id = ?", r["id"]) == cid
        yield Question("county road: county road N", f"county road {num}", beside(roads), right)
        yield Question("county road: route N", f"route {num}", beside(roads), right)


def street_questions(pack: Pack, n: int):
    for inside in (True, False):
        where = "inside a town" if inside else "outside a town"
        plain, twins = pack.streets(n, inside)
        for same_name, streets in (("", plain), (", same name nearby", twins)):
            for s in streets:
                def right(r, ids=s.ids):
                    return r["id"] in ids
                yield Question(f"street + ZIP{same_name}, {where}", f"{s.name} {s.zip}", pack.middle, right)
                if s.city:
                    yield Question(f"street + postal town{same_name}, {where}", f"{s.name} {s.city}", pack.middle, right)
                if not same_name:
                    at = (s.at[0] + 0.045, s.at[1])
                    yield Question(f"street, typed 5 km away, {where}", s.name, at, right)
                    if half_typed(s.name):
                        yield Question(f"street, half typed, 5 km away, {where}", half_typed(s.name), at, right)


def house_questions(pack: Pack, n: int):
    for group, houses in pack.houses(n).items():
        for h in houses:
            def right(r, h=h):
                return r["kind"] == "street" and bool(r.get("house_located")) and r["house_number"] == h.number \
                    and km(h.lat, h.lon, r["lat"], r["lon"]) <= HOUSE_KM
            street, city = f"{h.number} {normalize.fold(h.street)}", normalize.fold(h.city)
            copied = f"{h.number} {h.street}, {h.city}, {pack.st.upper()} {h.zip}"
            forms = {"number + street + town": f"{street} {city}", "number + street + ZIP": f"{street} {h.zip}",
                     "number + street + town + ZIP": f"{street} {city} {h.zip}",
                     "whole address": f"{street} {city} {pack.st} {h.zip}",
                     "whole address, USA after it": f"{copied}, USA",
                     "whole address, nine-digit ZIP": f"{copied}-1234"}
            for kind in list(forms)[:1] if group == "street ends in a direction" else forms:
                yield Question(f"{kind}, {group}", forms[kind], pack.middle, right)


def questions(pack: Pack, n: int):
    for kinds in (town_questions, shop_questions, name_questions, road_questions, street_questions, house_questions):
        yield from kinds(pack, n)


# ---------------------------------------------------------------- asking and counting
def ask(pack: Pack, q: Question) -> tuple[list[dict], int, dict]:
    """The first ten results, the place of the first right one among them (0: none), and the whole answer."""
    try:
        answer = pack.engine.search(q.text, *q.at, limit=10)
    except Exception as e:  # noqa: BLE001 - the error's own words can hold the question: a home's address stays out of the log
        raise RuntimeError(f"the search failed on a question of the kind '{q.kind}' ({type(e).__name__})") from None
    rows = answer["results"]
    return rows, next((i for i, r in enumerate(rows, 1) if q.right(r)), 0), answer


def write_draw(draws, pack: Pack, q: Question, rows: list[dict], at: int) -> None:
    if draws:
        draws.write(json.dumps({"state": pack.st, "kind": q.kind, "typed": q.text, "from": q.at, "right at": at, "got": [
            [r["title"], r["category"], r["subtitle"], r["distance_km"]] for r in rows[:5]]}) + "\n")


def measure(pack: Pack, n: int, draws=None) -> dict:
    """{kind: {asked, first, five, not_found}}"""
    table = {}
    for q in questions(pack, n):
        rows, at, _ = ask(pack, q)
        t = table.setdefault(q.kind, {"asked": 0, "first": 0, "five": 0, "not_found": 0})
        t["asked"] += 1
        t["first"] += at == 1
        t["five"] += 1 <= at <= 5
        t["not_found"] += at == 0
        write_draw(draws, pack, q, rows, at)
    return table


def measure_line(pack: Pack, other: Pack, n: int, draws=None) -> dict:
    """Shops in the towns of a state near the other one, typed in the town. Counted: the right one first in the state's
    own answer; a row of the other state with a higher score that is no such shop near the town either; and the other
    state naming a place of its own for the words."""
    near = {t.id for t in pack.towns.rows if other.towns.near(t.lat, t.lon, LINE_KM)}

    def place_of(*shop):
        town = pack.town_of(*shop)
        return town if town and town.id in near else None

    table = {}
    for shop in pack.shops(f"shop near {other.st}", n, place_of) if near else ():
        town = shop.place
        for kind, typed in with_state(pack, "kind or brand + town", f"{shop.typed} {town.typed}"):
            q = Question(f"near {other.st.upper()}: {kind}", typed, (town.lat, town.lon), pack.in_place(shop, pack.towns))
            rows, at, _ = ask(pack, q)
            across, _, answer = ask(other, q._replace(right=lambda r: False))
            score = rows[at - 1]["score"] if at else 0.0
            t = table.setdefault(kind, {"asked": 0, "first": 0, "other_above": 0, "other_names_a_place": 0})
            t["asked"] += 1
            t["first"] += at == 1
            t["other_above"] += any(r["score"] > score and not (
                other.is_shop(shop, r) and km(town.lat, town.lon, r["lat"], r["lon"]) <= TOWN_REACH_KM) for r in across)
            t["other_names_a_place"] += any(p["as"] == "place" for p in answer["parse"])
            write_draw(draws, pack, q, rows, at)
    return table


# ---------------------------------------------------------------- the report
def percent(part: int, whole: int) -> float:
    return round(100 * part / whole, 1) if whole else 0.0


def markdown(head: list[str], rows: list[list]) -> list[str]:
    return [f"| {' | '.join(map(str, r))} |" for r in (head, ["---"] * len(head), *rows)]


def report(result: dict) -> str:
    states, n = result["states"], result["n"]
    out = ["# Drawn questions: how search answers", "", result["about"], "",
           "Packs: " + "; ".join(f"{st.upper()} {s['pack']}, map data of {s['map_data']}" for st, s in states.items()), "",
           f"Up to {n} questions of each kind. A cell: % right first / % right in the first five / % not in the first ten"
           " (number asked, when it is another).", ""]

    def whole(part, asked):
        return f"{100 * part / asked:.0f}"

    def cell(t):
        if not t:
            return "-"
        asked = "" if t["asked"] == n else f" ({t['asked']})"
        return " / ".join(whole(t[k], t["asked"]) for k in ("first", "five", "not_found")) + asked

    def every(part):
        return list(dict.fromkeys(k for s in states.values() for k in s[part]))

    head = [st.upper() for st in states]
    out += markdown(["question", *head],
                    [[kind, *(cell(s["kinds"].get(kind)) for s in states.values())] for kind in every("kinds")])
    out += ["", "What was drawn from:", ""]
    out += markdown(["", *head], [[fact, *(s["draw"].get(fact, "-") for s in states.values())] for fact in every("draw")])
    if result["lines"]:
        out += ["", "Near a state line, typed in the town. The reference search answers from one pack at a time: this says what",
                "the phone, which joins the answers, has to choose between, not what it shows.", ""]
        out += markdown(["state", "near", "question", "asked", "% right first in the state's own answer",
                         "% with something else of the other state scored above it", "% where the other state reads a place too"],
                        [[line["state"].upper(), line["near"].upper(), kind, t["asked"],
                          *(whole(t[k], t["asked"]) for k in ("first", "other_above", "other_names_a_place"))]
                         for line in result["lines"] for kind, t in line["kinds"].items()])
    return "\n".join(out)


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("packs", nargs="+", metavar="PACK", help="a folder with search.sqlite and addresses.sqlite")
    ap.add_argument("--n", type=int, default=100, help="questions of each kind (default 100)")
    ap.add_argument("--json", help="write the counts to this file too")
    ap.add_argument("--draws", help="write the questions to this file, HOUSE NUMBERS AMONG THEM: for this PC only")
    a = ap.parse_args(argv)
    if a.n < 1:
        ap.error("--n: 1 or more")
    if a.draws and os.environ.get("GITHUB_ACTIONS"):
        ap.error("--draws is refused on GitHub: the questions hold house numbers, and what a run writes there is public")
    packs = [Pack(folder) for folder in a.packs]
    if len({p.st for p in packs}) < len(packs):
        ap.error("two packs of one state")
    draws = open(a.draws, "w", encoding="utf-8") if a.draws else None
    result = {"about": ABOUT, "n": a.n, "states": {}, "lines": []}
    for p in packs:
        result["states"][p.st] = {"pack": p.folder, "map_data": p.map_data, "kinds": measure(p, a.n, draws), "draw": p.facts}
    for p, other in itertools.permutations(packs, 2):
        kinds = measure_line(p, other, a.n, draws)
        if kinds:
            result["lines"].append({"state": p.st, "near": other.st, "kinds": kinds})
    for file in [p.engine.db for p in packs] + ([draws] if draws else []):
        file.close()
    if a.json:
        with open(a.json, "w", encoding="utf-8", newline="\n") as f:
            json.dump(result, f, indent=1)
            f.write("\n")
    print(report(result))


if __name__ == "__main__":
    main()
