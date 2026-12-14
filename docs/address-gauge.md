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

Each reading adds a section here: the app and the packs read, the seeds, and counts and shares only. A share is
written "count = percent [95 % interval]". PA and OH name the two packs by their state code.

### First reading, 2026-12-14: app 0.1.45

- App: the search code of release 0.1.45, as a kept copy (`run --app 0.1.45`), not the working tree.
- Packs: us-pa-202612110638 and us-oh-202612110638, both built on 2026-12-11 from OpenStreetMap's data of 2026-12-10.
  Each pack is read alone. OH's address file holds OpenStreetMap points and census ranges only, so its set C has
  1,000 houses of one kind of source instead of 3,000 of three.
- Seeds: 2028 and the fresh seed 131538996, for both packs. PA: sets A to H. OH: sets B to F (set A needs county
  address points, which were at hand for PA only; sets G and H were read on PA only).
- The app's code answered every search of every set (an empty list counts as an answer).
- The gauge's rows for ten texts typed at one position were compared with the app's on a device (the first three
  rows, with title, second line and note): 9 of 10 were equal as they were, and the tenth was equal once two rows
  from a second pack installed on the device were set aside (a gauge run reads one pack). Of the line under the
  field the gauge's output holds only whether a place was named, not the place's word: that much agreed for all
  ten.

#### The three outcomes

"typed" is how the search was typed: `town` number, street and town (with the state code in set A); `bare` number
and street; `zip` number, street and ZIP (set A rows without a ZIP have no such search); `list` the address as the
school list writes it; `key` set G, one search per key typed after the street name. `@2km`, `@10km` and `@60km`:
how far the phone stood from the house. n is the number of searches. The outcomes are those of "How a search is
judged" above.

