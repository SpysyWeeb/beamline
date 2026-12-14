# The address gauge

The gauge measures how well the app finds a house number. It draws thousands of addresses from public files by
a seed, types each one the way a driver does into the app's own search code (the search module and the screen's
list rule, run on the PC), and counts what the first row of the list is. Two runs of the same cases can be
compared, case by case.

Code: `tools/gauge/gauge.py` (Python, standard library only except where a step says so below). Its public source
list, with the file's checksum and terms: `tools/gauge/sources.json`. Tests: `tools/gauge/tests/test_gauge.py`.

## Privacy

The drawn addresses are homes. They are read from files given on the command line, and every file the gauge
writes goes into a folder under the repository's git-ignored `data/` folder: it refuses any other folder. What it
prints, and what `RESULT.json` and `COMPARE.json` hold, are counts, shares and distances taken together: never an
address, a position or a place name. Counties are named by their FIPS code, and a county row is shown only with
30 cases or more. A drawn row is never copied into a tracked file, a document or an issue.

## The four steps

```
python3 -B tools/gauge/gauge.py draw --set A..H --seed 2028|N|fresh --pack DIR --out DIR [inputs of the set]
python3 -B tools/gauge/gauge.py run --app current|LABEL [--key s] --pack DIR --cases DIR/cases-<set>.jsonl --out RUN
python3 -B tools/gauge/gauge.py report --run RUN
python3 -B tools/gauge/gauge.py compare RUN_A RUN_B [--out DIR]
```

A pack folder holds the pack's `search.sqlite` and `addresses.sqlite` (unpacked), and its `manifest.json` when
it is kept; without the manifest the folder's name stands for the pack version.

**draw** writes `cases-<set>.jsonl` (one search per line: `id`, `text`, the phone's `lat` and `lon`),
`truth-<set>.jsonl` (for each case: the typed number, the street key the address builder gives the typed street,
the typed form, the county, where the house really is and how that point was placed) and `draw-<set>.json` (the
seed and counts: rows left out and why). The fixed seed 2028 is the trend's; `--seed fresh` takes a seed from
the date and the pack version and writes it into the draw, the run and the report. Expected figures are claimed
on a fresh draw.

| Set | Drawn from | Cases | Typed | The phone | Inputs |
|---|---|---:|---|---|---|
| A | county address points (any layer at hand; a measurement, not a publication) | 2,000 | "number street, town, state code"; "number street"; "number street zip" (a row without a ZIP: the first two only) | where `--phone-points` puts it for the county | `--county-points`, `--zip-towns`, `--phone-points` |
| B | public schools of the pack's state, from the list named in `sources.json` | 500 | the address as the list writes it | as A | `--schools`, `--phone-points` |
| C | the address file's points, 1,000 per kind of source | 3,000 | stored number, street and town; and without the town | 2 km off in a seeded direction, and 60 km | |
| D | numbers inside the address file's ranges that no point holds | 1,000 | "number street" | 2 km and 10 km | |
| E | OpenStreetMap buildings that carry a house number and a street | 2,000 | not typed | | `--osm` (the OpenStreetMap file of the pack's day) |
| F | numbers inside ranges, as D, with the street's town | 2,000 | "number street, town" | 2 km | `--cousub` (the state's TIGER county subdivisions) |
| G | 300 of set C's houses | one case per key | key by key after the street name, up to the whole town | as C at 2 km | |
| H | searches that are not addresses, from the search file: names that begin with a number, a brand or category word after a number, two streets of one town whose boxes overlap ("a and b"), place names; and the fixed texts "76 gas", "5 guys", "84 lumber", "7 eleven", "5 below", "1 hotel", "11 hill", "40 lake", "main st" | 200 + 9 | as drawn, lower case | 2 km from the entry (a name, a place, the first street), else 2 km from a drawn town | |

Set A's files: `--county-points` is an SQLite file with a table `pts(id, src, county, geom, hn_raw, street, unit,
city, zip, lat, lon, status)` (county as a 5-digit FIPS code; `geom` says how the point was placed: `point`, a
building; `polygon-centroid`, a lot's centre; `csv`, a property point). The draw takes the ids of rows with
`status = 'ok'` in id order, a seeded sample, sorted. The typed number is `hn_raw` with its spaces collapsed, the
street as the layer writes it, the unit not typed, all lower case. The town typed is the postal town of the
point's ZIP in `--zip-towns` (CSV `zip, postal_city, county, county_fips3, lat, lon`), else the layer's own town,
else the postal town of the nearest ZIP centre. `--phone-points` is JSON: county FIPS -> `{name, lat, lon, how}`;
a county with no entry is counted and its cases are left out. Set E's draw needs pyosmium and shapely, set F's
pyshp and shapely (the address builder's environment has them).

**run** runs one cases file and keeps the app's answers as `out-<set>.jsonl` in the run folder, and records the
app, the pack, the seed and the files in `run.json` there. `--app current` runs the tree's code through
`BL_SLOT_WAIT=3600 sh tools/round/gradle.sh <key> :core:search-bench:bench --args="gauge run ..."`; it is for an
engineer's own runs, never for a gate or a comparison. A label runs a copy kept with the bench's `gauge keep`
under `data/gauge/apps/<label>/`, with the Java and the flags it recorded. Every path handed to the app is
absolute. Set E is not typed: its run measures the address file's pins against the outlines directly (shapely).

**report** writes `RESULT.json` into the run folder and prints a table. **compare** pairs the cases two runs share
and prints (and with `--out` writes `COMPARE.json`) per set: good to bad, bad to good, wrong to wrong (bad in both,
with another first row), the same; for set H the cases whose first row changed (its kind, title or second line).
For set E good means a pin within 10 m of its outline.

## How a search is judged

The first row of the list as the screen orders it, with the screen's note:

1. **exact first**: "Exact address", the typed number, within 150 m of the truth;
2. **estimate first**: "Estimated address", the typed number, within 250 m of the truth;
3. **neither**, split into: "Street only"; the typed number at another place (an exact row over 150 m or an
   estimated row over 250 m away); another row; an empty list.

"Number found" is the typed number in an exact or estimated first row, wherever it lies. Also counted: the rank of
the first right number row in the first ten (or none), the line "None in <town>. Nearest shown." under the field,
for estimates the median and 90th percentile of their distance and the share over 100 m, and the time a search
took (median, 95th percentile). Shares come with a 95 % interval (Wilson).

Each set is reported per typed form, and each form:

- **all**: the three outcomes on every truth;
- **by placement** of the truth: position outcomes on `structure` truth only (a building's own point); a lot's
  centre (`parcel`), a property point (`property`), a school list's geocode (`geocoded`), a stored point of the
  pack (`stored`) or a range's estimate (`estimate`) count for "number found" only;
- **by kind of county**: `county_grade` where the address file holds more than 5,000 points from sources other than
  OpenStreetMap, else `osm_only`;
- **by county**: counties with 30 cases or more only.

**Causes.** Each "neither" is asked of the address file directly, with the address builder's own street key: the
file holds the number near the truth under the typed key (a point within 150 m, or a range whose estimate lies
within 250 m): **search rule**, or **beyond the window** when no town was typed and the house lies more than 40 km
from the phone; it holds it near the truth only under another key: **spelling**; not at all: **no data**. Set E
reports **pin** (the file's point of the outline's number and street lies more than 10 m from the outline; within
1 km, else **no data**) with the shares inside and within 10 m. Set F also reports, of its right first rows, the
share whose second line names a township or borough the house is not in.

## Readings

None yet. Each reading adds a table here: the pack and app compared, the seed, and counts and shares only.
