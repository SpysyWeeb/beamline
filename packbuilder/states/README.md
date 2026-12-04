# The state table

`states.json` holds one entry for each of the 50 states and the District of Columbia: 51 entries,
keyed by the postal code in lower case (`pa`, `dc`, ...). The territories (Puerto Rico, Guam, the
U.S. Virgin Islands, American Samoa, the Northern Mariana Islands) are not in it. It is made by a
program from three published inputs and committed; nobody edits it by hand.

| Field | What it is |
|---|---|
| `usps`, `fips`, `name` | postal code, two-digit Census state code, name |
| `slug` | the name in lower case with spaces as hyphens (`new-york`, `district-of-columbia`): Geofabrik's folder and file name for the state's extract (`<base>/<slug>/<slug>-latest.osm.pbf`) |
| `iso` | `US-` and the postal code, the state's ISO 3166-2 code |
| `osm_relation` | the OpenStreetMap relation of the state's boundary (admin_level 4) whose `ISO3166-2` tag is `iso` |
| `counties` | the three-digit Census codes of the state's counties and county equivalents, sorted (3,144 in all; Connecticut has its 9 planning regions, 110 to 190; Virginia its 95 counties and 38 independent cities) |
| `counties_unorganized` | those of `counties` that have no county boundary of their own, sorted: every Census Area (county file LSAD 05; Alaska's 11) and the one county equivalent of a state that has only one (the District of Columbia's 001); `[]` for the other 49 states |
| `bbox` | [west, south, east, north] of the state's outline in the Census state file, rounded outward to 0.01 degree |
| `mid_lat` | the middle of the rounded `bbox`'s south and north, (south + north) / 2, rounded half up to a whole degree (Pennsylvania: 41) |

`source` names the two Census files with their SHA-256 and the day the relation ids were read.

`counties_unorganized` exists because the builders' checks compare county counts with the county
boundaries found in OpenStreetMap. A Census Area is a part of Alaska's Unorganized Borough that the
Census Bureau draws for its statistics only: it has no government and no boundary of its own, so
OpenStreetMap maps Alaska's boroughs but not its Census Areas; and the District of Columbia is
its own single county equivalent, so there is no county boundary inside it.

## Who reads it

Every builder reads it (map, routing, search, addresses, pack assembly and the catalog's state
shapes) instead of a list of states of its own (names, extract names, county lists, boundary
relations). There is no shared module: a
reader opens `packbuilder/states/states.json` from the repository root with the standard library.
The file is exported to the packs repository with the builders (`tools/export_packs_repo.py`); the
programs and tests in this folder are not.

## The three inputs

- **Counties**: the Census Bureau's 2025 cartographic boundary file of counties,
  https://www2.census.gov/geo/tiger/GENZ2025/shp/cb_2025_us_county_500k.zip (the same file as
  `county_cb` in `packbuilder/addresses/sources.json`, its SHA-256 pinned in `sources.lock.json`).
  Only its `.dbf` is read: STATEFP, COUNTYFP, STUSPS, STATE_NAME.
- **States**: the Census Bureau's TIGER/Line 2026 state file,
  https://www2.census.gov/geo/tiger/TIGER2026/STATE/tl_2026_us_state.zip, the file the map builder
  clips its packs with (`packbuilder/map/fetch_sources.py`). Its `.dbf` (STATEFP, STUSPS, NAME) and the
  polygons of its `.shp`, for `bbox` and `mid_lat`. This file holds the legal state area with its
  water; the county file is cut at the shoreline and would leave out Lake Erie and Lake Michigan.
- **Relations**: `relations.json`, the relation id of each state's boundary keyed by its ISO code,
  read from OpenStreetMap with one query to the Overpass API (https://overpass-api.de) for the
  admin_level 4 boundary relations whose `ISO3166-2` starts with `US-`, on the day its `read` gives.
  Data: OpenStreetMap contributors, ODbL 1.0.

Both Census files are US Government works in the public domain.

## Make and check it

    python3 packbuilder/states/make_states.py --county-zip cb_2025_us_county_500k.zip --state-zip tl_2026_us_state.zip
    python3 packbuilder/states/make_states.py --county-zip ... --state-zip ... --check

The first writes `states.json`; `--check` writes nothing and exits 1 when the committed file is not
what the inputs give. `--relations-from FILE` reads another relations file of the same shape. The
same inputs always give the same bytes. Standard library only.

    BEAMLINE_STATES_INPUTS=<folder with the two zips> python3 -m unittest discover -s packbuilder/states/tests

runs the tests offline; without `BEAMLINE_STATES_INPUTS` the test that regenerates the table from
the Census files is skipped.

    python3 packbuilder/states/check_online.py [--only geofabrik|cousub|addrfeat|relations]

asks the services the builders fetch from whether the table still fits them: every state's Geofabrik
extract and Census county subdivision file answer, the Census ADDRFEAT folder lists exactly the
table's counties, and every relation id still carries its state's `ISO3166-2` tag. It makes about a
hundred requests, one a second, and is run by hand before the table is relied on; the weekly build
never runs it.

## Alaska and the 180th meridian

Alaska's westernmost Aleutian islands lie beyond the 180th meridian, so the Census file stores them
with longitudes of 172 to 180 degrees east while the rest of the state is west of 0. A box round
all of it would run from about -179.2 to 179.9, round the whole world. So the rule is: the parts of an
outline that lie wholly east of 0 degrees are left out when the outline also has parts west of 0.
Of the 51 states only Alaska has such parts (11 of its 50); its `bbox` becomes
[-179.24, 51.17, -129.97, 71.44], and no value in the table is outside -180..180.
