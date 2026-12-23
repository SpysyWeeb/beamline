# The routes gauge

Two gauges and a count plan trips with the project's Python planner on real road data: the routes gauge, below, and the
ends gauge and the count of lights, each in its own section at the end.

The route sheet shows one card per route. "Fastest" is the quickest route of the set the planner asked (with Avoid
highways or Avoid tolls on, the quickest that keeps to a bound for the avoided road), "Simpler" is a card of its own
only when it has fewer real turns, and one card carries both names otherwise. The gauge counts how often those names are
true. It plans a list of trips with the project's Python planner (`packbuilder/routing/route_lib.py`) on real road data
and builds the cards with the planner's own rule for the sheet.

Code: `tools/gauge/route_gauge.py`. The public list of trips: `tools/gauge/public_trips.json`. Tests:
`tools/gauge/route_tests/test_route_gauge.py`.

## Privacy

A list of trips can hold private places. What the gauge prints and stores are counts, shares, times and lengths:
no name, no id of a trip or a place, no position. Every file it writes goes into a folder under the repository's
git-ignored `data/` folder; it refuses any other folder. A private list, and any figure from one, stays out of
tracked files, documents and issues.

## How to run it

It needs the routing Python (3.12 with the pinned engine package, as `packbuilder/routing` does) and a device folder
written by `packbuilder/routing/packs.py`. The public list needs the roads of Pennsylvania and Ohio.

```
<routing Python> -B tools/gauge/route_gauge.py names --device DIR --trips tools/gauge/public_trips.json [--options avoid_highways,avoid_tolls] --out RUN
<routing Python> -B tools/gauge/route_gauge.py compare RUN_A RUN_B
```

**names** plans every trip and writes two files into the run folder: `RESULT.json`, the counts below for all trips
and per class, with the options and the id of the road build; and `cards.json`, each trip's cards as numbers in the
order of the list, which `compare` reads.

**compare** pairs the same trips of two runs (two versions of the planner, two road builds, two sets of options) and
prints, per class and for all: how many trips came to a letter and how many went from it, in how many the number of
cards changed, and in how many the Fastest card's route is another one. It refuses two runs of different lists.

The tests use a scripted engine and need no roads, but they import the planner, so they run with the routing Python
too. The address gauge's own tests (`tools/gauge/tests`) are apart from them and need another Python.

```
<routing Python> -B -m unittest discover -s tools/gauge/route_tests -v
```

## What it builds

