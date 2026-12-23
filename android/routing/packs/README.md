# :routing:packs

Plain Kotlin/JVM. Owner in the feature round: track P (compiled by N's `:routing:demo`: keep the
public API source-compatible). `RoutingPackManager` keeps the one merged Valhalla tile set of all
installed states (`routing.tar`, `valhalla.json`, `packs/<state>.json`) with the rules of
`packbuilder/routing/packs.py`: one graph build, tiles on a state line stored once, per-tile
SHA-256, Valhalla version checked in every tile header, an atomic swap with a commit marker and
`recover()` after a crash. `TileTar` reads and writes the tile tar with its `index.bin`.

Used by `:core:installed` (`InstalledLibrary`), which merges a pack's staged `routing.tar` with
`verifyTarHash = false` (the part was hashed when it was staged; the tiles are hashed here) and
deletes it afterwards.

Round 3 (after the review, additive API only): every refusal is a `PackException` with a `kind`
(`GRAPH_BUILD`, `ENGINE_VERSION`, `NO_SPACE`, `DAMAGED`, `OTHER`), so the installer words it for
the user without showing the engineer's message; an installed `packs/<state>.json` that cannot be
read no longer stops `installed()` (the state is left out and named by `unreadable()`), `uninstall`
removes one state or several in one rewrite, such a state too (the set is rewritten from the
readable states), and any install rewrites the set without it; `hasPendingChange()` says whether
`recover()` has work, without doing it. `install(sources, giveUp)` also drops the states of `giveUp`
when they are of another graph build; `bytesForInstall` is the free space an install asks for;
`renewEngineConfig()` writes `valhalla.json` anew when it is not what this version of the app writes
(`engineConfigOutdated()`).

Tests: `sh tools/round/gradle.sh p :routing:packs:test --rerun -Pbeamline.routingPacksWork=<abs repo>/data/r3-p/routing-packs-test`
(the real-pack tests read `data/routing/packs` and write about 1.8 GB of test devices into the
work folder, deleted afterwards; without the packs they are skipped). `PackRulesTest` (22) and
`InstallSpaceTest` (2) run on small synthetic packs.
