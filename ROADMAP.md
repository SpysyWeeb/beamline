# Beamline roadmap

Beamline is an open-source, offline-first, driving-first navigation app for Android. This page says where it stands and what is next. Each section links to a GitHub issue with a checklist, so progress shows as boxes ticking off.

## Where it stands

Current release: **0.1.48** (2026-12-31). Beamline is early and in daily use by its author.

What works today: you search for a place, pick a route and follow turn-by-turn guidance, all from downloaded map data with no signal. Search finds places and house numbers. The turn banner shows lanes and traffic lights. You can save places, add a stop to a trip sorted by how much time it adds, and open directions from other apps. You can also fix hours, phone numbers, websites and speed limits on OpenStreetMap. The app updates itself quietly when Android allows it.

Map data comes in state packs. Seven states are built every week and published in the beamline-packs repository: Pennsylvania, Ohio, New York, New Jersey, Maryland, Delaware and West Virginia. Other states are not published yet.

## Recent releases

- **0.1.38:** the first fixes from the app audit: Undo after End, the directions window at every height, safe silent updates, a working Download button.
- **0.1.39:** the States map picks the right state when zoomed in, and the map follows the directions window at once.
- **0.1.40:** Add a stop shows the map and sorts places by "+N min"; Beamline appears in other apps' "Get Directions" lists; the play-test fixes.
- **0.1.41:** confirm opening hours in one tap, undo your OpenStreetMap edits for 12 hours, a tapped place stays in view while following, and the map stays in view while typing in Add a stop.
- **0.1.42:** a house number you type is found along the street you searched, even without a town; arriving counts within 50 m of where the route ends.
- **0.1.43:** the audit's drive service, silent-failure and OpenStreetMap editor groups, plus small fixes such as named skipped stops, addresses with town, state and ZIP, plural searches and a faster town lookup.
- **0.1.44:** the app audit's last four groups: a pinch or double tap keeps following at your zoom, Back over results brings the pins back, Done stays in reach on arrival, a route problem names the place, and the States screen follows every tap.
- **0.1.45:** one tap updates all of a phone's states together; the download card comes into view right after the tap, the map chip keeps its percent, and the map draws an updated state without a restart.
- **0.1.46:** a typed house number leads the list when it is nearby or in the town or ZIP typed; the Fastest and Simpler cards come from one plan and appear together; a stop on a road driven twice is ticked off only when the car can have driven there; a state typed after a town, a chain or a place is understood in every state; a damaged file costs a state only its search or its house numbers, and the app says what to do.
- **0.1.47:** with the Automatic map style the map turns dark a little before sunset and stays dark until a little after sunrise.
- **0.1.48:** a setting, off by default, that sends the guided route to a comma device over Bluetooth. It needs a test version of openpilot on the comma, which only records.

## Next up