**The cards.** The planner's own rule for the route sheet (`route_lib.run_sheet`): the end is decided once, Simpler's
requests are asked once to that end, Fastest is the quickest of those routes (with an option: the quickest within the
bound for the avoided road, below), and Simpler is a card of its own only when it has fewer real turns; otherwise one
card carries both names. For the counts, two routes are the same when their lengths are within 1 m, their times within
0.5 s and their shapes have the same number of points. A destination of the public list is planned as a point of
interest (it may end in the place's own lot); the list holds no address line and no front door, so the end can differ
from the one the app picks for a search result.

**The set** is every route the planner sees for the sheet: the routes of all of Simpler's requests, alternates
included, with the same options and to the same end. When an option left no way, or the quickest of these routes uses
too much of the avoided road (more than the option's `fallback_when` in presets.json), the routes of Simpler's fallback
requests are in the set too.

**The allowed routes** are those of the set that keep to the planner's own bound for each avoided road
(`route_lib.sheet_bound`), held against the route of a plan with Fastest alone: when that route keeps within the road's
limit in presets.json, no more than the limit (within 1 m); when it is over the limit, up to 250 m more than it uses
(`sheet.avoid_over_km`). Without an option every route is allowed. The planner takes its bound from the first of
Simpler's requests, which asks for alternates too; the engine can, rarely, answer that one by another route than
Fastest's own request, and then the gauge's bound is not the planner's.

**Shown minutes** are the whole minutes the app writes on the card: rounded to the nearest minute, from half a minute
up. **Instructions** are every step of the guidance but the start and the arrival. **Real turns** are the
instructions that are a right or left turn, a sharp turn, a U-turn or a roundabout.

## What each count means

| Count | Of | Meaning |
|---|---|---|
| `planned`, `failed` | the list | trips with at least one card; trips without a route |
| `one_card`, `two_cards` | planned trips | how many cards the sheet shows |
| A | trips with a card named Fastest | that card shows more minutes than another card |
| B | trips with a card named Fastest | its route is not the quickest of the allowed routes: a quicker one exists that the card could have been |
| C | trips with a Fastest card and a Simpler card | Simpler does not have fewer instructions than Fastest (it can still save a real turn) |
| D | the same | Simpler has more real turns than Fastest |
| `E_instruction` | the same | Simpler saves exactly one instruction |
| `E_turn` | the same | Simpler saves exactly one real turn |
| `behind_quickest_s` | trips with a card named Fastest | seconds between its route and the quickest allowed one: the middle, the middle of the B trips, the largest |
| `left_out` | trips with a card named Fastest | how often a quicker route of the set was left out because it uses too much of an avoided road: quicker by 1 minute or more (`minute`), by 5 or more (`five_minutes`), and the largest difference in seconds (`largest_s`) |
| `plan_ms` | planned trips | time to plan all the cards of a trip on the PC: the middle and the worst tenth |

A, B and D are faults of the names; E says how little a second card can offer. With the present rule A, B and D must be
0: another number means that the planner no longer follows it, or, for B with an option, that the two bounds differ on
that trip ("The allowed routes" above). C is no fault: the planner counts real turns, so a Simpler card with fewer turns
can have as many instructions as Fastest or more (a keep, an exit or a new road name is an instruction and no turn), and
C says how often that is so. `left_out` is no fault either: it is the time the bound costs, as on a trip that starts or
ends on the avoided road. It is not all that the option costs, for the set holds only routes asked with the option on.
Without an option it is 0. Every share is written with its count and the number of trips it is a share of.

## The public list

130 trips between named public places of Pennsylvania and Ohio, in three classes: 50 `town` (2 to 10 km), 40 `middle`
(15 to 60 km) and 40 `long` (150 to 600 km, the trip between the two capitols among them), all measured in a straight
line. The places and trips were chosen by a written rule from the two states' published search files; the rule stands
in the file's `_about`. A place is kept as the rule gives it, so a trip can fail for a true reason: an airport's
airside building has no public road to it.

## What it cannot show

- A phone's planning time: `plan_ms` is a PC's, and compares two runs on the same PC only.
- A drive: the times are the engine's own, without traffic, and nothing says how a route feels at the wheel.
- The app's own planner: the gauge runs the Python one. The reference tests of `android/routing/core` hold the two
  equal.
- A route that no request asks for: B compares with the allowed routes of the set, not with every possible route.

## The ends gauge

The ends gauge counts where a trip to a typed address ends. It draws nothing itself: it takes the address gauge's
files (`docs/address-gauge.md`), the truth of each drawn address and the first row the app's own search gave for the
typed text. For each address whose first row is the right house it plans the same trip twice, once to the row as it is
tapped in the list and once to the same place saved, and looks at the two ends.

Code: `tools/gauge/ends_gauge.py`. Tests: `tools/gauge/route_tests/test_ends_gauge.py`, run as above.

### Privacy of the ends gauge

The drawn addresses are homes. `ends.jsonl` and `streets.json` hold positions and street names; everything the gauge
writes goes into a folder under the repository's git-ignored `data/` folder, and it refuses any other folder. What is
printed, and what `run.json` and `RESULT.json` hold, are counts, shares, times and distances taken together.

### Its steps

```
<builder Python> -B tools/gauge/ends_gauge.py streets --osm EXTRACT --truth TRUTH --out DIR
<routing Python> -B tools/gauge/ends_gauge.py run --device DIR --truth TRUTH --rows ROWS [--osm DIR/streets.json] --seed N --out RUN
<routing Python> -B tools/gauge/ends_gauge.py report --run RUN
<routing Python> -B tools/gauge/ends_gauge.py compare RUN_A RUN_B
```

`TRUTH` is a draw's `truth-<set>.jsonl`; `ROWS` is a run's `out-<set>.jsonl`, with the address gauge's `run.json`
beside it (it names the pack, whose search file is read too).

Two Pythons take part, because neither has everything: the address builder's Python reads an OpenStreetMap extract
(pyosmium) and has no engine; the routing Python has the engine and reads no extract. So the map's part is two steps
with a file between them.

**streets** (the address builder's Python) keeps the map's named streets within 600 m of each drawn address in
`streets.json`. One file serves every run on that draw or on a part of it, whatever the pack. Without it the counts that
need the map are left out.

**run** plans each address with Fastest from one beginning for both forms, 2 to 10 km from the house in a direction and
at a distance that the seed and the case give, and keeps both ends, the ends the planner could choose from, the last
named road and the seconds in `ends.jsonl`. It stops with a message when a column it reads is missing from the address
gauge's files, or when `streets.json` was made from another draw.

**report** writes `RESULT.json` and prints it. **compare** pairs the addresses two runs with one seed share (two packs,
two versions of the planner) and prints how many came to a count and how many went from it, and how many ends moved by
more than 5 m; the kind of row is the first run's. It refuses two runs made from different draws.

Every draw of a set uses the same case ids for other houses. So `streets.json` and `ends.jsonl` keep each house's point
beside its id, and the two refusals compare the points.

Every line of the truth file is one search. A draw types most houses in more than one way, and each way counts: for one
count per house, give a truth file with one typed form.

### The two forms

- **tapped**: the place the search screen makes of the row: its title, its second line, its category and its point.
- **saved**: that place saved as Home and handed back: the name "Home", and "title, second line" as its second line. A
  place saved under any other name of the driver's is tied the same way. A place saved under the title itself, which
  the save dialog proposes, hands back the tapped row's own words, so it ends where the tapped row ends.

How a place is tied to the road is the app's rule (`StopTies.kt`); the gauge has a Python copy of it. Both are tested on
the same file, `android/routing/testdata/stop_ties_cases.json`.

### What each of its counts means

Every count is given for all addresses and for each kind of first row: `address_row`, a row of the address file (its
category is "address"), and `street_row`, a street of the search file with the house number before its name (its
category is the street's road class).

| Count | Of | Meaning |
|---|---|---|
| `drawn`, `without_answer`, `other_first_row`, `right_house` | the draw | the last ones are planned; "right" is the address gauge's rule |
| `one_address`, `largest_apart_m` | addresses with both plans | the two forms end within 5 m of each other; the largest distance between them |
| `planned`, `failed` | addresses | plans with a route and without one, per form, as all that follows |
| `names_street` | plans | the form hands the planner the street its address names |
| `on_its_street` | plans | the last named road of the route is the address's street |
| `street_end_offered` | plans | the planner found an end on the named street to choose from |
| `over_50_m` | plans | the end is more than 50 m from the place's point |
| `freeway_end` | plans | the last road is a freeway's main line; it should be 0 |
| `arrival_side` | plans whose route came in with the house on the left, so that the arrival-side rule asked for another | how often the other route was kept, the seconds the kept route costs over the first, and how many cost more than the rule allows (it should be 0) |
| `estimates` | rows the app marks "Estimated address" | the side of the street the engine says the place is on, and the metres from the end to the estimate |
| `street_names` | the pack's street names, each once | names that read as "number street" by themselves |

With `--osm`, per form:

| Count | Of | Meaning |
|---|---|---|
| `end_to_street_m`, `within_15_m` | plans whose street the map has near the address | metres from the end to the nearest point of the address's street, by the map's geometry |
| `no_such_street`, `not_matched`, `matched` | plans | the planner was offered an end on the street (`matched`); it was not, though the map has the street within 300 m of the place (`not_matched`: also every form that names no street); the map has no such street there |
| `divided_house_on_left` | addresses beside a divided road: two one-way lines of one name within 60 m, one with the house on its right and one with it on its left, whichever street that is | the end lies on the line with the house on its left, across the road from it |

A street of the map or of the route is the address's street when the planner's key or the address builder's key of one
of its names is the same.

### What the ends gauge cannot show

- Whether the end is where a person can stop or walk in: it knows streets, not doors, fences or gates.
- A business or a pin: every place it plans to is a house.
- The app's own planner: it runs the Python one, as the routes gauge does.

## The count of lights

A measurement, no rule. The app shows the traffic lights of a guided route: those the routing engine marks, and those of
the search file's light table that stand at a junction of the route (`RouteLights.kt`, android/nav/session). The count
takes the Fastest route of each trip of a list, counts its lights in three ways, and holds each against the map's own
lights on that route.

Code: `tools/gauge/lights_count.py`. Tests: `tools/gauge/route_tests/test_lights_count.py`, run as above.

```
<builder Python> -B tools/gauge/lights_count.py map --osm EXTRACT [EXTRACT ...] --out DIR
<routing Python> -B tools/gauge/lights_count.py run --device DIR --search-pack SEARCH [SEARCH ...] --osm DIR/map_lights.json --trips tools/gauge/public_trips.json --class town --out RUN
```

As in the ends gauge two Pythons take part, with a file between them. **map** (the address builder's Python) keeps the
traffic lights of one or more extracts with the ids of the ways they are on, in `map_lights.json`; one file serves every
list of trips. **run** (the routing Python) plans and counts, and writes `RESULT.json`: counts and shares per class and
in all, nothing of a trip. `SEARCH` is a state's `search.sqlite`; the public list needs Pennsylvania's and Ohio's. `run`
stops when a search file was built from an extract that `map` did not read. `--class` takes one or more classes; without
it all are counted. Road data, search files and extracts should be of one day: a way whose id has changed since has no
lights here. Both steps write only under the repository's git-ignored `data/` folder.

### The three ways and the map

- **engine**: the engine's marks along the route's own edges, on a junction or on the road before one, asked as the app
  asks them (`trace_attributes`, `edge_walk`): a leg of more than 150 km in pieces, and a piece that begins at a cut is
  read by the places in the answer's own shape, for its numbers can run ahead of the route's.
- **engine_junctions**: of those, the marks on a junction only.
- **app**: what the app shows: the engine's marks and the search file's lights joined to them. It is a Python copy of
  `RouteLights.build` with the same names for its numbers; a change there is to be made here too.
- **map**: the map's nodes tagged `highway=traffic_signals` that are on a way the route drives and within 5 m of the piece
  of the route driven on that way. So the light of a road on a bridge above does not count. The signals of pedestrian
  crossings that are not tagged so are counted apart, as **crossings**.

In all of them, marks less than 30 m after the one before them along the route are one light, as in the app. A light is
found, or is in the map, when a mark of the one is less than 30 m along the route from a mark of the other.

| Count | Meaning |
|---|---|
| `trips` | `counted`; `outside`: the route leaves the area of the given search files, so its lights are not known; `no_route`; `not_walked`: the engine could not follow its own route. Only the first are in the other counts |
| `map` | the lights on the routes, by kind, and their nodes before they are taken together |
| `crossings` | crossings' signals 30 m or more from every light of the map, and the nodes of all crossings' signals |
| `lights` | the lights that way counts |
| `found` | the map's lights it finds |
| `not_in_map` | its lights that are not among the map's lights on the route |
| `at_crossing` | those of them that stand at a signal of `crossings` |

By kind: a light of the map is a `junction` (three or more roads for cars leave from the node) or on the `road` (a stop
line before a junction, a light between junctions). A counted light is known by a mark on a junction (`junction_mark`),
by a mark on the road only (`road_mark`), or by the search file only (`pack`).

### What the count cannot show

- Whether a light of `not_in_map` is wrong. The search file's lights are joined because many are drawn on the cross
  street's side of a junction: that light is real, and the map's lights here are only those on the driven ways.
- Which way a light faces: a light of the map that is tagged for the other direction counts too, and the engine leaves it
  out.
- A light the map does not have.
