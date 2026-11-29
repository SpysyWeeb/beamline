# Beamline roadmap

Beamline is an open-source, offline-first, driving-first navigation app for Android. This page says where it stands and what is next. Each section links to a GitHub issue with a checklist, so progress shows as boxes ticking off.

## Where it stands

Current release: **0.1.43** (2026-11-28). Beamline is early and in daily use by its author.

What works today: you search for a place, pick a route and follow turn-by-turn guidance, all from downloaded map data with no signal. Search finds places and house numbers. The turn banner shows lanes and traffic lights. You can save places, add a stop to a trip sorted by how much time it adds, and open directions from other apps. You can also fix hours, phone numbers, websites and speed limits on OpenStreetMap. The app updates itself quietly when Android allows it.

Map data comes in state packs. Pennsylvania packs are built every week and published in the beamline-packs repository. Other states are not published yet.

## Recent releases

- **0.1.38:** the first fixes from the app audit: Undo after End, the directions window at every height, safe silent updates, a working Download button.
- **0.1.39:** the States map picks the right state when zoomed in, and the map follows the directions window at once.
- **0.1.40:** Add a stop shows the map and sorts places by "+N min"; Beamline appears in other apps' "Get Directions" lists; the play-test fixes.
- **0.1.41:** confirm opening hours in one tap, undo your OpenStreetMap edits for 12 hours, a tapped place stays in view while following, and the map stays in view while typing in Add a stop.
- **0.1.42:** a house number you type is found along the street you searched, even without a town; arriving counts within 50 m of where the route ends.
- **0.1.43:** the audit's drive service, silent-failure and OpenStreetMap editor groups, plus small fixes such as named skipped stops, addresses with town, state and ZIP, plural searches and a faster town lookup.

## Next up: the app audit, groups C, D, E and H

A review of 0.1.37 found 92 problems (numbered F1 to F98; six reported ones did not hold up). Groups A, B, F and G are done, and some items of the other groups were fixed along the way. The next batch is the rest of these four groups.

- **C. Search, results and the place window** (9 items): [issue #1](https://github.com/SpysyWeeb/beamline/issues/1)
- **D. Map and camera** (8 items): [issue #2](https://github.com/SpysyWeeb/beamline/issues/2)
- **E. States screen and downloads** (3 items): [issue #3](https://github.com/SpysyWeeb/beamline/issues/3)
- **H. First run, layout and messages** (5 items, including the rest of F89): [issue #4](https://github.com/SpysyWeeb/beamline/issues/4)

## Open work

### Small items

A handful of wording and polish items: "Near about" wording for a long-pressed house, lane strip extras, a map-data check after a self-update, and more than 20 result pins. [issue #5](https://github.com/SpysyWeeb/beamline/issues/5)

### Partly done

Features that work, with one named limit each: businesses inside large buildings, near-tie route choices, lanes inside a lot, crosswalk signals near a junction, forks under 50 degrees, tuning the arrow's lead, Google Maps web links on Android 12 and later, and identical Add stop pins. [issue #6](https://github.com/SpysyWeeb/beamline/issues/6)

### Bigger features not started

- **Road trips across states** without downloading whole states: county packs, a nationwide place index, "Download this route". [issue #7](https://github.com/SpysyWeeb/beamline/issues/7)
- **Finding places online**, as a choice the user switches on. No service chosen. [issue #8](https://github.com/SpysyWeeb/beamline/issues/8)
- **Packs for every state**, built on GitHub's machines. A California trial passed. [issue #9](https://github.com/SpysyWeeb/beamline/issues/9)
- **Find me parking.** [issue #10](https://github.com/SpysyWeeb/beamline/issues/10)
- **More driving cues:** stop signs, landmarks, vibration, spoken directions. [issue #11](https://github.com/SpysyWeeb/beamline/issues/11)
- **3D buildings** in the tilted driving view. [issue #12](https://github.com/SpysyWeeb/beamline/issues/12)
- **Export and import of saved places.** [issue #13](https://github.com/SpysyWeeb/beamline/issues/13)
- **Android Auto.** [issue #14](https://github.com/SpysyWeeb/beamline/issues/14)
- **Linking to the car through a comma 3X** (later). [issue #15](https://github.com/SpysyWeeb/beamline/issues/15)

## Checks on a real phone

Some things need a real phone, not an emulator: TalkBack by ear, the first tap after a cold start, ghost labels after rotating, the 180-degree landscape turn, frame rate, and the play-test findings that need a fresh install. [issue #16](https://github.com/SpysyWeeb/beamline/issues/16)

## Open design questions

The look of stop and destination pins, Interstate shield colours, the Pennsylvania keystone shield before wider publishing, the saved-place icon, and counties as packs beside whole states. [issue #17](https://github.com/SpysyWeeb/beamline/issues/17)

## Ideas

Noted, not decided: numbered pins for Add stop, arrival questions about parking and EV charging, checking for an existing OpenStreetMap note before posting, a route-corridor download, and a Play Store release once every state has packs. [issue #18](https://github.com/SpysyWeeb/beamline/issues/18)

## How to follow along

- **GitHub issues** ([all open issues](https://github.com/SpysyWeeb/beamline/issues)): each linked issue above has a checklist. Labels: `app-audit`, `bug`, `enhancement`, `accessibility`, `question`, `documentation`, `phone-check`, `design-question`, `partly-done`, `idea`. The milestone "Next: app audit groups C, D, E, H" holds the next batch.
- **`docs/next-round.md`:** the full history of requests, decisions and what was built, item by item.
- **`docs/audits/`:** the app audit and the play test, with every finding and its status.
- **`README.md`:** what Beamline is and how it is put together.

Map data credit: Map data (c) OpenStreetMap contributors, available under the Open Database License.