All eight groups of the app audit of 0.1.37 have been worked through; the last four, C, D, E and H, came in 0.1.44 ([issue #1](https://github.com/SpysyWeeb/beamline/issues/1), [issue #2](https://github.com/SpysyWeeb/beamline/issues/2), [issue #3](https://github.com/SpysyWeeb/beamline/issues/3), [issue #4](https://github.com/SpysyWeeb/beamline/issues/4)). What is left of them is in Small items and Checks on a real phone below, and two audit issues stay open: #1 for two search answers that wait for the search reference data, and #2 for one camera case not decided yet.

Released in 0.1.46: the two route cards keep what their names promise (item 63 of [docs/next-round.md](docs/next-round.md)), and six faults found by reading the app's code are mended (item 64): a stop is ticked off only when the car can have driven there, a damaged file costs a state only its search or its house numbers and no longer its roads, the search screen names such a state, the route engine's settings file is renewed after an app update, Update all asks for less free space, and search opens only the states it needs. A state typed at the end of a search is understood in every state, with or without a town ("pizza akron oh", "walmart ohio"), and a name with a connecting word inside ("University at Buffalo") is found by its name (item 65). The next batch is not chosen yet. One item is chosen for a coming batch: a point with no named street close by will read `Near <town>` instead of its coordinates.

Under way: **packs for every state**, built on GitHub's machines ([issue #9](https://github.com/SpysyWeeb/beamline/issues/9)). Decided 2026-12-04: the 50 states and the District of Columbia, whole states first, published in steps that each need the owner's yes. The new weekly build was tried on a branch of the packs repository, where it publishes nothing: a rehearsal there on 2026-12-04 built the one road graph of all 51 states on one of GitHub's free machines in under three hours, and on 2026-12-05 every one of the 51 passed a whole trial build, each alone and then all together in one run of five and a half hours (about 42 GB on a phone for all 51, 22 GB to download). The first three publishing steps are done: since 2026-12-10 the new build makes Pennsylvania's weekly pack, since 2026-12-11 Ohio is published beside it, and since 2026-12-14 so are Pennsylvania's five other neighbours (New York, New Jersey, Maryland, Delaware, West Virginia). The seven are built as one road graph, so any of them can be on one phone together and a route can cross their state lines. Pennsylvania's pack grew with its neighbours (1.6 GB on a phone, 799 MB to download), because the road tiles along its borders now hold the neighbours' roads too. Further states follow in steps, each on the owner's yes. Chosen with it for the app: updating all of a phone's states in one step, which matters from the day a second state is published; its behaviour is agreed (2026-12-07) and it went out in 0.1.45. Found on the way and fixed in the same release: after a state was updated the map read the new file wrongly until the app was restarted (`docs/next-round.md`, item 61).

## Open work

### Small items

Wording and polish items: "Near about" wording for a long-pressed house, lane strip extras, a map-data check after a self-update, more than 20 result pins, and what the app audit and the checks of 0.1.44 left, such as a States button on a failed route sheet and stop pins that open their window. `Near <town>` for a point with no named street close by is chosen for a coming batch. [issue #5](https://github.com/SpysyWeeb/beamline/issues/5)

### Partly done

Features that work, with one named limit each: businesses inside large buildings, near-tie route choices, lanes inside a lot, crosswalk signals near a junction, forks under 50 degrees, tuning the arrow's lead, Google Maps web links on Android 12 and later, and identical Add stop pins. [issue #6](https://github.com/SpysyWeeb/beamline/issues/6)

### Bigger features not started

- **Road trips across states** without downloading whole states: county packs (after the whole-state packs; a whole state may then be listed as all its counties), a nationwide place index, "Download this route". [issue #7](https://github.com/SpysyWeeb/beamline/issues/7)
- **Finding places online**, as a choice the user switches on. No service chosen. [issue #8](https://github.com/SpysyWeeb/beamline/issues/8)
- **Find me parking.** [issue #10](https://github.com/SpysyWeeb/beamline/issues/10)
- **More driving cues:** stop signs, landmarks, vibration, spoken directions. [issue #11](https://github.com/SpysyWeeb/beamline/issues/11)
- **3D buildings** in the tilted driving view. [issue #12](https://github.com/SpysyWeeb/beamline/issues/12)
- **Export and import of saved places.** [issue #13](https://github.com/SpysyWeeb/beamline/issues/13)
- **Android Auto.** [issue #14](https://github.com/SpysyWeeb/beamline/issues/14)
- **Linking to the car through a comma 3X** (later). [issue #15](https://github.com/SpysyWeeb/beamline/issues/15)
- **A "Safer" route type**, such as fewer left turns across traffic. Needs research first. [issue #19](https://github.com/SpysyWeeb/beamline/issues/19)
- **Sensing turns with the phone's motion sensors**, so a finished turn or a wrong turn is noticed sooner. [issue #20](https://github.com/SpysyWeeb/beamline/issues/20)
- **A chain's own row in search:** typing part of a chain's name offers the chain itself ("See locations"); a tap fills in the name and shows all of its places nearby. Item 62 of [docs/next-round.md](docs/next-round.md).

## Checks on a real phone

Some things need a real phone, not an emulator: how long the route cards take to show on a long trip, TalkBack by ear, the first tap after a cold start, ghost labels after rotating, the 180-degree landscape turn, frame rate, the play-test findings that need a fresh install, a trip with a stop on a road driven twice (item 64), and from 0.1.44 a pinch while following, a long press low on the map, the download sound, the storage page of Free up space, a double tap while the map glides, and a few screens built but not yet seen. [issue #16](https://github.com/SpysyWeeb/beamline/issues/16)

## Open design questions

The look of stop and destination pins, Interstate shield colours, the Pennsylvania keystone shield before wider publishing, and the saved-place icon. [issue #17](https://github.com/SpysyWeeb/beamline/issues/17)

## Ideas

Noted, not decided: numbered pins for Add stop, arrival questions about parking and EV charging, checking for an existing OpenStreetMap note before posting, a route-corridor download, and a Play Store release once every state has packs. [issue #18](https://github.com/SpysyWeeb/beamline/issues/18)

## How to follow along

- **GitHub issues** ([all open issues](https://github.com/SpysyWeeb/beamline/issues)): each linked issue above has a checklist. Labels: `app-audit`, `bug`, `enhancement`, `accessibility`, `question`, `documentation`, `phone-check`, `design-question`, `partly-done`, `idea`. The milestone "App audit groups C, D, E, H" holds what is still open of those groups.
- **`docs/next-round.md`:** the full history of requests, decisions and what was built, item by item.
- **`docs/audits/`:** the app audit and the play test, with every finding and its status.
- **`README.md`:** what Beamline is and how it is put together.

Map data credit: Map data (c) OpenStreetMap contributors, available under the Open Database License.
