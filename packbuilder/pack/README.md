# packbuilder/pack: the state pack assembler (format 3)

`assemble.py` (standard library only) puts one state's builder outputs together as a format-3
pack (`docs/pack-format.md`): a pack folder and an archive, both in `data/r3-packs/` by default.

```
python packbuilder/pack/assemble.py pa --map data/map/packs-v2/pa-261114-z14.pmtiles --routing data/routing/packs/pa \
    --search data/r3-packs/pa-search.sqlite --addresses data/r3-p/addresses-pa/pa-addresses-slim.sqlite
python packbuilder/pack/assemble.py pa --map ... --routing ... --search ... --no-addresses --out data/r3-p/x   # without house numbers
python android/scripts/read_pack.py data/r3-packs/us-pa-2026-11-14.tar --verify
python -m unittest discover packbuilder/pack/tests
```

The state is any key of the state table, `packbuilder/states/states.json` (the 50 states and DC); the
pack's `name` and `state` come from it. The part files are always named on the command line, relative
to the repository root or absolute (the weekly build names the files of its own run); `--addresses` may
be left out only with `--no-addresses`. The files of round 3 were:

| Part | Input (round 3) | Made by |
|---|---|---|
| map | `data/map/packs-v2/<st>-261114-z14.pmtiles` + its `.map.json` | `packbuilder/map/build_pack.py <st>` (z14, profile patch 2) |
| routing, routing_index | `data/routing/packs/<st>/` (tar + `manifest.json`, graph build 261114-pa-oh) | `packbuilder/routing` |
| search | `data/r3-packs/<st>-search.sqlite` | `packbuilder/search/build.py --state <st> --out-dir data/r3-packs` |
| addresses | `data/r3-p/addresses-<st>/<st>-addresses-slim.sqlite` | `BEAMLINE_ADDR_STATE=<st> BEAMLINE_ADDR_DATA=data/r3-p/addresses-<st> python packbuilder/addresses/run.py` |

It refuses parts of different OSM snapshots, a search and an address file with different street-key
fingerprints, a file whose size or SHA-256 differs from its builder's record, a file of the wrong
kind or state. `pack_version` is the build time `YYYYMMDDhhmm` UTC; the archive holds
`manifest.json` first, then the parts from the smallest to the largest.

## The pack version

`manifest_version` is the one number by which an app knows, before any download, whether it can read a
pack; an app leaves a higher one alone and keeps the maps it has. `PACK_VERSIONS` in `assemble.py` says
what each number stands for: the route engine, the street table and its street-key fingerprint, the map's
schema (its major version) and tile type, and the format of every part. A pack that differs is refused,
and the refusal names the field.

A change of one of these is a new pack version: add an entry (never change one) and raise
`MANIFEST_VERSION`. Only an app that reads the new version can use such packs. The same number stands in
four more places, which follow it: `SUPPORTED_VERSION` in the app's `PackManifest.kt`, `SUPPORTED_MANIFEST`
in `android/scripts/read_pack.py` and its copy in `docs/pack-format.md`, and the highest of
`MANIFEST_VERSIONS` in `packbuilder/catalog/catalog_format.py` (its lowest stays while the published list
still holds an older pack).

`check_sources()` finds the same mistake in the sources within a second (the engine pinned in
`packbuilder/routing/requirements.txt`, the street table's version, the computed fingerprint).
`tools/export_packs_repo.py` calls it first and exports nothing when it refuses.