| state | set | typed | seed | n | exact first | estimate first | neither |
|---|---|---|---|---:|---|---|---|
| PA | A | town | 2028 | 2000 | 673 = 33.7 % [31.6, 35.8] | 919 = 46.0 % [43.8, 48.1] | 408 = 20.4 % [18.7, 22.2] |
| PA | A | town | fresh | 2000 | 647 = 32.4 % [30.3, 34.4] | 936 = 46.8 % [44.6, 49.0] | 417 = 20.8 % [19.1, 22.7] |
| PA | A | bare | 2028 | 2000 | 669 = 33.5 % [31.4, 35.5] | 676 = 33.8 % [31.8, 35.9] | 655 = 32.8 % [30.7, 34.8] |
| PA | A | bare | fresh | 2000 | 644 = 32.2 % [30.2, 34.3] | 692 = 34.6 % [32.5, 36.7] | 664 = 33.2 % [31.2, 35.3] |
| PA | A | zip | 2028 | 1568 | 613 = 39.1 % [36.7, 41.5] | 670 = 42.7 % [40.3, 45.2] | 285 = 18.2 % [16.3, 20.2] |
| PA | A | zip | fresh | 1512 | 576 = 38.1 % [35.7, 40.6] | 659 = 43.6 % [41.1, 46.1] | 277 = 18.3 % [16.5, 20.3] |
| PA | B | list | 2028 | 500 | 236 = 47.2 % [42.9, 51.6] | 136 = 27.2 % [23.5, 31.3] | 128 = 25.6 % [22.0, 29.6] |
| PA | B | list | fresh | 500 | 227 = 45.4 % [41.1, 49.8] | 133 = 26.6 % [22.9, 30.6] | 140 = 28.0 % [24.2, 32.1] |
| PA | C | town@2km | 2028 | 3000 | 2606 = 86.9 % [85.6, 88.0] | 0 = 0.0 % [0.0, 0.1] | 394 = 13.1 % [12.0, 14.4] |
| PA | C | town@2km | fresh | 3000 | 2617 = 87.2 % [86.0, 88.4] | 0 = 0.0 % [0.0, 0.1] | 383 = 12.8 % [11.6, 14.0] |
| PA | C | bare@2km | 2028 | 3000 | 2689 = 89.6 % [88.5, 90.7] | 31 = 1.0 % [0.7, 1.5] | 280 = 9.3 % [8.3, 10.4] |
| PA | C | bare@2km | fresh | 3000 | 2683 = 89.4 % [88.3, 90.5] | 34 = 1.1 % [0.8, 1.6] | 283 = 9.4 % [8.4, 10.5] |
| PA | C | town@60km | 2028 | 3000 | 2709 = 90.3 % [89.2, 91.3] | 0 = 0.0 % [0.0, 0.1] | 291 = 9.7 % [8.7, 10.8] |
| PA | C | town@60km | fresh | 3000 | 2707 = 90.2 % [89.1, 91.2] | 0 = 0.0 % [0.0, 0.1] | 293 = 9.8 % [8.8, 10.9] |
| PA | C | bare@60km | 2028 | 3000 | 2405 = 80.2 % [78.7, 81.6] | 19 = 0.6 % [0.4, 1.0] | 576 = 19.2 % [17.8, 20.6] |
| PA | C | bare@60km | fresh | 3000 | 2447 = 81.6 % [80.1, 82.9] | 16 = 0.5 % [0.3, 0.9] | 537 = 17.9 % [16.6, 19.3] |
| PA | D | bare@2km | 2028 | 1000 | 0 = 0.0 % [0.0, 0.4] | 824 = 82.4 % [79.9, 84.6] | 176 = 17.6 % [15.4, 20.1] |
| PA | D | bare@2km | fresh | 1000 | 1 = 0.1 % [0.0, 0.6] | 825 = 82.5 % [80.0, 84.7] | 174 = 17.4 % [15.2, 19.9] |
| PA | D | bare@10km | 2028 | 1000 | 0 = 0.0 % [0.0, 0.4] | 715 = 71.5 % [68.6, 74.2] | 285 = 28.5 % [25.8, 31.4] |
| PA | D | bare@10km | fresh | 1000 | 0 = 0.0 % [0.0, 0.4] | 734 = 73.4 % [70.6, 76.0] | 266 = 26.6 % [24.0, 29.4] |
| PA | F | town | 2028 | 2000 | 3 = 0.1 % [0.1, 0.4] | 1905 = 95.2 % [94.2, 96.1] | 92 = 4.6 % [3.8, 5.6] |
| PA | F | town | fresh | 2000 | 0 = 0.0 % [0.0, 0.2] | 1921 = 96.0 % [95.1, 96.8] | 79 = 4.0 % [3.2, 4.9] |
| PA | G | key | 2028 | 3934 | 1989 = 50.6 % [49.0, 52.1] | 14 = 0.4 % [0.2, 0.6] | 1931 = 49.1 % [47.5, 50.6] |
| PA | G | key | fresh | 4082 | 2074 = 50.8 % [49.3, 52.3] | 21 = 0.5 % [0.3, 0.8] | 1987 = 48.7 % [47.1, 50.2] |
| OH | B | list | 2028 | 500 | 27 = 5.4 % [3.7, 7.7] | 213 = 42.6 % [38.3, 47.0] | 260 = 52.0 % [47.6, 56.3] |
| OH | B | list | fresh | 500 | 32 = 6.4 % [4.6, 8.9] | 205 = 41.0 % [36.8, 45.4] | 263 = 52.6 % [48.2, 56.9] |
| OH | C | town@2km | 2028 | 1000 | 894 = 89.4 % [87.3, 91.2] | 1 = 0.1 % [0.0, 0.6] | 105 = 10.5 % [8.7, 12.6] |
| OH | C | town@2km | fresh | 1000 | 907 = 90.7 % [88.7, 92.3] | 0 = 0.0 % [0.0, 0.4] | 93 = 9.3 % [7.7, 11.3] |
| OH | C | bare@2km | 2028 | 1000 | 912 = 91.2 % [89.3, 92.8] | 7 = 0.7 % [0.3, 1.4] | 81 = 8.1 % [6.6, 10.0] |
| OH | C | bare@2km | fresh | 1000 | 910 = 91.0 % [89.1, 92.6] | 17 = 1.7 % [1.1, 2.7] | 73 = 7.3 % [5.8, 9.1] |
| OH | C | town@60km | 2028 | 1000 | 903 = 90.3 % [88.3, 92.0] | 1 = 0.1 % [0.0, 0.6] | 96 = 9.6 % [7.9, 11.6] |
| OH | C | town@60km | fresh | 1000 | 911 = 91.1 % [89.2, 92.7] | 0 = 0.0 % [0.0, 0.4] | 89 = 8.9 % [7.3, 10.8] |
| OH | C | bare@60km | 2028 | 1000 | 871 = 87.1 % [84.9, 89.0] | 5 = 0.5 % [0.2, 1.2] | 124 = 12.4 % [10.5, 14.6] |
| OH | C | bare@60km | fresh | 1000 | 870 = 87.0 % [84.8, 88.9] | 10 = 1.0 % [0.5, 1.8] | 120 = 12.0 % [10.1, 14.2] |
| OH | D | bare@2km | 2028 | 1000 | 0 = 0.0 % [0.0, 0.4] | 736 = 73.6 % [70.8, 76.2] | 264 = 26.4 % [23.8, 29.2] |
| OH | D | bare@2km | fresh | 1000 | 2 = 0.2 % [0.1, 0.7] | 768 = 76.8 % [74.1, 79.3] | 230 = 23.0 % [20.5, 25.7] |
| OH | D | bare@10km | 2028 | 1000 | 0 = 0.0 % [0.0, 0.4] | 672 = 67.2 % [64.2, 70.0] | 328 = 32.8 % [30.0, 35.8] |
| OH | D | bare@10km | fresh | 1000 | 2 = 0.2 % [0.1, 0.7] | 705 = 70.5 % [67.6, 73.2] | 293 = 29.3 % [26.6, 32.2] |
| OH | F | town | 2028 | 2000 | 0 = 0.0 % [0.0, 0.2] | 1903 = 95.2 % [94.1, 96.0] | 97 = 4.9 % [4.0, 5.9] |
| OH | F | town | fresh | 2000 | 0 = 0.0 % [0.0, 0.2] | 1888 = 94.4 % [93.3, 95.3] | 112 = 5.6 % [4.7, 6.7] |

#### "Neither", by kind and by cause

Counts of the searches whose outcome was "neither": what the first row was (street only; the typed number at another
place; another row; an empty list), and why, asked of the address file (see "Causes" above).

| state | set | typed | seed | neither | street only | number elsewhere | other row | empty list | search rule | spelling | no data | beyond the window |
|---|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| PA | A | town | 2028 | 408 | 182 | 133 | 93 | 0 | 205 | 71 | 132 | 0 |
| PA | A | town | fresh | 417 | 183 | 128 | 106 | 0 | 212 | 77 | 128 | 0 |
| PA | A | bare | 2028 | 655 | 402 | 219 | 31 | 3 | 409 | 111 | 132 | 3 |
| PA | A | bare | fresh | 664 | 391 | 230 | 40 | 3 | 426 | 106 | 128 | 4 |
| PA | A | zip | 2028 | 285 | 139 | 94 | 51 | 1 | 140 | 55 | 90 | 0 |
| PA | A | zip | fresh | 277 | 135 | 90 | 52 | 0 | 129 | 51 | 97 | 0 |
| PA | B | list | 2028 | 128 | 56 | 49 | 23 | 0 | 44 | 37 | 47 | 0 |
| PA | B | list | fresh | 140 | 58 | 57 | 25 | 0 | 47 | 39 | 54 | 0 |
| PA | C | town@2km | 2028 | 394 | 273 | 18 | 103 | 0 | 394 | 0 | 0 | 0 |
| PA | C | town@2km | fresh | 383 | 248 | 16 | 119 | 0 | 383 | 0 | 0 | 0 |
| PA | C | bare@2km | 2028 | 280 | 160 | 92 | 14 | 14 | 280 | 0 | 0 | 0 |
| PA | C | bare@2km | fresh | 283 | 187 | 63 | 20 | 13 | 283 | 0 | 0 | 0 |
| PA | C | town@60km | 2028 | 291 | 225 | 14 | 52 | 0 | 291 | 0 | 0 | 0 |
| PA | C | town@60km | fresh | 293 | 217 | 15 | 61 | 0 | 293 | 0 | 0 | 0 |
| PA | C | bare@60km | 2028 | 576 | 207 | 330 | 25 | 14 | 0 | 0 | 0 | 576 |
| PA | C | bare@60km | fresh | 537 | 248 | 242 | 34 | 13 | 0 | 0 | 0 | 537 |
| PA | D | bare@2km | 2028 | 176 | 147 | 23 | 6 | 0 | 176 | 0 | 0 | 0 |
| PA | D | bare@2km | fresh | 174 | 137 | 34 | 2 | 1 | 174 | 0 | 0 | 0 |
| PA | D | bare@10km | 2028 | 285 | 226 | 53 | 6 | 0 | 285 | 0 | 0 | 0 |
| PA | D | bare@10km | fresh | 266 | 199 | 61 | 5 | 1 | 266 | 0 | 0 | 0 |
| PA | F | town | 2028 | 92 | 52 | 12 | 28 | 0 | 92 | 0 | 0 | 0 |
| PA | F | town | fresh | 79 | 53 | 1 | 25 | 0 | 79 | 0 | 0 | 0 |
| PA | G | key | 2028 | 1931 | 736 | 97 | 1098 | 0 | 1931 | 0 | 0 | 0 |
| PA | G | key | fresh | 1987 | 797 | 90 | 1096 | 4 | 1987 | 0 | 0 | 0 |
| OH | B | list | 2028 | 260 | 54 | 54 | 152 | 0 | 171 | 31 | 58 | 0 |
| OH | B | list | fresh | 263 | 38 | 78 | 147 | 0 | 149 | 39 | 75 | 0 |
| OH | C | town@2km | 2028 | 105 | 77 | 6 | 22 | 0 | 105 | 0 | 0 | 0 |
| OH | C | town@2km | fresh | 93 | 72 | 10 | 11 | 0 | 93 | 0 | 0 | 0 |
| OH | C | bare@2km | 2028 | 81 | 59 | 18 | 4 | 0 | 81 | 0 | 0 | 0 |
| OH | C | bare@2km | fresh | 73 | 53 | 16 | 4 | 0 | 73 | 0 | 0 | 0 |
| OH | C | town@60km | 2028 | 96 | 76 | 6 | 14 | 0 | 96 | 0 | 0 | 0 |
| OH | C | town@60km | fresh | 89 | 71 | 10 | 8 | 0 | 89 | 0 | 0 | 0 |
| OH | C | bare@60km | 2028 | 124 | 70 | 45 | 9 | 0 | 0 | 0 | 0 | 124 |
| OH | C | bare@60km | fresh | 120 | 67 | 47 | 6 | 0 | 0 | 0 | 0 | 120 |
| OH | D | bare@2km | 2028 | 264 | 239 | 12 | 11 | 2 | 264 | 0 | 0 | 0 |
| OH | D | bare@2km | fresh | 230 | 200 | 14 | 11 | 5 | 230 | 0 | 0 | 0 |
| OH | D | bare@10km | 2028 | 328 | 291 | 24 | 11 | 2 | 328 | 0 | 0 | 0 |
| OH | D | bare@10km | fresh | 293 | 259 | 22 | 7 | 5 | 293 | 0 | 0 | 0 |
| OH | F | town | 2028 | 97 | 90 | 4 | 3 | 0 | 97 | 0 | 0 | 0 |
| OH | F | town | fresh | 112 | 95 | 2 | 15 | 0 | 112 | 0 | 0 | 0 |

#### Set A typed with the town: all truth and structure truth

"all" counts every drawn point; "structure" only the points placed on a building (the others are a lot's centre or
a property point), the base for later readings. An earlier one-off count of the same 2,000 searches of seed 2028
(an older app and pack) read 34 / 46 / 20 %: this reading lies within 3 points of each, and none of the 2,000
searches has another outcome.

| seed | truth | n | exact first | estimate first | neither |
|---|---|---:|---|---|---|
| 2028 | all | 2000 | 673 = 33.7 % [31.6, 35.8] | 919 = 46.0 % [43.8, 48.1] | 408 = 20.4 % [18.7, 22.2] |
| 2028 | structure | 1601 | 435 = 27.2 % [25.0, 29.4] | 838 = 52.3 % [49.9, 54.8] | 328 = 20.5 % [18.6, 22.5] |
| fresh | all | 2000 | 647 = 32.4 % [30.3, 34.4] | 936 = 46.8 % [44.6, 49.0] | 417 = 20.8 % [19.1, 22.7] |
| fresh | structure | 1627 | 438 = 26.9 % [24.8, 29.1] | 868 = 53.3 % [50.9, 55.8] | 321 = 19.7 % [17.9, 21.7] |

#### Set E: the pins of the address file against building outlines

Outlines: OpenStreetMap buildings with a house number and a street, drawn from the file of the pack's day. Pin
held: the address file has a point of that number and street within 1 km of the outline. The shares and distances
that follow are of the held pins; the distance is from the pin to the outline (0 inside).

| state | seed | outlines | pin held (within 1 km) | within 10 m of the outline | inside the outline | distance median / 90th percentile |
|---|---|---:|---:|---|---|---|
| PA | 2028 | 2000 | 1997 | 477 = 23.9 % [22.1, 25.8] | 217 = 10.9 % [9.6, 12.3] | 40.0 m / 142.3 m |
| PA | fresh | 1999 | 1993 | 451 = 22.6 % [20.8, 24.5] | 206 = 10.3 % [9.1, 11.7] | 39.6 m / 147.0 m |
| OH | 2028 | 2000 | 1990 | 634 = 31.9 % [29.8, 33.9] | 290 = 14.6 % [13.1, 16.2] | 23.7 m / 89.7 m |
| OH | fresh | 2000 | 1986 | 661 = 33.3 % [31.2, 35.4] | 322 = 16.2 % [14.7, 17.9] | 23.6 m / 91.7 m |

#### Set F: the second line

Of the searches whose first row was right and whose house lies in a known township or borough, how many second
lines name a township or borough the house is not in.

| state | seed | right first rows checked | second line names a township or borough the house is not in |
|---|---|---:|---|
| PA | 2028 | 1907 | 71 = 3.7 % [3.0, 4.7] |
| PA | fresh | 1921 | 54 = 2.8 % [2.2, 3.6] |
| OH | 2028 | 1903 | 12 = 0.6 % [0.4, 1.1] |
| OH | fresh | 1888 | 14 = 0.7 % [0.4, 1.2] |

#### Set H: searches that are not addresses (PA)

How many put an address row first. `number_name`: a name that begins with a number; `number_word`: a number and a
brand or category word; `crossing`: "a and b" of two streets of one town; `place`: a place name; `fixed`: the nine
fixed texts.

| kind of search | n | address row first, seed 2028 | address row first, fresh seed |
|---|---:|---|---|
| number_name | 50 | 1 = 2.0 % [0.4, 10.5] | 0 = 0.0 % [0.0, 7.1] |
| number_word | 50 | 3 = 6.0 % [2.1, 16.2] | 0 = 0.0 % [0.0, 7.1] |
| crossing | 50 | 0 = 0.0 % [0.0, 7.1] | 0 = 0.0 % [0.0, 7.1] |
| place | 50 | 0 = 0.0 % [0.0, 7.1] | 0 = 0.0 % [0.0, 7.1] |
| fixed | 9 | 1 = 11.1 % [2.0, 43.5] | 2 = 22.2 % [6.3, 54.7] |

#### Search time

As the bench measures one search and the merge, on a desktop PC, with the search file opened and warmed once as the
app does: the number of searches, and the median and 95th percentile in milliseconds, per set and over all typed
searches.

| state | set | seed 2028: searches, median / 95th percentile ms | fresh seed: searches, median / 95th percentile ms |
|---|---|---|---|
| PA | A | 5568, 4.1 / 20.3 | 5512, 4.2 / 18.6 |
| PA | B | 500, 3.1 / 33.3 | 500, 3.1 / 25.8 |
| PA | C | 12000, 4.8 / 22.3 | 12000, 4.9 / 19.8 |
| PA | D | 2000, 10.2 / 17.5 | 2000, 9.7 / 15.8 |
| PA | F | 2000, 2.7 / 15.2 | 2000, 2.6 / 15.0 |
| PA | G | 3934, 17.1 / 56.3 | 4082, 22.4 / 57.1 |
| PA | H | 209, 2.8 / 89.8 | 209, 2.8 / 83.4 |
| PA | all | 26211, 5.6 / 43.9 | 26303, 5.7 / 44.0 |
| OH | B | 500, 13.2 / 30.0 | 500, 12.2 / 29.6 |
| OH | C | 4000, 3.3 / 11.9 | 4000, 3.2 / 10.7 |
| OH | D | 2000, 7.0 / 12.9 | 2000, 6.9 / 13.0 |
| OH | F | 2000, 1.8 / 12.4 | 2000, 1.9 / 14.0 |
| OH | all | 8500, 3.6 / 17.1 | 8500, 3.6 / 16.1 |

The two seeds compared, figure by figure (203 pairs, a count in the "neither" table taken as a share of the
searches of its row): three pairs of 95 % intervals do not overlap.
PA set C `bare@60km`, the typed number at another place: 330 against 242 of 3,000; PA set F, the typed number at
another place: 12 against 1 of 2,000; OH set F, another row: 3 against 15 of 2,000 (seed 2028 against the fresh
seed). The intervals of every other pair overlap.

### Second reading, 2026-12-14: the build for 0.1.46 against 0.1.45

- App: the search code of the build for 0.1.46 (the address answer of rule S4 in `docs/architecture.md`, item 55
  in `docs/next-round.md`) as a kept copy, against the kept copy of 0.1.45; the two run the same cases.
- Packs: the first reading's, us-pa-202612110638 and us-oh-202612110638, each read alone.
- Seeds: PA 2028 (the first reading's draw: 0.1.45's figures on it below are the first reading's) and the fresh
  seed 1758341931 ("fresh" in this section), sets A, B, C, D, F, G and H; OH 2028, sets B, C, D and F.
- Both apps answered every search of every set.
- Not covered: two state maps merged in one list (a run reads one pack; the merge is checked by the unit tests and
  by searches typed on an emulator with four state maps installed: Delaware, New York, Ohio and Pennsylvania), and
  the app on a phone.

#### Right first

"right first" is an exact or an estimated first row at the right place, the first two outcomes of "How a search is
judged" together. The typed forms are those of the first reading.

| state | set | typed | seed | n | 0.1.45 | build for 0.1.46 |
|---|---|---|---|---:|---|---|
| PA | A | town | 2028 | 2000 | 1592 = 79.6 % [77.8, 81.3] | 1724 = 86.2 % [84.6, 87.6] |
| PA | A | town | fresh | 2000 | 1587 = 79.3 % [77.5, 81.1] | 1725 = 86.2 % [84.7, 87.7] |
| PA | A | bare | 2028 | 2000 | 1345 = 67.2 % [65.2, 69.3] | 1619 = 81.0 % [79.2, 82.6] |
| PA | A | bare | fresh | 2000 | 1320 = 66.0 % [63.9, 68.0] | 1609 = 80.5 % [78.7, 82.1] |
| PA | A | zip | 2028 | 1568 | 1283 = 81.8 % [79.8, 83.7] | 1377 = 87.8 % [86.1, 89.3] |
| PA | A | zip | fresh | 1534 | 1253 = 81.7 % [79.7, 83.5] | 1348 = 87.9 % [86.1, 89.4] |
| PA | B | list | 2028 | 500 | 372 = 74.4 % [70.4, 78.0] | 417 = 83.4 % [79.9, 86.4] |
| PA | B | list | fresh | 500 | 383 = 76.6 % [72.7, 80.1] | 410 = 82.0 % [78.4, 85.1] |
| PA | C | town@2km | 2028 | 3000 | 2606 = 86.9 % [85.6, 88.0] | 2983 = 99.4 % [99.1, 99.6] |
| PA | C | town@2km | fresh | 3000 | 2589 = 86.3 % [85.0, 87.5] | 2995 = 99.8 % [99.6, 99.9] |
| PA | C | bare@2km | 2028 | 3000 | 2720 = 90.7 % [89.6, 91.7] | 2966 = 98.9 % [98.4, 99.2] |
| PA | C | bare@2km | fresh | 3000 | 2729 = 91.0 % [89.9, 91.9] | 2975 = 99.2 % [98.8, 99.4] |
| PA | C | town@60km | 2028 | 3000 | 2709 = 90.3 % [89.2, 91.3] | 2962 = 98.7 % [98.3, 99.1] |
| PA | C | town@60km | fresh | 3000 | 2697 = 89.9 % [88.8, 90.9] | 2962 = 98.7 % [98.3, 99.1] |
| PA | C | bare@60km | 2028 | 3000 | 2424 = 80.8 % [79.4, 82.2] | 2481 = 82.7 % [81.3, 84.0] |
| PA | C | bare@60km | fresh | 3000 | 2430 = 81.0 % [79.6, 82.4] | 2460 = 82.0 % [80.6, 83.3] |
| PA | D | bare@2km | 2028 | 1000 | 824 = 82.4 % [79.9, 84.6] | 984 = 98.4 % [97.4, 99.0] |
| PA | D | bare@2km | fresh | 1000 | 848 = 84.8 % [82.4, 86.9] | 990 = 99.0 % [98.2, 99.5] |
| PA | D | bare@10km | 2028 | 1000 | 715 = 71.5 % [68.6, 74.2] | 944 = 94.4 % [92.8, 95.7] |
| PA | D | bare@10km | fresh | 1000 | 763 = 76.3 % [73.6, 78.8] | 939 = 93.9 % [92.2, 95.2] |
| PA | F | town | 2028 | 2000 | 1908 = 95.4 % [94.4, 96.2] | 1984 = 99.2 % [98.7, 99.5] |
| PA | F | town | fresh | 2000 | 1898 = 94.9 % [93.8, 95.8] | 1991 = 99.6 % [99.1, 99.8] |
| PA | G | key | 2028 | 3934 | 2003 = 50.9 % [49.4, 52.5] | 3786 = 96.2 % [95.6, 96.8] |
| PA | G | key | fresh | 4126 | 2242 = 54.3 % [52.8, 55.9] | 4010 = 97.2 % [96.6, 97.7] |
| OH | B | list | 2028 | 500 | 240 = 48.0 % [43.7, 52.4] | 404 = 80.8 % [77.1, 84.0] |
| OH | C | town@2km | 2028 | 1000 | 895 = 89.5 % [87.4, 91.3] | 994 = 99.4 % [98.7, 99.7] |
| OH | C | bare@2km | 2028 | 1000 | 919 = 91.9 % [90.0, 93.4] | 980 = 98.0 % [96.9, 98.7] |
| OH | C | town@60km | 2028 | 1000 | 904 = 90.4 % [88.4, 92.1] | 992 = 99.2 % [98.4, 99.6] |
| OH | C | bare@60km | 2028 | 1000 | 876 = 87.6 % [85.4, 89.5] | 883 = 88.3 % [86.2, 90.1] |
| OH | D | bare@2km | 2028 | 1000 | 736 = 73.6 % [70.8, 76.2] | 953 = 95.3 % [93.8, 96.4] |
| OH | D | bare@10km | 2028 | 1000 | 672 = 67.2 % [64.2, 70.0] | 936 = 93.6 % [91.9, 95.0] |
| OH | F | town | 2028 | 2000 | 1903 = 95.2 % [94.1, 96.0] | 1963 = 98.2 % [97.5, 98.7] |

Set A typed with the town, structure truth: 1382 of 1601 = 86.3 % [84.6, 87.9] on seed 2028 (0.1.45 in the first
reading: 435 + 838 = 1273 = 79.5 % [77.5, 81.4]) and 1392 of 1605 = 86.7 % [85.0, 88.3] on the fresh seed (0.1.45:
1284 = 80.0 % [78.0, 81.9]).

#### Right to wrong, "Street only", a wrong house first

- Right first with 0.1.45 and not with the build, the same search (PA: seed 2028 and the fresh seed): set A typed
  with the town 8 and 10 of 2000, bare 5 and 6, with the ZIP 5 of 1568 and 0 of 1534; set B 3 and 11 of 500; set C
  of 3000, from 2 km bare 1 and 1 and with the town 6 and 1, from 60 km bare 1 and 7 and with the town 24 and 29;
  set D of 1000, 1 and 1 from 2 km and 2 and 4 from 10 km; set F 6 and 2 of 2000; set G 7 of 3934 and 5 of 4126.
  The other way (right first with the build and not with 0.1.45), the same forms in the same order: 140 and 148,
  279 and 295, 99 and 95; 48 and 38; 247 and 247, 383 and 407, 58 and 37, 277 and 294; 161 and 143, 231 and 180;
  82 and 95; 1790 and 1773. OH (seed 2028): set B 4 of 500, set C typed with the town 1 of 1000 from 2 km and 2
  from 60 km, set C bare 0 from 2 km and 1 from 60 km, set D 0 from 2 km and 2 from 10 km, set F 0 of 2000.
- "Street only" first, 0.1.45 against the build (PA: seed 2028 and the fresh seed): set A bare 402 / 102 and
  419 / 108 of 2000, with the town 182 / 83 and 180 / 80; set C bare of 3000, from 2 km 160 / 2 and 180 / 2, from
  60 km 207 / 138 and 223 / 170; set D of 1000, from 2 km 147 / 0 and 136 / 2, from 10 km 226 / 1 and 185 / 1;
  set G 736 / 47 of 3934 and 663 / 60 of 4126. OH set D 239 / 40 of 1000 from 2 km and 291 / 40 from 10 km.
- A wrong house first (the typed number at another place), the forms with no town, 0.1.45 against the build, seed
  2028 and the fresh seed: PA set A bare 219 / 263 and 232 / 271; set C bare from 2 km 92 / 28 and 67 / 20, from
  60 km 330 / 348 and 311 / 338; set D from 2 km 23 / 16 and 13 / 8, from 10 km 53 / 55 and 47 / 59; set G 97 / 46
  and 54 / 25; OH set D 12 / 5 from 2 km and 24 / 22 from 10 km. Where it rises, right first rises more: fewer
  searches end with "Street only", another row or an empty list first.
- Set H: the first row is 0.1.45's in 200 of 200 drawn searches and in the 9 fixed texts, on both seeds.

#### Search time

The two apps ran back to back on the same PC, busy with other work, so the times lie above the first reading's.
The 95th percentile over all typed PA searches, the file warmed, 0.1.45 against the build: 47.8 and 48.4 ms on
seed 2028, 48.2 and 49.7 ms on the fresh seed.
