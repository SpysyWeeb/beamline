# Next round: what the owner found while trying the app

Notes from the owner's own use of the early build (version 0.1.0, first installed on the phone on
2026-11-16). Each item says what was seen, what is wanted, and what it touches. Nothing here is
built yet. Items are added as they are reported and removed when a round delivers them.

## The next run, as agreed with the owner on 2026-11-16

**In the run:** the small fixes (items 2, 5, 8 and 10 and the list "Found by the integration"),
the four features (items 1, 3, 4 and 9), dropping Ferrostar, and two written designs for the
owner to read before anything of them is built: road trips without whole states (item 6) and online
as a choice (item 7). At the end: the scripted test on the owner's phone, and a sheet of the draft
artwork and texts to approve. **Not in the run:** the vehicle link, the light sensor, the export of
saved places, the data build for all states, publishing.

**How:** lean. One builder for each group of work, one reviewer each, one fix pass, then the
emulator tests of the joined app.

**The owner's answers:**
- Ferrostar is dropped: Beamline's own follower does all of it. (The app gets smaller, about 90
  licence entries go, and with them the one allowed GPL exception; the test drive is run again.)
- The uncertainty bubble and the steadier position apply while browsing only; guidance keeps the
  position on the route.
- "End trip" stays one tap, and a bar "Trip ended" offers Undo for about 10 seconds.
- Search results on the map: after Enter the map fits the matches near the driver as pins, with a
  short list at the bottom that can be pulled up; a pin or a row opens that place's sheet.
- When the app opens and has no position to show, the map opens where it was left last time; the
  whole state only on the very first open.
- US spellings everywhere in the app's texts.

**Settled by the lead** (small; say so if they should be different): a release build with
downloads off says what file "Use a file instead" means; short road names such as "Peach St" do
not break across two lines in the banner; the results view shows at most the 20 nearest matches.

**The owner's answers after part 1 (2026-11-18, report 20):**
- The guide view's tilt (pitch 60) is fine for now.
- The driven road's shields go back above the route line while guiding.
- A far house with the typed number ranking above a nearer street: the owner tests it on the phone
  first and says. *Answered by the owner on 2026-12-14:* with no town typed, the house with the number
  leads the list when it lies within 25 miles, with its town on the second line; up to three such houses
  lead; a house the app already finds by itself stays first. As built for 0.1.46 (item 55): of those
  houses, one on the street as typed before one on a street of a like name, then the nearest; the house
  along the street shown, which the app put first before, keeps a place among them. A house the search
  itself located more than 25 miles away stays first only when no other house of the number lies within
  25 miles, or when it is the row the search itself put first and no house along the street shown was
  found; otherwise it is the search's own row lower down, which three leading rows can push off a full list
  (item 55, known limits). The owner tests the build on his phone before it is released.
- The owner asked for the cheapest features first, with usage looked at between them (the lead
  proposed small batches of related features rather than one at a time).

**The owner's answers after batch B (2026-11-18, report 22; for batch C):**
- Search results on the map: up to 20, none farther than 25 miles; when nothing is that close,
  the nearest few anyway.
- Arriving with the destination on the driver's side: preferred unless it adds more than about
  one minute; then the quicker side.
- Hours, phone and website also for a place tapped on the map, a saved place and a recent (looked
  up in the pack by name and position) when the data has them.
- "Closing soon" stays the last hour before closing.
- Call and Website are offered again once the trip has arrived.

**The owner's answers after batch C1 (2026-11-18):**
- A place with an address is tied to the street its address names when that street is within
  reach (the app picks it, for example from the engine's nearby roads); otherwise the nearest
  street of residential class or above, as built.
- A pin the driver drops stays where it is put: the route goes to the road at the pin (alleys still
  avoided along the way); no tie.
- The lane-ends warning keeps its words ("Right lane turns right: keep left") and shows the lane
  row already built with the lanes that continue highlighted.
- Fewer false lane warnings is right: where a lane becomes turn-only with no lane added before it,
  the warning needs about 300 m of road with that lane count, as built.

## From the early look, 2026-11-16

1. **Search results on the map.** Typing a name such as "walmart" and pressing Enter should show
   all matches near the driver on the map, as pins, together with the list. Today search only gives
   a list, and one place is shown at a time after a tap.
   *Touches:* the search screen (a "show on map" result state after Enter), the map scene (a set of
   result pins, one of them selected), the camera (fit the results), the place sheet (opened from a
   result pin). Rule S of the search contract and the map scene contract gain a result set.

2. **Picking a search result moves the map to it.** After searching (for example a storage
   business by name) and tapping the result, the map should go to that place and show its pin with the
   sheet. Today the camera stays where it was; when it was following the puck it stays on the puck,
   so the place is not on screen.
   *Touches:* camera rule K1 of `docs/architecture.md` 3.7, which says the browsing camera is never
   moved by the app except for my-location: it must also move for a picked place (leave the follow
   mode, centre on the place above the sheet at a street-level zoom, capped outside the installed
   states). Small: the map screen in `:app` and the camera director's browse rules, with a test.

3. **An uncertainty bubble around the position, and a steadier centre.** When the position is
   inaccurate (indoors, between buildings), the map should draw a larger soft circle around the
   puck, about as wide as the spread of the unsteady fixes, and put its centre where the phone most
   likely is, worked out from more than the last fix: the recent fixes weighted by their reported
   accuracy, and the phone's motion sensors (the accelerometer tells standing still from moving).
   Today the puck sits on the last fix as reported, with no sign of how uncertain it is, so indoors
   it jumps with every fix (report 11: a fix every 20 s at about 100 m indoors).
   *Touches:* the position model in `:core:location` (a filtered position and an uncertainty radius
   beside the raw fix; stationary detection from the accelerometer; a new sensor listener in `:app`),
   the map scene and layers (the circle under the puck, by day and night, hidden when the fix is
   good), and the rules file `position.json` (thresholds). To settle first: which filter (a
   weighted average while standing still and a Kalman-style filter while moving is the usual
   split), whether Android's own fused provider is used where the phone has one, and that guidance
   keeps using the route-snapped position, not this one.

4. **"Day" and "Night" promise more than the app does.** Settings offers Automatic, Day and Night
   for the map, and Automatic only follows the phone's own light or dark setting: nothing changes
   with sunrise and sunset or with the light around the phone. Either the names change (Light,
   Dark, Same as phone) or the app really switches by day and night.
   *Touches, if it switches:* a pure sunrise and sunset calculation from the position and the date
   (no network; the last known position, else the middle of the installed state), a rule for when to
   switch (civil twilight, with a margin so it does not flicker), the Settings choices, and the
   existing style reload. A light-sensor mode (tunnels, garages) would be a further step: a sensor
   listener in `:app` and a rule with delays in both directions.
   *Decided by the owner on 2026-11-16:* build the real day and night switch (Automatic follows
   sunrise and sunset; "Same as phone" becomes its own choice; Day and Night stay). The light
   sensor is left for another day.

5. **Open where the driver is.** On opening, the app shows the whole installed state from far
   above. It should open at the driver's position: on the puck, at street level, following it,
   as after a tap on the my-location button.
   *Touches:* the start-up camera in `:app` and camera rule K1 (a cold start with location allowed
   begins in the follow mode from the last known position, and moves when the first fix arrives);
   what to show when location is not allowed or no position is known yet (the place the map was
   left at last time, else the state as today), so the last camera is remembered in the app state.
   The one-off "<state> is ready." view after a download keeps fitting the new state.

6. **Road trips across states without downloading whole states.** A trip through several states
   should work (the route, detours, stops along the way) without installing each state in full.
   The owner's idea: a button on the route sheet that downloads what the route needs before
   guidance starts.
   *What it needs, as far as can be said before a design:*
   - **Planning across states that are not installed.** The app can only plan where it has road
     data. A small nationwide set with the main roads only (motorways and major highways, the top
     levels of the routing data) would let it plan the long legs anywhere in the lower 48.
   - **A corridor download.** For the chosen route, the detailed data within some miles of it
     (wider around the stops and the ends): map tiles, the local routing tiles, and the places a
     driver looks for on the road (fuel, food, rest areas, lodging, towns). Detours and re-routes
     then work inside the corridor; outside it the app falls back to the main-roads set.
   - **Hosting that can hand out parts of a state.** Today a state is a few large files. A corridor
     needs single tiles: the map format already allows fetching ranges of one file, routing tiles
     would be published one by one or with an index, and search would need a per-area form.
   - **In the app:** the route sheet says which states the trip passes that are not installed and
     offers "Download this route" with its size beside "Download the states"; trip data is kept
     apart from installed states and cleaned up after the trip (or kept, the owner's choice); the
     downloader, the installed-data view, the zoom cap outside covered areas and the network rule
     all gain this case.
   *Depends on:* the data build for all lower-48 states (put off on 2026-11-16) and a host for it.
   *Size:* a round of its own, starting with a design. Questions for that design: corridor width,
   what happens when the driver leaves the corridor, how long trip data is kept, and how search
   behaves on a corridor.
   *The owner's suggestion (2026-11-16): split states into counties.* A county becomes the unit
   that is published and downloaded, and "Download this route" fetches the counties the route
   passes through, with their neighbours. To weigh in the design:
   - For it: a county is a plain file like a state is today, so any simple host works and nothing
     has to be fetched in pieces; the downloader and installer already handle packs; a county is a
     name people know; house-number sources are already organised by county. Pennsylvania's
     1.3 GB over 67 counties is about 20 MB a county on average, so a long trip is a few hundred
     megabytes instead of several gigabytes of whole states.
   - To solve: the map is drawn from one source per installed pack, and dozens of small sources
     would slow drawing badly, so counties have to be joined into one map store on the phone;
     search would have to look in many small files at once, or join them too; installing a whole
     state would be 67 installs unless installs are batched; routing data comes in fixed squares
     that do not follow county lines, so neighbouring counties share squares (the same already
     happens at state borders), and the main-road levels are large squares best shipped once for
     the whole country, which is the nationwide main-roads set named above.
   - Likely shape: the nationwide main-roads set, county packs as the download unit, joined on
     the phone into one map, one routing set and one search index.
   *Finding the destination (raised by the owner, 2026-11-16).* Search only knows the installed
   packs, so an address in a state that is not installed cannot be found today, and a road trip
   could not even be started. The design must answer this first. Ways to weigh:
   - **A small nationwide place index** in the app or downloaded once (cities and towns, ZIP codes,
     counties, a few megabytes): the app can then tell where any typed address lies. For "123 Main
     St, Columbus, OH 43215" it reads the city, state and ZIP, finds the county, and says: "This
     address is in Franklin County, Ohio, which is not on this phone. Download it (about 25 MB) to
     find it." After that small download the exact address is found and the trip can be planned,
     and "Download this route" fetches the rest. A city or ZIP alone can be routed to at once.
   - **A place handed over by another app:** a shared location or a map link with coordinates
     opens in Beamline as a destination without any search data.
   - **A point on the map:** the bundled overview map is enough to drop a pin on a town, not on a
     street address.
   - **Looking the address up online** would work everywhere but sends what the driver types to
     an outside service, against the rule that nothing leaves the phone; only as an explicit
     choice of the owner, and never the default.
   *Counties and whole states (the owner, 2026-12-04: "I think it makes sense if a whole state later
   becomes "all its counties"").* Decided 2026-12-04: whole-state packs come first (item 48);
   county packs come later, with a design of their own, and a whole state may then be listed as
   all its counties. No county feature is built now. In the code as it stands, the packs
   repository's publish job merges the catalogs by pack id, but catalog format 1 and the state jobs
   still assume one pack per state (`us-<state>`); county packs need a new list in the catalog
   (docs/catalog-format.md).

7. **Online as a choice (direction set by the owner, 2026-11-16).** Beamline stays an
   offline-first app: everything it does today keeps working with no connection. From here on it
   may also offer online conveniences that the user chooses to switch on. This replaces the rule
   that the network is used for the list of states and the packs only.
   *What it opens up:* finding an address or a place anywhere without its data on the phone (the
   gap of item 6), planning a route through areas that are not installed, and later things that
   cannot exist offline at all (closures, traffic).
   *What the design must settle before anything is built:*
   - **The switch.** The owner wants the choice made when the app is first opened (2026-11-16):
     a step of the first run, after the notice, with two equal choices ("Offline only" and "Allow
     online features"), each saying in a line or two what it means and what is sent; changeable at
     any time in Settings, where the single features can also be switched one by one; shown once
     to someone who updates from a version without it. Neither choice is pre-selected. "Offline"
     is a real promise: with it the app makes no request beyond the pack downloads the user
     starts.
   - **Who answers.** Every online feature needs a service. Free community services for address
     lookup and routing have fair-use limits that a published app may not lean on; the choices are
     those services within their rules while the app is a personal build, a service the project
     runs itself (the owner's NAS was offered as a host), or a paid one. Each has a cost.
   - **What leaves the phone, and to whom.** A typed address, a position, a route request: each
     named in plain words in the app before it is first sent, never anything else, never in the
     background, and the saved places never.
   - **The network rule rewritten, not dropped.** Still one place in the code per kind of request,
     still provable by scan and by measuring the app's traffic, now with the switch as a condition.
   *Fits with item 6:* the offline answers there (the nationwide place index, county downloads)
   stay the base; online lookup becomes the shortcut for those who switch it on.

8. **The credit line takes too much of the driving screen.** While guiding, three lines of source
   credits sit above the trip bar all the time (seen on the owner's phone, 2026-11-16). Wanted:
   show credits only where and when they are needed.
   *What the sources require:* only OpenStreetMap asks for a credit on the map itself. Its
   attribution guidelines (osmfoundation.org/wiki/Licence/Attribution_Guidelines, read 2026-11-16)
   allow the credit to fade or collapse after five seconds, after the user touches the map, or on
   dismissal, as long as the licence information can still be found by someone who looks for it,
   and allow a splash screen or pop-up instead of a corner of the map. Natural Earth, the US Census
   Bureau and TIGER/Line are public domain and the City of Scranton data is under a public-domain
   dedication: none of them needs a line on the map. The National Address Database's terms are
   still to be confirmed (it stays out of published packs until then).
   *Proposed:* on the map one short line, "© OpenStreetMap", small, in a corner; it fades after
   five seconds or at the first touch, and a tap on it opens the full list. The full list of
   sources (as today's line, per installed pack) moves to About, under "Map data". While guiding,
   the short line shows on the route preview and for the first seconds of the drive, then the
   space belongs to the map. The credit rule of the contract (5.4 item 4: "keeps the credit line
   visible above the trip bar") changes accordingly.

9. **No alleys unless there is no other way, and arrive with the destination on the right.** On a
   real drive between two businesses the route ended in the alley behind the destination (reported
   2026-11-16). Wanted: alleys and similar back ways only when nothing else reaches the place, and
   an arrival on the destination's own side of the street, so that in the US it is on the right.
   *Why it happens:* a place's point is tied to the nearest road, and behind a building the nearest
   road is often the alley or a car-park lane; and nothing in the request asks for a side.
   *Touches* (the routing request and presets, in Python and Kotlin alike, with the recorded
   reference routes made again):
   - where a destination or a stop is tied to the road network: prefer streets of residential class
     and above, and fall back to service ways only when none is within reach; later, tie an address
     to the street its address names;
   - the cost of driving through alleys and service ways along the route, raised so they are used
     only when there is no ordinary street;
   - the side of arrival: ask the engine for the destination's own side where the street is not a
     minor one, with a tolerance so that it never forces a long loop or a U-turn for a few metres;
   - the arrival text already says the side ("on the right"); check it against the new behaviour.
   To verify in the round: the engine's exact settings for alleys and for the side of arrival, on
   real cases (a shop with an alley behind it, a place on a divided road, a one-way street).

10. **Check the tilt of the driving view on the phone.** A screenshot from the owner's phone,
    taken while stopped just before a turn, looked close to top-down. On the emulator the final
    build tilts as designed (the camera reports 50 degrees and the road narrows towards the top of
    the screen). To do: read the camera's pitch from the app's log during a real or simulated
    drive on the phone, and look at it while moving; if it is right but reads as flat when zoomed
    in close, revisit the close-up zoom and the tilt together.

## Questions left by the integration (report 19), for the owner

- "End trip" is a single tap, close to the Stops button: keep it, ask "End trip?" first, or move it?
- Spellings: the texts use British forms in places ("Kilometres and metres", "Neighbourhood"); switch to US spellings throughout?
- A release build has downloads switched off and says "Downloads are off in this build. Use a file instead." Add a hint about what file is meant?
- Keep short road names such as "Peach St" from breaking across two lines in the banner?

## Found by the integration, for the next round

- Search: an exact street address can rank below a place or an estimated address with a similar name.
- Map: road names drawn along the route line in the tilted view; the camera's heading catches up slowly after a turn.
- After removing a state while choosing a route, the map is blank until a state is installed again.
- A saved dropped pin's open sheet still offers "Save".
- The app carries code libraries for phone types that do not exist any more (about 10 MB to drop).
- Measured on the emulator, the driving view draws at about 18 frames a second; to be measured on the phone.

11. **Use what the state packs already hold** (owner, 2026-11-17). Three things are on the phone
    and not shown yet; all three go into the next run:
    - **Speed-limit sign while guiding.** Each route answer of the engine carries the limit per
      stretch (`annotation.maxspeed`) and the sign style (`speedLimitSign`: US, MUTCD). On the exit 24
      route it is known for 85 % of the distance (mostly interstate; local streets not measured).
      A US-style sign in a corner of the guidance screen while the limit is known, nothing where it
      is not; red when the speed is clearly over it (a margin, and only with a good fix). Touches
      the session's progress (the limit of the current stretch), the drive presenter and the
      overlay, units (mph and km/h).
      **With the current speed beside it** (owner, 2026-11-17): the speed from the GPS fixes in a
      round badge next to the sign, shown during the whole of guidance (also where no limit is
      known), never while browsing (owner, 2026-11-17); the number turns **yellow at 5 mph over**
      the limit and **red at 10 mph over** (8 and 16 km/h in metric; owner, 2026-11-17), and the
      sign stays as it is; with a weak or lost fix the number is replaced by a dash rather than a guess. GPS
      speed often reads a few mph below the car's speedometer, which is built to read high; the
      report says so, and the comma 3X link (Later) could give the car's own speed.
    - **Opening hours, phone and website on the place sheet.** The search packs keep them from
      OpenStreetMap (Pennsylvania: hours on 19 % of places, 67 % of fast food, 38 % of restaurants,
      14 % of gas stations; phone 26 %, website 28 %). "Open until 9 PM", "Closed now", "Opens at
      7 AM" from the OSM opening_hours text with an existing open-source parser (licence to check),
      at the phone's clock and time zone; the full week behind a tap; "Call" and "Website" buttons,
      not offered while guiding.
      **Status in colour, on the place sheet and on each search result row** (owner, 2026-11-17):
      green "Open now", yellow "Closing soon" (within the last hour before closing; the lead's
      choice), red "Closed now"; the words always beside the colour; nothing shown when the place
      has no hours in the data. No separate filter in this run.
    - **3D buildings in the tilted driving view.** The map tiles carry building heights
      (`height`, `min_height`). Extruded buildings at the closest zooms of the guide view, in the
      day and night colours; kept only if the frame rate on the owner's phone stays acceptable
      (measured on the emulator first, then the phone).
    Not chosen (2026-11-17): spoken directions (guidance stays silent; the spoken sentences are in
    every route already, for a later round), reviews (no open source; dropped).

12. **A lane that ends in a turn: warn the driver to change lanes** (owner, 2026-11-18; goes into
    batch C). Northbound on Peach Street at Craig Street, Erie, two lanes go north, and at the
    intersection the right one becomes a right-turn-only lane; a driver going straight in it has to
    move left. Wanted: while guiding, a notice ahead of such a spot to get into the lane that
    continues. This intersection may be named in the project as a test case.
    *What the data holds* (checked by the lead with the offline engine on the PC): the route answer's
    intersection there carries lanes `left` (not valid), `straight` (valid), `right` (not valid); and
    `trace_attributes` along the route gives the lane counts of the road pieces: 2 lanes for a long
    stretch, 3 for the last ~100 m (a left-turn lane added), 1 after the intersection. So a through
    lane that becomes turn-only can be told apart from an added turn lane: fewer lanes valid for the
    route at the intersection than lanes on the road before the turn lanes began.
    *Lead's design (to be confirmed by the build):* on a step that goes straight through such an
    intersection, show the lane row with the valid lane(s) highlighted and one line such as "Right
    lane turns right: keep left for Peach St", early enough to change lanes (about 15 to 20 s at the
    current speed, with a minimum distance) and gone after the intersection; never for an added turn
    lane only. GPS cannot tell which lane the car is in, so it shows to every driver approaching. It
    works only where OpenStreetMap has turn lanes tagged. One more engine call per route plan
    (`trace_attributes` for the lane counts), or the equivalent from data already in the answer.

13. **Route types: drop Shortest; give Simpler more room** (owner, 2026-11-18; for a later batch,
    not batch C). Offer only Fastest and Simpler. Simpler may drive further or longer than today
    (its pool may take a route up to 5 % slower than Fastest) to make a drive with fewer turns.
    The example: Erie to Butler, where both types were seen to leave I-79 at exit 113 for PA 258
    and Simpler was expected to use exit 99 and US 422. *Lead's check the same day* (offline engine on
    the PC, tree with batch C1): from downtown Erie, Millcreek, Harborcreek and east Erie to three
    points in Butler, both Fastest and Simpler already take exit 99 and US 422 then PA 8. The
    example's destination was then named: a road in Center Township just north of Butler. There, from
    downtown Erie, both types take exit 113, PA 258 and PA 8 (97.6 min, 12 maneuvers); a route
    forced along exit 99 and US 422 took about 5 min longer (the forcing point was rough); and
    Simpler with a wider window (+10 % to +25 %) picks I-79, I-80 (exit 29) and PA 8 instead
    (104.3 min, 9 maneuvers), because the engine's candidate pool never offers the US 422 route.
    So a wider window alone is not enough: the pool needs candidates that keep to major roads.
    *To settle in the build:* how much more time Simpler may take (for example up to 15 % or a
    fixed number of minutes), how turns are counted (maneuvers, or only turns off the current road),
    and what happens to a stored "Shortest" choice (it becomes Fastest).
    *The owner's answers (2026-11-18 evening):* Simpler may be up to 10 % longer than Fastest and
    never more than 10 minutes longer; turns are still counted as every guidance instruction (as
    today). A stored "Shortest" becomes Fastest (the lead's default). *Changed on 2026-12-22, by the
    owner's decision:* Simpler counts real turns (left, right, sharp, U-turn, entering a roundabout).

14. **Named beaches and similar places are not searchable** (owner, 2026-11-18). "Beach 10" finds
    nothing, though the Pennsylvania data has `Beach 10 - Budny` and the other Presque Isle beaches
    (`natural=beach`, numbered 1 to 11). *Why* (the lead's check): the search build keeps named
    objects only under amenity, shop, tourism, leisure, office, craft, healthcare, historic,
    aeroway and emergency (`packbuilder/search/osm_extract.py` POI_KEYS), so `natural=beach` is
    dropped. Beaches 1 to 4 are tagged `leisure=park` and are missing too, for a reason still to
    find. The query itself is fine: only a leading number is read as a house number. *Fix:* keep
    named beaches (and other named natural places a driver goes to, such as waterfalls and peaks),
    find why the four parks are missing, rebuild the search part of the Pennsylvania and Ohio packs
    and the conformance reference; the phone then needs the new Pennsylvania pack.

15. **The results list cannot be lowered to show the whole map** (owner, 2026-11-18). The list of
    batch B has two heights (about 30 % and 60 % of the screen); a drag down from the lower one does
    nothing, and only the handle drags (a drag on the rows scrolls them). *Fix:* a third, lowest
    height with only the handle and the result count, reached by dragging down, so the pins and
    the map are free; the camera fits the pins to the space left; a drag on the rows moves the list
    when the rows are scrolled to the top.
    *Also the route choice sheet* (owner, 2026-11-18, on 0.1.4): with From, To, Add stop, three
    route cards and Start it covers about 60 % of the screen, so the routes cannot be compared on
    the map. It must be draggable down to a low height (the chosen route's time and Start still
    showing), with the camera fitting the routes to the space left, and back up. The same rule
    for every bottom sheet (results list, route choice, place sheet): a lowest height that leaves
    the map free.

16. **Arriving on the right must not cost a loop around the block** (owner, 2026-11-18, on 0.1.4).
    To a business on a residential street in Erie, approached along a main road, the route went past
    the street, around the whole block (three left turns) and back, only to arrive with the place
    on the right; the plain route was one turn onto the street with the place on the left. The side
    rule of the C1 routing fix (every street, at most 60 s more, no extra U-turn) let it through.
    *The owner's answer:* both limits. On quiet residential streets (residential class and below)
    arrive on whichever side is quicker, with no side request. On busier streets (tertiary and
    above) prefer the right side when it costs at most about a minute and at most two more turns than
    the plain route, going around one block at most (refined the same evening: a
    shop on a busy secondary street in Erie, which the lead found needs one block and two extra
    turns from the west, is to keep arriving on the right).

17. **"Find me parking"** (owner, 2026-11-18; for a later batch). Many downtown places have only
    street parking. A button, on the place sheet and near arrival, that routes to the closest
    parking lot or garage to the destination, paid or not (most downtown garages charge). An
    example: a bar on East 10th Street in Erie with a garage across the street. *What the
    data holds* (the lead's check): the search pack already has named parking places
    (`amenity=parking`); near that bar there are ten within about 650 m, the nearest a garage 72 m
    away. Unnamed lots are not in the pack today (a search place needs a name), and many lots are
    unnamed, so the build must decide whether to add unnamed public lots (`access` not private,
    with `parking`, `fee` and `capacity` where tagged). *To settle:* where the button shows (sheet,
    route choice, arrival card), whether it replaces the destination or adds the lot as a stop
    before it, how far is "close" (for example 400 m walking), and what the sheet says about fees
    (only what the data says; no prices).

**The owner's answers after batch D (2026-11-19):**
- Simpler keeps picking the fewest instructions within 10 % / 10 min (north of Butler it stays on
  I-79, I-80 and PA 8).
- Unclassified roads count as quiet streets (no side request).
- The rise in left arrivals on quiet streets (68 to 133 in the Erie sample) is accepted.
- Item 18 is built now, alone, as batch E.

18. **A route to a business must end in its parking lot, not on the main road** (owner, 2026-11-19,
    on 0.1.5). A route to a restaurant on Peach Street in Millcreek ends on Peach Street instead of
    guiding into the restaurant's lot. *The lead's check* (offline engine on the PC): around that
    restaurant lie a driveway 20 m away, a parking aisle 64 m away, Peach Street (primary) 48 m and a
    residential side street 45 m. Without a tie (0.1.3) the route ended on the driveway; the C1 tie
    (nearest residential-or-higher street) ends it on the side street; the address-street tie
    (0.1.4/0.1.5) ends it on Peach Street. So both ties keep routes out of every service way,
    alleys and parking lots alike, which fixed the alley case but broke this one. Valhalla's
    location filter knows only road classes, not the service kind, so the app has to choose.
    *Proposed fix:* for a place that is a business or other point of interest (not a plain house
    address), when a driveway or parking aisle (Valhalla edge use `driveway` / `parking_aisle`) lies
    within about 80 m of the place, end the route there (the place as the display point), reached
    the ordinary way; never an alley (use `alley`); otherwise the address street, then the nearest
    street, as today. The address probe (one `trace_attributes` call) can return the edge use too.
    Python and Kotlin alike; cases: this restaurant (it must end in its lot), the alley case of C1
    (must still avoid the alley), a house address (ends on its street), a plaza with a shared lot.
    *Expected result, agreed with the owner:* the route enters the lot from the side street behind
    the restaurant and ends in the lot beside the building. The lead's check with the destination
    allowed onto the lot: from the north, Peach Street, Douglas Parkway, Commons Drive, into the lot
    (221 s); from the south, US 19, Downs Drive, Commons Drive, into the lot (232 s); both end 20 m
    from the building, the same way the reference map goes.

**The owner's answers after batch E (2026-11-19, report 25, on 0.1.6):**
- A lot route may stay up to 90 s slower than the street ending (13 of 450 sample routes are 1-2
  min longer than 0.1.5, mostly malls and plazas): kept.
- Downtown places with a driveway at least 10 m nearer than their street end in it (13 of 38): kept.
- Car washes (one car wash's route drives through its drive-through lane to the aisle beside the
  building, 3 of 450): the owner asked to see both endings side by side. The lead's picture (a car
  wash on West 12th Street): 0.1.6 drives up the wash lane to the aisle beside the building
  (4.8 min); with car washes left out of the lot rule the route ends on West 12th Street at the
  lane's entrance (4.3 min, as 0.1.5). The owner does not want places picked out one by one
  ("We need a way to make sure this is done smart"): no car-wash exception; the general rule of
  item 19 (drive-through lanes left out of every route) settles it.
- Item 19 is built later.

**The owner's answers after batch F (2026-11-20, report 27, on the emulator results):**
- Waterfall and cave icons: yes, draw them; the lead's drafts go to the owner for approval before
  anything ships (until then waterfalls show the viewpoint icon and caves the attraction icon).
  Approved on 2026-11-20 after four rounds of drafts: the waterfall (two rock walls, two streams,
  foam where they land, a pool) and the cave (a rock mound with a dark entrance), both in the
  standard 19 x 19 frame and the green group; the approved SVGs wait in the lead's scratch
  (data/r3-run2/icons-approved/) and go into assets/icons/beamline with the next batch.
- Peaks: keep all of them (1,589 in Pennsylvania).
- "Beach 1" after Enter keeps the nearest-first order (Beach no.1 third); no change.
- The stepped drag of the sheets and the tap on the handle at the highest height: the owner tests
  them on the phone first.
- Still open from batch E2: the place itself, untied, as the last end for a plain place whose
  address street is out of reach; Simpler following the side of the street Fastest decided.

19. **Every route type ends at the same point** (owner, 2026-11-19, on 0.1.6). On the route choice
    sheet for the restaurant of item 18, Fastest ends in the lot but Simpler ends on Peach Street,
    in the middle of the road. *The lead's check* (offline engine, 5 origins): the lot rule's tie
    check runs per route type. Simpler's fewest-instruction way into the lot (around the back, via
    Rotunda Drive) was 94-95 s slower than its own street ending (via Interchange Road onto Peach
    Street), just over the 90 s limit, so Simpler fell back to the street ending, while Fastest's
    way in was about 76 s slower and kept the lot. Simpler lost the lot from 3 of the 5 origins
    (and so showed as quicker than Fastest). *The owner's rule:* "The destination point is
    non-negotiable. The route should end at the same point no matter what route choice." The end
    point of each stop is decided once per plan and every route type routes to that same point;
    route types differ only in the way there.
    *The plan, agreed with the owner (2026-11-19, after the lead's pictures):* one rule for every
    destination, from the map data, with no list of special places.
    1. The possible ends, best first, by kind of stop: a business (point of interest): its own lot
       (batch E: a driveway or parking aisle within 80 m, at least 10 m nearer than every street),
       then the street its address names, then the nearest street. A house address: the street its
       address names, then the nearest street. A dropped pin: exactly where it was dropped.
    2. Each end is tried in that order with the Fastest route and the first that passes is kept.
       An end passes when the way to it never uses an alley or a drive-through lane, adds no U-turn
       and is at most 90 s slower than the next end on the list; a street end keeps the arrival
       side rule of batch D (busier streets only, at most 60 s and two instructions more). New:
       drive-through lanes (Valhalla use `drive_through`) are left out of the route itself, not
       only as the end point (the app's engine allows `exclude_polygons`: max 100 vertices, 10 km),
       so a lot reachable only through a drive-through lane fails and the next end is used.
    3. The end point is fixed for the whole trip: every route type (Fastest, Simpler) routes to it
       and a reroute keeps it. The checks (lot, the stop tie's check, the arrival side) run once
       per plan instead of once per route type.
    *The lead's checks (offline engine):* the restaurant: the lot passes from all 5 origins
    (Fastest about 76 s more than the street end); Simpler then ends at the same point, 18-61 s
    slower than Fastest with 1-5 fewer instructions (from one origin: Fastest 9.8 min, 9
    instructions; Simpler 10.1 min, 8, coming down Commons Drive from the north; 0.1.6's Simpler
    8.6 min, 5, ending on Peach Street). The car wash on West 12th Street: with its wash lane left
    out, the engine finds no route to the aisle beside it (all 3 origins), so it ends on West 12th
    Street at the entrance (4.3 min instead of 4.8). In the 450 Erie plans only that car wash's 3
    routes use a drive-through lane in their last 300 m. Probes in data/r3-run2/e/ (scratch):
    simpler_case.py, dt_exclude.py, carwash_pair.py, viz_data.py, viz_draw.py.
    *Cases for the batch:* the restaurant stand-in (both route types end at the same lot point, from
    the north and the south); a car wash or fast-food place whose lot is reached only through its
    lane (ends on the street) and one whose lot has an ordinary entrance (ends in the lot, the route
    stays out of the lane); Family Dollar (own driveway, no alley); a house address and a downtown
    place with no lot (unchanged); a reroute keeps the end point; Python and Kotlin in step.

20. **Drag a place sheet up for all its details** (owner, 2026-11-20, on 0.1.8). "We'll need to add
    the ability to drag up on location pages so the user can see things like business hours for
    all days of the week, and business phone number and website spelled out." Today (batch B, rule
    S10; batch F, rule D10) the place sheet has two heights; the week's hours open only with a tap
    on the status line, and the phone and website exist only as the Call and Website buttons.
    *Proposed:* a third, highest height of the place sheet (drag up, a tap on the handle, or the
    screen reader's "Raise the sheet"), with the same shared sheet rules (D10): the whole week of
    hours always shown (Monday to Sunday, today in bold, "Holiday hours may differ" where it
    applies, nothing when the place has no readable hours), the phone number written out in US
    form ("(814) 555-0123"; more numbers each on a line) and the website written out without
    "https://" ("example.com/menu"); a tap on the number opens the dialer and a tap on the address
    opens the browser, as the Call and Website buttons do, and a long press copies it; while
    driving the text shows but the taps do nothing (batch B's rule: no Call or Website while
    guiding). The same details for a business tapped on the map and for a saved or recent place
    made from a search result: today those show no hours because they carry no search id (report
    22, "Not done"); look the place up in the search pack by its name and position. No new data:
    the packs already hold opening_hours, phone and website.

**The owner's answers after batch G (2026-11-20, on 0.1.9):**
- Batch E2's last end: yes, add the place itself, untied, as the last end of every list, so the
  nearest street has to pass the check against it (at most 90 s slower, no extra U-turn); this
  brings back 0.1.6's result for a plain place whose address street is out of reach. To build.
- Batch E2's side rule: kept (the side is decided once with Fastest and Simpler follows it).
- Item 21 (below): all three kinds of contribution, planned inside the online design of item 7,
  which the lead writes now for the owner to read before anything is built.

**The owner's answers after batch H (2026-11-20, on 0.1.10):**
- The place sheet's details height stays at 70 % of the screen.
- No copying of a number or website while guiding (taps and long press stay off while driving).
- The sheets stay as they are (95 % opaque); not made fully solid.
- Brand and operator stay off the details height.
- Next batch: online batch O2 (sign-in, fixing a place's details). Before it starts the owner
  registers Beamline as an OAuth 2 app under the owner's OSM account, and makes a throwaway account
  and an app registration on OSM's test server for the builder's tests (the lead gives the steps).
- Follow-up for the next app batch: the first-run text of "Allow online features" mentions finding
  places online, which comes only with O4; reword it until then. *Done* (checked for 0.1.43, S11: the
  text names only what exists, and since 0.1.43 also the daily update checks).

21. **Contribute to OpenStreetMap from the app** (owner, 2026-11-20). "Another feature that I think
    would be nice, is the ability to contribute to OSM from within our app." The owner chose all
    three kinds: report a map problem (an OSM note at a chosen point, no account needed), fix a
    place's details (hours, phone, website, name, with the user's own OSM login, the change shown
    before upload) and add a missing place (a new point with its type, name and details). Not
    roads, lanes or turn rules. Online, off until switched on, never while guiding. Planned in the
    online design (item 7): docs/online-design.md. The search packs already keep each place's OSM
    type and id (`poi.osm`, for example `n25479855`), so an edit can name its object without a new
    pack build.

22. **Help the driver see a turn coming** (owner, 2026-11-20). "What all we can do to help users
    with knowing their turn is coming up. Things like context clues like having traffic light /
    stop sign icons on the routes intersection, or twisting / zooming into the map to keep the
    route in focus (like Apple maps)." The details are settled with the owner when the item's turn
    comes. The lead's proposal, most useful first:
    1. **Traffic lights on the route and in the words.** Small traffic-light icons at the lights on
       the route ahead, and banners such as "Turn right at the light" and "Turn left at the 2nd
       light". *The lead's check:* the routing data already marks lights (Valhalla trace_attributes
       `end_node.traffic_signal`: 11 lights on a short downtown Erie route), and the app already
       makes one trace_attributes call per route for the lane-ends warning (batch C1), so the
       lights come with no extra call.
    2. **A camera that leans into the turn** (like Apple Maps): approaching a turn the map zooms in,
       tilts a little and turns toward the road the driver is turning onto; after the turn it eases
       back to the driving view. Earlier and farther out at highway speed, closer in town. The
       whole sequence stays in frame at roundabouts, ramps and back-to-back turns. It builds on the
       speed-aware camera and the two-turn banner that exist.
    3. **A countdown on the banner:** a bar that fills as the turn comes closer.
    4. **Stop signs (later).** The routing data does not hand them out (trace_attributes shows no
       stop or yield signs), so they would come from OSM (`highway=stop`) in the pack build; OSM's
       stop signs are less complete, so a missing icon must not suggest there is no sign.
    5. **Landmarks (later):** "Turn left after the Sheetz", from a well-known business at the
       corner in the search data; needs rules for what counts as visible and known.
    6. **An optional vibration (later)** at "get ready" and "turn now", off by default; guidance
       stays silent by the owner's choice (2026-11-17).
    7. **Spoken directions (very low priority;** owner, 2026-11-21, after the audit raised it): if
       ever, the phone's own offline voice saying the banner's words, with a mute button.
    Icons only for the route ahead, so the map stays calm. Proposed first batch: 1, 2 and 3.
    *The owner's choice (2026-11-21):* 1 and 2; no countdown bar. *Built (2026-11-21, 0.1.14):*
    traffic-light icons at the lights of the next 3 km of the route and "At the light, turn left"
    when a plain turn is at one (rule B10; the icon was approved by the owner on 2026-11-21, on the emulator's day style); the
    camera leans into a turn and eases back (K3a). With them, from the lead's walkthrough of 0.1.13
    (the driving screen showed many place names and small road names, and no name for the road being
    driven): while guiding the general place names are hidden and only fuel, charging, parking, rest
    areas, services and toll booths show; road names are 1.3 times larger and upright; a label
    names the road being driven (B12, D11); a ramp without a sign says the road it leads toward and
    the turn into a store's lot says "into the parking lot" (B11); lane descriptions say "straight".

23. **A repository that builds and publishes the packs** (owner, 2026-11-20). "Can we make another
    repo who's whole job is to push out state packs? Maybe it could be run daily on github?" The
    owner's answers: a repository that is **private until the items are built, then public** (with
    the app's repository; the first answer was public),
    built **weekly**, **Pennsylvania and Ohio** first. It also becomes the home of the county packs
    of item 6 ("We also wanted to make individual counties a thing, right?"). Design for the owner:
    docs/packs-design.md (with the questions left).

24. **A friendlier OSM edit form** (owner, 2026-11-20, on 0.1.11, after a real edit). "I was able to
    delete the ':' and couldn't figure out how to type it in. Maybe we can make the edit page more
    user friendly as a whole?" *The lead's look* (O2's form): the time boxes are free text with a
    number keypad that has no ':' key; times are 24-hour while the app shows "8 AM-6 PM"; seven
    separate day blocks make the page long; the switches and the X have no words. An OSM checker
    also warned that the owner's hours named no public holidays (a warning, not an error).
    *Plan, built with O3:* times picked with the platform's time picker in the phone's 12/24-hour
    form; day groups with day chips instead of seven blocks, split days, "Open 24 hours", "(next
    day)" after midnight; a plain-words preview; a public holidays line ("Not sure" by default,
    "Closed", "Same as usual", custom); words on every control, "Changed" marks with Undo, a discard
    question, phone and website checked as typed, the exact OSM text in a fold-out.

25. **A new business in an old place** (owner, 2026-11-20, on 0.1.11). A downtown State Street
    address in Erie still has the previous business in OSM; the wish was to say a new business
    is there, and only a note could be left. In OSM the existing object is usually changed (new name
    and type, the old business's own tags removed, the address and building kept; the history
    keeps the old one), or a second point is added when several businesses share a building.
    *Plan, built with O3:* "This is now a different business" in the edit form, with the summary
    listing every tag that goes and comes. The owner's follow-up: "My instant reaction was to tap and
    hold at a location, then 'Add a missing place', but maybe we could make it so that old info could
    be replaced by the user's input somehow?" So "Add a missing place" checks the spot itself and,
    when a business is already there, asks "My place replaced it" (the user's input takes over the
    old entry, address and building kept), "Both are here" or "It's the same place".

26. **Your changes on your map at once** (owner, 2026-11-20). "To save the user from having to wait
    for their input to make it to the new map pack, are we able to put that info they input onto
    their map right after, so they can see it like it's really there?" *Plan, built with O3:* every
    sent addition, edit, replacement and closing is drawn on the user's own map by a local layer in
    the map's own icon and label style, with the old label at that spot hidden; search finds the new
    name and not the old; the place sheet shows the user's values with one small tag ("Your edit ·
    waiting for the map update"); a closed place shows as closed; routing to an added place works.
    Stored with the saved places, nothing more sent; it steps aside when a pack has the change.

27. **"View all" place types** (owner, 2026-11-20). "I see there's an option to select business types
    like Gas / Rest stops / Food / Coffee etc. Can we add a button at the end of that list that just
    says 'View all' and shows a list of all the types with their icons? It could probably just be a
    grid list that the user can scroll." *Plan, built with O3:* a "View all" chip at the end of the
    row opens a scrolling grid of every type with its icon; a tap searches like a chip; the same grid
    is the type picker of Add a missing place.

28. **A route to a large store ends at its front** (owner, 2026-11-21, after the lead's walkthrough
    of 0.1.13). A route to a Walmart Supercenter in Erie ended on the service road behind the
    building: "Arrived, on the right", 121 m from the entrance. The owner: "the goal is for it to
    route to the front of [the store], right? Not just the parking lanes further away from it?"
    *Cause:* a place of the search pack that is an area uses its centroid, and for a large store
    that is the middle of the roof, 60 m or more from every lane; item 18's rule takes the lane
    nearest to it, which is as often the one behind the building as the one along its front.
    *Built (2026-11-21):* the search pack carries a front door for a large building (its centroid
    15 m or more inside its outline): a mapped main entrance, else another mapped customer
    entrance, else for a shop the point of its outline on the side its customer parking is on
    (parking areas and parking aisles within 60 m; `packbuilder/search/doors.py`, the pack's
    `poi_door` table). The trip planner looks for the lot around that door, and there a plain
    service road counts too, because the lane along a store's front is often mapped as one
    (`presets.json` `every_request.lot.door_uses`), and the way to it may be slower than the
    street end by 90 s plus the walk it saves (`tie_check.door_walk_m_per_s`), because the lot of
    a large store is large. A small building, and a pack built before 2026-11-21, behave as before. Measured in `docs/experiments/33-front-doors.md`: 2,098 doors in
    Pennsylvania; the route ends within 30 m of the door in 92 % of the plans to a shop (38 %
    before). *Not covered:* a business mapped as a point inside a large building (a pharmacy in a
    supermarket, a shop in a mall) keeps its own point; a campus (a school, a hospital, a park) is
    not a building and keeps its centroid.

29. **The cleanup list after the walkthrough of 0.1.13** (owner, 2026-11-21: "Agree with all").
    *Built in 0.1.15:* category and brand results nearest first; the same places in the list and on
    the map after Enter; chips and "View all" types straight to the map; Back from a type's results
    to the grid; the search words stay in the map's bar with an X; the States button off the map;
    "No map for this area. Add a state." outside the installed states; a dropped pin has the pin
    icon; "Frame rate" and "Guidance sound" out of Settings; no list of states to add while
    downloads are off; monuments and statues are not "already on the map here"; hours in plain
    words in the upload summaries; "Canceled"; the same note is not added twice; catalog signing
    written into `docs/packs-design.md` as a requirement of step P2. *Not built, with the reason:*
    an intersection search ("State St and 12th") and a street's distance to its nearest point both
    need the streets' lines in the search pack (an entry has one point today): a pack change, for a
    later batch; the nearest address or street for a dropped pin needs a reverse lookup the packs do
    not have yet (the same pack change, or a call to the routing engine); "None in Edinboro.
    Nearest:" and the leftovers of earlier reviews are still open. (The three that needed the
    streets' lines are item 31.) *Built in 0.1.43:* a search that names a town and finds nothing in it
    says so above the nearest results: "None in Edinboro. Nearest shown." (the engine's `inPlace` flag
    of each row, in the Kotlin engine and the Python reference alike; the typing list and the results
    list; not while adding a stop along a route).

30. **Store entrances tagged as driveways** (owner, 2026-11-21; a route to a supermarket went
    round the back of the building instead of turning in at the signal). Cause, found with the
    engine on the PC: ten metres of the entrance lane were tagged `service=driveway` in
    OpenStreetMap; Valhalla marks every driveway "destination only" and will not drive through one
    while any other way exists, so the signalised left turn was closed to every route. That
    piece was fixed in OpenStreetMap the same day. Pennsylvania has 214,435 open driveways; 7,676
    join two other roads. The owner chose **lot entrances only**: a driveway open to cars whose two
    ends are on other drivable ways (not one and the same way), at least one of them a lane of a lot
    (`highway=service` with no `service` tag, or `service=parking_aisle`), goes into the routing
    graph's input as a plain service road (`packbuilder/routing/driveways.py`; 4,112 ways in the
    2026-11-14 extract; 47 s). Driveways that join two streets (an alley counts as a street) stay
    closed: many are real private driveways. The map and the search data keep OpenStreetMap's tags.
    Accepted (review, 2026-11-21): a plain `highway=service` is also how some long private drives
    are tagged, so a driveway stub onto one is opened too; a route still pays the service-road
    penalty there and such a drive rarely joins two public roads. Gates and bridges are not looked
    at here (Valhalla reads barriers itself).
    *Measured on a trial graph (300 plans to 150 large buildings, with their doors):* 21 plans
    changed; 17 faster (by up to 68 s), 2 the same within 3 s, 1 slower by 32 s to the same end, 1
    slower by 40 s because it now ends in the lot 21 m from the door instead of on the street 67 m
    away. *What it does not do:* on the reported route the engine still turns in at the other
    entrance. Through the signal is 18 s faster by the clock (193 s against 211 s) but costs the
    engine a little more (389 against 374: a left turn at the lights, one more named road), so it is
    a near tie the engine decides the other way; inside the lot the route now goes round the other
    side of the building. A change to how near ties are decided is a routing question for a later
    batch, not part of this rule.

31. **The streets' lines in the search pack** (the three items of the cleanup list that needed
    them; owner, 2026-11-21: "All three"). The search pack's new table `street_line` holds each
    street entry's line (`packbuilder/search/lines.py`: its ways simplified to about 4 m, as steps
    of 1e-5 degree in varints; 305,507 streets, 2.6 million points, 9.8 MB of blobs; the
    Pennsylvania file grows from 155 MB to 168 MB). With it: **(a)** a street in a result list is as
    far away as the nearest point of its line, not as its middle (State Street from Perry Square:
    0.01 km, was the distance to the street's middle), and that nearest point is the result's
    point, so its row, its sheet, its pin and a route to it agree (seen on the emulator: with only
    the distance changed the row said one thing and the sheet another); **(b)** "state st and 12th", "peach & w 26th", "state at 12th", "us 19 and w 26th st"
    answer with the place where the two streets meet, before every other result ("State Street &
    East 12th Street"; kind street, type `intersection`); two streets typed by their own names win
    over crossings found through a road's other name; "bed bath and beyond" stays a shop; without a
    position there is usually no crossing to find (the candidates are the best-known streets of the
    state); **(c)** a dropped pin says which street it is on ("Near North Park Row, Erie") when a
    street line is within 60 m, else its coordinates as before. Rules in `ranking.json` (`crossing`,
    `near_street`). The Kotlin engine reads the lines with the same formulas as the Python reference
    (`StreetLines.kt`); the conformance reference covers the crossing queries and the street at 136
    points. A pack built before 2026-11-22 has no lines and answers as before. **(d)** (0.1.18; owner,
    2026-11-21: "go") a dropped pin also says the house number: of the address points of its street
    (the house-number file, read through the street's key as a typed house number is), the one
    nearest to the pin when it is within 40 m: "Near 10 North Park Row, Erie". No pack change (the
    lead had first said the address file lacked an index by position; going through the street
    needs none: 0.2 to 3 ms on the PC, 20 ms for the state's largest street key). **(e)** (0.1.43) a
    pin on a street with no address point near it gets a number estimated from the census ranges along
    that street (`AddressIndex.estimateHouse`: the range edge nearest the pin within 60 m, the pin's
    side of the street, the parity step), marked as an estimate: "Near about 148 North Park Row,
    Erie"; nothing when no range covers it. *Not built:* a number for a pin with no street within
    60 m (an index of all address points by position, a pack change).

32. **The speed limit of a road** (owner, 2026-11-21: "Build your three recommendations", after two
    real fixes that only a computer could make). The app could change places but only write notes
    about roads. Built in 0.1.19 (`docs/online-design.md` 4.7): the `maxspeed` tag of the road at a
    point, found in OSM's own map of the spot; from the report form of a point on the map, and
    while driving by a tap on the speed sign, which only keeps the picked limit in My reports
    until the driver has stopped (nothing is read or sent while driving). One tag of one existing
    way, the summary before Upload, the conflict check of every edit. *Built in 0.1.43:* the two
    carriageways of a divided road are told apart by the car's heading (the fix's bearing at the
    pick, kept with the item): a way whose direction of travel is within 60 degrees of it comes first
    (one-way ways only along themselves, `oneway=-1` against), then the name, then the distance; a
    pick within 10 minutes and 200 m of the last one takes its place, with Undo; the picker offers 5
    to 85 mph and closes by itself after 8 s. *Not built:* any other road tag (they stay notes); a
    limit in km/h.

33. **A second set of hours** (the same request; seen on a storage place whose gate and office keep
    different hours). Built in 0.1.19 (4.2): office, drive-through or kitchen hours beside the
    place's own, in the edit form and for a new place.

34. **Hours pasted as text** (the same request: typing a week of hours on a phone is the slow part).
    Built in 0.1.19 (4.2): "Paste hours" reads what the business publishes into the editor; a guessed
    AM or PM is flagged; a text it does not wholly understand changes nothing.

35. **The other way into a lot** (owner, 2026-11-21: "Why does [the supermarket] still go through the back
    road?", then "Go with your fix"). With the entrance driveway opened (item 30) the engine could
    turn in at the signal, and still did not: through the signal is 193 s and costs it 389, by the
    other entrance 211 s and 374. Both turns are at traffic lights (the lead first said the other
    one had none; OpenStreetMap has a signal there too). What differs is how the entrance is drawn:
    the turn onto a short piece of a side street, then several short lane pieces and a merge, each
    join with its own small cost, against one turn onto one road. The engine reports a cost per
    instruction, not per junction, so that is the likely cause, not a proven one; none of it is a
    setting. *Built in 0.1.20* (`docs/architecture.md` 2.11 rule 6): the planner closes the way in
    the engine chose and asks again; the other way in is taken when it is at least 10 s faster by
    the clock, costs at most 1.1 times as much and has no more U-turns. The reported route then
    turns in at the signal (193 s); from the south it keeps the south entrance (the other way would
    be 9 s slower); after a missed turn the next plan decides again. *Measured:* 16 of 300 plans to
    large buildings change, saving 22 s in the middle. *Not done:* the lanes inside the lot are
    still the engine's (it prefers the lane round the lot to the parking aisles).

36. **Traffic lights the route passes beside** (owner, 2026-11-21, after a drive with 0.1.20: "a
    couple intersection I passed didn't have the traffic light icon"). The engine reports a light
    only when the signal is on the route's very line. The map often has it elsewhere at the same
    junction: on the cross street's side, on the other carriageway of a divided road, or a few
    metres past the point where the route turns off. *Built in 0.1.21 and the pack after it*
    (`docs/architecture.md` rule B10): the search pack carries every traffic light (`signal`
    table, 21,287 in Pennsylvania, about 0.5 MB); the app adds those within 20 m of a junction of the
    route, or within 3 m of its line, on plain road (no bridge, tunnel or motorway). *Measured*
    on 300 routes (3,857 km): the engine has a light at 3,262 junctions, the rule adds 141. A rule
    of "within 18 m of the route's line" was measured first and dropped: it added 221, a third of
    them lights of roads the route only runs beside. By a strict check (the light is on a road of
    the route or on a road that meets one at the junction) 20 of the 141 fail; the ten of those
    looked at were all lights of the same large junction, mapped on its other carriageway.
    *Limit:* a signal of a crossing for people on a side street, mapped as a traffic light within
    20 m of a junction without one, is taken for that junction's light.
    *Needs the new pack:* with an older pack the app shows the lights it showed before.
37. **The lane to take at a fork** (owner, 2026-11-21: "This turn should prompt the user to stay
    in the right lane"). A road gains a second lane just before a light and forks: the left lane
    to one road, the right lane to the other, as a sign over the road says. The engine counts the
    route's branch as straight ahead, so it gives no instruction; the lane rule (B9) stayed silent
    on purpose, because it never warns of a lane the road only gains. The lanes were in
    OpenStreetMap and in the engine's OSRM answer. *Built in 0.1.21* (rule B9,
    `LaneWarnings.forkOf`): where no lane ends but another plain road, as important as the
    route's, leaves the junction within 50 degrees of straight ahead, the banner shows the lanes
    and a line such as "Use the right lane for Mill Rd". *Measured:* 13 such junctions on 300
    routes; 1,107 junctions on them have lanes of which some are not for the route. *Limits:* two
    roads of one class that cross at less than 50 degrees count as a fork too; a fork whose lanes
    OpenStreetMap does not have gets no word (an instruction there is the engine's to give).
38. **Phone numbers in OpenStreetMap's form** (owner, 2026-11-21: "I have to manually format the
    phone numbers when I make OSM edit"). *Built in 0.1.21* (`docs/online-design.md` 4.2): a
    number typed any usual American way is written as "+1-814-555-0123", the form says so under
    the field, and a number the user did not touch is left as it was.

39. **The arrow a little behind the car, and lights only for the next 3 km** (owner, 2026-11-24, on
    the phone: "the location on screen is a little behind where I'm at in the real world"; in the
    emulator: "There's still some intersection that don't have the traffic light icon"). The arrow
    glided to each fix over the second until the next one, and a fix is already a moment old, so it
    trailed the car by about 1.5-2 s (20-40 m at 25-45 mph). The two "missing" lights (two junctions
    on East 38th St, Erie) were found by rule 36's pack lights; they
    were more than 3 km ahead of the car, and the map drew only the next 3 km. *Built in 0.1.22:* rule
    G8 (`guidance.json` `lead`): the arrow is drawn ahead of the fix by speed x (the fix's age + the
    glide), never past a turn the car slows for, never from a slow or poor fix; arrivals and the
    turn-by-turn step still go by the fix itself. Lights are drawn from the car to the route's end
    (zoomed out they still hide). *To tune on a drive:* `lead.extra_s` (0.5 since 0.1.25, after a test drive: "It still feels a little behind") if the arrow still
    trails, or is ahead, at a stop line.

40. **Tell the user when a state has newer map data** (owner, 2026-11-24: "Does the app let the
    user know a new pack is available (if they have online features toggled on)?" ... "Do it"). Until
    then the list of states was fetched only on the States screen, and release builds had no catalog
    address at all (fixed in 0.1.23: they read the public packs catalog). *Built in 0.1.24:* Settings,
    Online features, "Check for map updates" (on with the main switch; an older online.json takes the
    main switch's value): when the app becomes visible and the list is a day old or more, the list
    (never a pack) is fetched; an installed state with a newer pack shows the map's chip "Pennsylvania:
    new map data", which opens States; opening States marks that pack version seen (`ui.json`
    `updates_seen`). Nothing downloads by itself.
41. **App updates from GitHub, like openpilot** (owner, 2026-11-24: "Next we'll work on having app
    updates run like openpilot, pulling from GitHub when available"). The repository is public since
    2026-11-24, so the phone can read its releases without a login. Design with the owner's
    answers: `docs/app-updates-design.md`. *Built 2026-11-24 (0.1.26):* `tools/release.py`, `AppUpdate`,
    `AppUpdater`, `AppUpdates` (switch, daily check, Wi-Fi download, certificate check, install, chips);
    the install is tried on the phone with the first two releases (design section 8).

42. **Turn the map, and a compass** (owner, 2026-11-24: "allow users to rotate the map, with a compass
    in the bottom right corner above the location button ... when they click on it, it will point
    north, if they click it again, it points in the direction the phone compass is pointing (with
    some smoothing so it's not so jittery)"). *Built in 0.1.27:* rule K1a. *0.1.28* (owner, after the first
    self-update: "Maybe we should combine the compass and location button ... I think we should also add
    an install button next to the check for updates button"): my-location holds the compass (K1a), and
    Settings shows Install beside "Check for an update now" when an update is downloaded.

43. **Everyday searches that found nothing nearby** (a tester, 2026-11-24: "antique stores" found two
    shops near Philadelphia and none of Erie's). The search knew 104 hand-written categories; a search
    outside them fell back to names. *Built 2026-11-24:* `packbuilder/search/extend_categories.py` adds
    a category for every one-tag iD preset (shop, amenity, craft, office, healthcare, leisure, tourism)
    with at least 15 places in Pennsylvania that no category matched (178), with everyday forms
    (plural, with "store"/"shop"), iD's aliases and terms (minus words too general: old, used, new,
    keyboard, drum) and a few everyday words iD lacks (barber shop, nail salon, bike shop, antique
    mall). `tests/everyday_searches.json`: 20 everyday searches from Erie that must find nearby places;
    all pass on the rebuilt pack ("antique stores": eight antique shops within 7 km). Data only: the
    app reads categories from the pack, so the new search pack is the whole change. *Built in 0.1.43:*
    plural folding in name matching ("donuts" finds "donut"; `ranking.json` `plural_fold`, in both
    engines, conformance kept). Left for later: the same list from other towns.

44. **Search this area** (the owner, 2026-11-24: "When searching for parks, it searches for parks near
    the user, but when they drag the map to a different area, a button should pop up below the
    search bar that says "Search this area" that updates the pins and list with searches in that
    window"). *Built for 0.1.30:* rule S11b. With it, K1a: my-location on a map turned by hand and not
    following turns it north up where it is first; the next tap follows.

45. **Lane strip** (the owner, 2026-11-25: "When approaching an intersection that needs more
    instruction, I think we should have a small window drop down from the top ... showing what lane to
    be in"). Concepts A-C, three Sonnet design critiques (driver safety, visual design, honesty), then
    a revised design on the owner's design canvas; the owner chose "the progress bar, as drawn" over
    the car's arrow moving in a lane. *Built for 0.1.30:* rule D9b. Left for later: lanes trimmed to
    the relevant ones ("+3") on wide highways, per-lane destinations (OSM destination:street:lanes,
    e.g. Parade St at the Pine Ave fork), a swipe to hide it, the car's real lane from a comma 3X.

46. **Map style button** (the owner, 2026-11-25: "the map style section in settings could have it's own
    button and UI on the map screen"). Concept on the design canvas's "Map style" page, approved.
    *Built for 0.1.34:* a round button under Settings (not while guiding) opens a sheet of four picture
    tiles (Automatic, Same as phone, Day, Night); a tap writes the setting at once, so the map changes
    behind the sheet; Settings keeps the same section (`app/ui/MapStyleSheet.kt`).

47. **Draggable sheets for every window, and screen transitions** (the owner, 2026-11-25: "Lets make
    sure all windows have sliders / drag (if they need to be / are capable)"). Concepts on the design
    canvas ("Sheets", "Sheets, revised"), two rounds of three and two Sonnet critiques. One big release.
    *Owner's decisions:* full sheets stay usable while moving, no passenger button; the steps preview
    in the full directions window; Directions shows the drive time (the fastest route's, plain
    "Directions" when none; since 2026-12-22 that of the card that will stand selected); a map tap
    closes the place window; no vibration on snap.
    *Behaviour:* three heights (peek, half, full) from content (equal heights collapse into one stop);
    the handle row and header (48 dp or more) drag, a tap on them steps up one height; content drags
    the sheet only at its scroll top; a fling picks the target; it always settles on a height. Place
    window: opens at peek; closes by a deliberate pull below peek, a map tap, X or Back. Directions and
    the stops editor: never close by a drag or a map tap (peek is the floor); X or Back closes them with
    an Undo message that survives rotation. Back steps down one height. The map refits after the drag
    settles (eased), never while a finger is down, and keeps the pin or route visible. Start (and
    every primary action) stays pinned at the sheet's bottom, the same size at every height, above the
    gesture area; lists scroll above it with a faded edge. TalkBack: the handle announces its height,
    with Expand and Collapse actions; stops have Move up and Move down; removing a stop shows Undo.
    Landscape: a side panel about 40 % wide, no heights. The keyboard keeps the sheet above it. Large
    text: peek grows, never clips, titles never wrap at peek.
    *Content:* place peek = category icon, name, "Open · closes 5 PM · 1.0 mi" (a darker green, 4.5:1),
    full-width "Directions · 6 min", Save as an icon at the title's right; half = icon rows (pin,
    clock, phone, globe; one outline icon set, 24 px, 2 px stroke) and Call / Website with icons; full
    = the week's hours ("Show all hours"), a quiet footer (Report a problem, Edit on OpenStreetMap).
    Directions peek = "11:08 PM" large, "Erie Zoo · 8 min · 2.9 mi", a one-line "2 routes" chip;
    half = route cards with a big time, "Fastest" and "+1 min", the chosen card filled; full =
    From / To rows with a dot-line-pin connector and swap, "Add a stop" as a row, option chips filled
    with a check when on, and the steps preview (real maneuver icons, lane icons where they matter,
    48 dp rows, "Show all N steps"; a tap zooms the map to the step and lowers the sheet to half).
    Stops editor (the trip bar's list button) and the arrival card (Done primary, Save as a link;
    drags up to the place's details) follow the same rules; the pickers (time, speed, place type)
    become small sheets; Search, Settings, States, Saved places, Report / Add / Edit place and About
    slide in and out; the search bar grows into the search screen and back.
    *Style:* handle 40 x 4 px, 8 px from the top, mid-grey at 3:1 or more in both themes; 24 px top
    corners on every sheet; 16 px side padding, 16 px between groups; title 22 semibold, key figure 28
    bold, body 16, secondary 14 muted, section labels 13 medium in sentence case; primary 52 px filled
    pill, secondary grey-filled with an icon, tertiary text links, no heavy outlined buttons; one blue
    for primary and selection, green only for open, red only for closed and destructive.
    *Started 2026-11-25 (not released):* every sheet built on `SheetFrame` (results, place,
    directions) slides between heights instead of jumping (`animateContentSize`, no bounce;
    ui/theme Sheets.kt, frozen: hash re-recorded), and the camera takes new insets only once they
    have settled for 180 ms (`AppRoot` INSETS_SETTLE_MS), so the map refits after a slide. Then: the handle
    40 x 4 dp in each sheet's muted text colour; the place window opens at peek with its status line,
    its main button and Save (SheetHeightsScreensTest updated, not yet run on the emulator). Left:
    the directions window's three heights opening at half (about ten drive screen tests assume it
    opens at full: update them with it), and everything else in this item. *2026-11-26:* the
    directions window has three heights (peek: arrival, destination, "2 routes", Start; middle: the
    cards and Start, where it opens under the map; full in the side panel), the steps preview
    (`RouteChoice.steps` from the banners, `RouteSheetUi.steps`, `DriveEvent.ShowStep` looks at the
    step); all 18 drive screen tests pass on the emulator (the lane counter now counts lanes only,
    the strip's progress bar is not one). Then the drive time on Directions: `NavIntent.Estimate`
    (IDLE only, from an acceptable fix, the default type with the user's options, not routed again
    for the same place within a minute; since 0.1.43 unless the phone is 100 m from where it was worked
    out) answers in `TripState.estimate`; the app sends it when a place window opens (since 0.1.43
    also when the window's distance changes) and shows "Directions · 6 min"
    (`PlaceSheetUi.driveTimeText`); the sheet screen tests (6) pass on the emulator. The screens over
    the map slide (AppRoot `screenTransition`, 280 ms):
    opened ones in from the right with the one below moving a quarter left, closed ones out to the
    right on top; Search opened from the map grows down from the search bar and shrinks back; an
    outgoing screen keeps its own layer while it leaves (checked on the emulator at a tenth of the
    speed). The stops editor is a sheet of two heights on the frame (opens full; lowered: title,
    "3 stops", Done, Add stop and Best order; no scrim, never closed by a drag or a map tap); the
    arrival card is on the frame with Save as a link under Done (`DriveEvent.SaveDestination`), and
    a drag up opens the destination's own window (`DriveEvent.ShowDestination`); all 20 drive
    screen tests pass on the emulator. The pickers (time, speed, place type) are small sheets
    (`PickerSheet`, the map style sheet's kind; built and unit-tested, not seen on screen: they sit
    behind an OSM sign-in or driving). Style rules, first pass: 24 dp top corners on every sheet
    (`SHEET_CORNER`), the sheets' secondary buttons grey-filled with dark text and never outlined
    (search pills, the stops editor's, the resume card's Discard: `SecondaryButton`), pills 52 dp
    (`PRIMARY_BUTTON_HEIGHT`); search's accessibility test raises the place window before it looks
    for Directions (it opens at peek since 2026-11-25). Drive 20 and search 13 screen tests pass.
    Then the outline icons (ui/theme `BeamlineIcons` Clock, Phone, Globe, Pin, Star, Flag, Pencil;
    24 grid, 2-unit strokes): the place window's secondary buttons carry them (Save, Edit, Call,
    Website, Report, Add) and its details are icon rows (clock, phone, globe, pin; the icon is the
    row's heading for screen readers, as the caption was); search 13 screen tests pass. Then the
    directions window: the chosen card filled (a light tint of the one blue) at both heights, a
    slower card says by how much against the fastest ("Simpler · +4 min"; nothing within a minute,
    `RouteCardUi.slowerText`), "Add stop" as a row of the stops, the option chips show a check when
    on (`BeamlineIcons.Check`); drive 21 screen tests pass. The swap (the owner, 2026-11-26: "From /
    To swapping can be useful for knowing what route would be taken or if there is a time
    difference, so I'd keep it"): `NavIntent.SwapEnds` before guidance turns the trip round (the
    destination is the start, the stops reversed; from the current position the destination is that
    position as it is now, "Your position", and a second swap starts from the position again;
    without a position NO_POSITION and nothing changes); a swap button on the From row (`BeamlineIcons.
    Swap`). Session tests with 5 new engine recordings; 943 unit and 22 drive screen tests pass. Not
    built: the dot-line-pin connector beside From and To (the From row is pinned above the scrolling
    part, so one line cannot join them without a new layout).

48. **Every state's packs, built on GitHub's machines only** (the owner, 2026-11-25/26: "I'm just
    trying to think of a way we can have github machines handle all the workflow"). Today
    `weekly.py` builds the states one after another in one job (5 h 45 min cap); 50 states would not
    fit. *Plan:* one workflow with a matrix, one job per state in parallel for the map, search and
    house numbers, and one job for the roads of all states (`max-parallel` about 8: 20 jobs at once
    per account, and gentle on Geofabrik; corrected 2026-12-04, it read: "one job per state in
    parallel"; see *Built* below), `fail-fast: false`; a state that fails keeps its previous pack;
    then one publish job that gathers the built packs, checks them and writes `catalog.json` (and
    `comma.json`) once. `weekly.py` gains a build-one-state mode and a separate publish step. Each
    job keeps the disk freeing and swap (about 60-70 GB, 16 GB RAM).
    A state too big for one job splits by part (map, routing, search, addresses, each its own job,
    files passed through the store), never a self-hosted runner. *First:* a one-off California
    trial on a GitHub machine measuring time, peak memory, disk and file sizes (estimated 2-3 h,
    about 10 GB for the search build; Pennsylvania: about 30 min, 3 GB). *Watch:* release files
    are at most 2 GB each (a big state's routing file may need parts); Geofabrik outages (per-address
    logging is live, openstreetmap.fr region files as a fallback if they repeat). *Order:*
    Pennsylvania and Ohio first (both in the config), then New York, New Jersey, Maryland,
    Delaware, West Virginia, then the rest. Changes the packs repo only (exported from `packs-repo/`).
    *California trial, 2026-11-26 (`weekly.yml` with `states=ca`, `publish=false`):* five runs.
    1: Geofabrik refused that runner ("Connection refused" on every address; a probe run on another
    runner reached Geofabrik, openstreetmap.fr, planet.openstreetmap.org, the OSU mirror and BBBike:
    Geofabrik refuses some GitHub runners, not all). 2-4: California was missing from the builders'
    state tables (routing, search, map, addresses with its 58 counties and census divisions, pack
    assembly), then from the addresses extract table, then `check_inputs.py` was Pennsylvania's
    (now per-state `state_info.<st>.search_points`). **5 passed** (run 45899839156, 69 min): map 19.5
    min / 6.5 GB peak, routing 12 min / 5.6 GB, search 10 min / 5.5 GB, addresses 10 min / 7.7 GB,
    comma files 3.3 min / 3.2 GB, every check green; disk 36 of 145 GB. California's pack: map 574
    MB, routing 1.24 GB (466 MB to download), search 301 MB (134 MB), addresses 475 MB (209 MB):
    about 1.4 GB to download and 2.6 GB on the phone; every release file well under GitHub's 2 GB.
    So one state per runner fits with room to spare (6 h and 16 GB per job). Before the matrix:
    the download job, which tries again on a fresh machine when Geofabrik refuses a runner
    (corrected 2026-12-04, it read: "the download job with a second source when Geofabrik refuses a
    runner"; a second source is considered only if refusals turn out to be frequent, see the
    decisions below); one shared state table instead of five (every builder's list had to learn
    California by hand).
    *Also queued:* the next app release carries silent updates (3ef1e0d, the owner's approval
    2026-11-26; released in 0.1.37); a map-data check on the first start after a self-update; the Parade St lane-tag fix
    in OpenStreetMap (shown to the owner first); lane strip extras ("+3" trimming, per-lane
    destinations, swipe to hide); search: plural folding in names, the everyday list from other
    towns, more than 20 pins or thinning when zoomed out.
    *Decisions of 2026-12-04 (summary):* (1) Scope: the 50 states and the District of Columbia, 51
    packs; the territories are out. (2) Downloads from Geofabrik only, at first: a small fetch job
    gets each state's dated extract and hands it to the build jobs; when Geofabrik refuses that
    machine, the fetch is tried again on a fresh machine; if every try fails, the state keeps last
    week's pack. A second source is considered only if refusals turn out to be
    frequent. (3) The newest two builds of each state stay published. (4) Publishing needs the
    owner's yes for each of the first three steps: Pennsylvania alone through the new publish job,
    with the catalog shown to be unchanged in shape; then Pennsylvania and Ohio; then New York, New
    Jersey, Maryland, Delaware and West Virginia. After that each state is published once it passes
    every check. Until those yeses nothing changes for users. (5) Order: Pennsylvania and Ohio, then
    the five neighbours, then the rest. (6) Counties: whole states first; county packs later, with
    their own design; a whole state may later be listed as all its counties (item 6). No county
    feature is built now. (7) GitHub's free hosted machines only: no self-hosted and no paid
    runners. Three stages: (1) the build change, proven by runs that publish nothing, of
    Pennsylvania, Ohio and California; (2) runs that publish nothing of all states, in waves of about
    eight, until every state passes; (3) publishing in the order above, then a check of two
    neighbouring states in the app.
    *Built (2026-12-04, on a development branch; tried on a branch of the packs repository, see
    *Tried* below; nothing is published by it):* one state table of the 50 states and the District of Columbia, made from
    Census files and OpenStreetMap's boundary relation ids (`packbuilder/states/states.json`), which
    every builder reads instead of its own list; and the weekly workflow as a chain of jobs: `plan`
    (the states, whether the run publishes, and one OpenStreetMap day for the whole run, chosen by
    asking Geofabrik whether the checksum files of three sample states exist for that day),
    `fetch1` to `fetch4` (up to four levels, each on fresh machines for what the levels before could
    not fetch; at most 8 states a machine, at most 4 machines at once; these jobs and `plan` run on
    GitHub's free ARM machines, see *Tried*), `ready`, `inputs` (the shared
    inputs and the comma side's Mapd tool, once a run), `routing`, `state` (one job per state, at
    most 8 at once: map, search, house numbers, the pack and its checks) and `publish`, or
    `dry-publish` on every other run. A state that is not fetched, not cut, or whose build or checks
    fail keeps last week's pack and the others go on (a state whose job fails only on its comma side
    still has its phone pack published); the run then ends as failed, so it is seen. The roads are
    not one job per state: the roads of all the run's states are built as one graph in one job and
    cut into one routing pack per state, because a phone holds routing packs of one graph build only
    (the app refuses to mix two) and a route crosses a state line only inside one graph (one state's
    pack alone on a phone reaches about 19 km past its line, docs/experiments/01-routing.md). What
    that means for a phone with two states, as the app (0.1.44) works: in a week in which one state
    kept last week's pack, the catalog names two road builds. A phone that holds both states cannot
    move either to the new week: the app downloads the new pack and then refuses it. Following its
    message (remove the other state, install, add it again) leaves the phone with only one state,
    because the other state's pack in the catalog is still the old build. A phone that adds a second
    state in that week gets the same refusal. It is cured when the kept state catches up, normally
    the next Monday. Even in a normal week a phone with two states cannot update them one after the
    other (the first update is refused after its download; true of today's app already, though with
    Pennsylvania alone it cannot show), which is why an app item, "update all my states in one
    step", is chosen (item 60). One graph for all states is the owner's choice (2026-12-04),
    provided the graph of all 51 states fits one of GitHub's free machines; the rehearsal of
    2026-12-04 shows that it does (*Tried*, 6). Should it stop fitting, the alternatives go back to
    the owner: graphs of regional groups
    (states of two groups cannot share a phone, and a trip past a group's edge works only about
    19 km into the next group) or one state per phone.
    Checks for every state: search points derived from the state's own pack where none are typed,
    five trips generated from its largest places (four must plan), and the
    pack against the Census state table (counties, the top place, bounds, routing levels, the routing
    build); on a state's first publish every check that can run must run and pass (the size
    comparison has nothing to compare with). Only the publish job can write, only on `main`, on the
    schedule or with "publish" ticked (off by default, as set up now). It publishes drafts first and
    switches the catalogs only after the draft of every state they name is complete (a state whose
    draft fails twice is left out and keeps its published pack); after a failed catalog upload the
    releases are set back only when the published catalog is verifiably the earlier one; the job can
    be run again; it keeps the newest two builds of each state, never deleting one a catalog names.
    In `comma.json` a state's entry may name an earlier build than `catalog.json` names (a state
    whose comma side failed keeps its earlier entry) or be absent (a state whose comma files were
    never built). The comma side's Mapd source is fetched from its GitLab address, since the GitHub
    one no longer answers. The publish job's code is written and reviewed (its tests place a fault at
    every command of a publish and check that no published catalog names a missing or draft
    release); it has not published anything, and its first real use waits for the owner's yes.
    *Tried (2026-12-04, on a branch of the packs repository, publishing nothing):* (1) The first run
    fetched nothing: all four fetch levels landed on machines that Geofabrik refuses. Over two runs
    every refused machine (6 of 6) was one GitHub hosts in Amazon's cloud and every machine that
    connected was one it hosts in Microsoft's; the standard label gives either. `plan` and the fetch
    jobs now run on GitHub's free ARM machines, and all 10 of those in the next two runs connected.
    That is an observation, not a promise, so the four levels stay. (2) Pennsylvania's roads alone:
    the extract (352 MB) fetched in under 5 minutes, the graph built in about 5 minutes, the routing
    pack is 585 MB. (3) Pennsylvania, Ohio and California as one graph: the three extracts (2.0 GB)
    fetched in 31 minutes on one machine; the routing job took 21 minutes; the routing packs are
    635 MB, 645 MB and 1,296 MB; a route across the Ohio-Pennsylvania line planned (518 km), and the
    15 tiles the two states share are identical in both packs. The memory figure these runs
    recorded also counts the builder's mapped temporary files (17.8 GB on a machine with 16 GB), so
    a count of private memory was added. (4) Eight states as one graph (Pennsylvania, Ohio, New
    York, New Jersey, Maryland, Delaware, West Virginia and California; 3.0 GB of extracts): fetched
    in 41 minutes on one machine; the routing job took 33 minutes inside a memory group of 13 GB,
    its largest step 23 minutes with 3.9 GB of private memory at its peak; all 8 cuts were made, a
    route planned between the two states of each of the 15 pairs that share a tile, and the tiles
    two states share are identical in both packs. A state's routing pack grows with its neighbours in the graph, because the
    tiles on its border then hold the neighbours' roads too: Pennsylvania's is 585 MB built alone,
    635 MB with Ohio and California, and 914 MB with all six of its neighbours. (5) Pennsylvania's
    whole build as the chain of jobs, with the publish rehearsed into a folder: every build step
    and every other check passed (376 search cases, 98.9 % with the right answer in the top five;
    the pack 1.0006 times the published one's size), and the route check failed: it sets up its
    pretend phone from the routing build's config file, which in the chain only the routing job had
    written. A state's job now writes that file itself. The rehearsed publish read the published
    catalogs, kept Pennsylvania because of the failed check, wrote nothing, and found both catalogs
    unchanged in shape. (6) All 51 states as one graph, stopping after the routing job: the 51
    extracts (12.1 GB) fetched in 57 minutes on seven ARM machines, four at a time, none refused;
    the routing job took 173 minutes (merging the extracts 34 minutes, building the tiles 120,
    cutting the 51 packs 3), inside the memory group of 13 GB with 7.8 GB of private memory and
    2.9 GB of swap at its peak and nothing killed; the free disk never fell under 34 GB; all 51
    cuts were made; a route planned between the two states of each of the 208 pairs that share a
    tile, and the shared tiles are identical in both packs of every pair. The 51 routing packs are
    22.8 GB together; the largest are Texas (1,479 MB) and California (1,377 MB), under GitHub's
    limit of 2 GB for a release file, and Pennsylvania's is 954 MB. So the graph of all 51 states
    fits one free machine, about an hour inside the four hours set as the condition (the job stops
    itself at 300 minutes, GitHub at 360). (7) Pennsylvania's whole build again, with that config
    file written by its own job: every check passed (19 of 19 typed trips and 5 of 5 generated ones
    planned), and the rehearsed publish wrote Pennsylvania's pack and both catalogs into its folder,
    the same in shape as the published ones. (8) Pennsylvania, Ohio and California in one run:
    Pennsylvania passed; Ohio passed as a first publish (every check that can run for a new state
    ran and passed; its pack is 1,210 MB on a phone and 624 MB to download), and the rehearsed
    publish added it to both catalogs; California failed at its house numbers, because one of its 60
    Census files had arrived as an error page with status 200 and been kept as if it were the file.
    A download is now kept only when it has the length the server announced and, for a zip, can be
    read. California alone then failed at the same file, and the new check showed why: the cache in
    front of the Census server gave every client the same "Request Rejected" page for that one
    address, by then for about a day, while the address with a query string was answered by the
    server itself with the real file. A refused download is now asked for again that way, and
    California passed as a first publish (one retry among its 60 files; the pack is 2,714 MB on a
    phone and 1,451 MB to download; its job took 55 minutes, the map 20 of them and the house
    numbers 11, with about 8 GB of memory at the peak on a machine with 16). (9) Pennsylvania on a
    chosen map day, three days back: the run used that day's extract, every check passed and the
    catalogs kept their shape. So the first stage is done: Pennsylvania, Ohio and California each
    pass a whole build that publishes nothing. (10) The second stage, 2026-12-05: the other 48
    states, in seven groups of four to twelve, none published. Every one of the 51 has now passed
    a whole build at least once. Six kinds of fault came out, each fixed and then passed on a
    rerun. Delaware and the District of Columbia: the map file of a state smaller than about a
    pixel at zoom 0 starts at zoom 1, and the state check wanted 0; it now allows a lowest zoom up
    to 8, the zoom from which the app draws a state's own tiles. South Carolina and Indiana: the
    search check for "gas" from just outside the state wanted the first five results all to be
    stations, but there every station is far away and a town named like the word (Gaston, Gas
    City) comes first; the check now wants fuel found by its category to be most of the five.
    North Carolina: one Census county file failed all four quick tries while the server was slow;
    a small download now gets six tries with waits of up to a minute. Georgia, Connecticut, North
    Dakota and Illinois: search dropped counties whose outline runs beyond the state's extract
    (pieces of two rivers on Georgia's South Carolina line; Connecticut's five coastal planning
    regions in Long Island Sound; Cook and Lake County in Lake Michigan; one side of a North
    Dakota county on the state line). The build now closes such a gap with a straight line of any
    length when the line lies wholly outside the outline the extract was cut along, where the
    extract holds nothing; with that Connecticut, North Dakota and Illinois also get their own
    outline again, and about 270 places, roads and ZIP codes of the neighbour states are no
    longer listed as Connecticut's.
    Alaska, two faults: its search part took the box of its outline, which runs round the world
    because of the islands beyond the 180th meridian, so every position counted as inside the
    pack; it now takes the state table's box as the map does and leaves those islands out. And
    the five generated test routes ran between villages no road reaches, starting on an island in
    the Bering Sea; Alaska and Hawaii now name road-joined places for them (Anchorage to
    Fairbanks, Wasilla, Palmer, Kenai and Homer; Honolulu to five places on Oahu). Sizes seen,
    each state built in a small group (a state's routing part grows a little when all its
    neighbours are in the graph): all 51 together about 38 GB on a phone and 21 GB to download;
    the largest are California (2,714 MB on a phone, 1,451 MB to download), Texas (2,596 and
    1,306), Florida (1,996 and 1,171) and New York (1,519 and 801), the smallest the District of
    Columbia (34 and 17), Hawaii (72 and 39) and Delaware (96 and 49). A state's build steps took
    from under 3 minutes (Hawaii, Delaware, the District of Columbia) to 49 (California), and the
    most memory any step used was about 8 GB (New York's and California's house numbers) on a
    machine with 16. Three states passed with four of their five generated routes (Michigan, Idaho,
    Utah; four are needed); the check now names the trip that failed. (11) All 51 states in one run,
    2026-12-05, none published: every job passed. From its start to the end of the rehearsed publish
    the run took 5 hours 25 minutes: fetching 28 minutes; the one road graph of all 51 states 2 hours
    50 minutes (about 7.4 GB of memory beside the file cache, 2.9 GB of swap, 34 GB of disk free at
    the lowest); the 51 state jobs 2 hours, eight at a time (California's the longest, 53 minutes);
    the rehearsed publish 7 minutes, which wrote all 51 states and both catalogs into a folder laid
    out like the releases. Together the 51 are 41.9 GB on a phone and 22.0 GB to download. The
    largest: California (2,795 MB on a phone, 1,482 MB to download), Texas (2,662 and 1,330), Florida
    (2,065 and 1,196), New York (1,669 and 858) and Pennsylvania (1,658 and 813; its road data is 954
    MB in the graph of all states, as the tiles it shares with its neighbours now hold their roads
    too). The smallest: Hawaii (72 and 39), the District of Columbia (125 and 51), Rhode Island (186
    and 93) and Delaware (199 and 87). The largest single file to download is Florida's map, 646 MB,
    far under the 2 GB a release file may have. The publish machine had 123 GB free and fetched about
    30 GB. 48 states planned all five of their generated routes; Michigan, Utah and Idaho four, each
    because one of the places lies more than 500 m from a road. So the second stage is done: each of
    the 51 states passes a whole build, alone and all together, that publishes nothing. (12)
    Publishing step 1, 2026-12-10, on the owner's yes of 2026-12-07: the new build went onto `main`
    here and in the packs repository, and one run published Pennsylvania alone through the new
    publish job. Every job passed in 39 minutes (the extract fetched at the first try, the road graph
    6 minutes, the state job 17, the publish under half a minute for its 17 commands). The pack is
    1,290 MB on a phone and 677 MB to download, as the week before; the newest two builds stay
    published. The phone catalog and the comma catalog before and after have the same shape: only
    the week's values differ (serial, time, version, day, sizes, hashes). On an emulator the app
    found the update, downloaded and installed it, and search, house numbers and a route work with
    the new pack. The same check showed an older fault of the app (item 61). The scheduled run of
    Monday 2026-12-14 is the first weekly run of the new build.
    (13) Publishing step 2, 2026-12-11, on the owner's yes of that day: Ohio joined the list of
    states. A run that publishes nothing came first, because the list of packs now names each pack's
    road build and that code had not yet run on GitHub's machines; the list it would have written
    differed from the published one in two ways and no other (Ohio is new; Pennsylvania's entry names
    its road build). The publishing run then passed in 45 minutes: one road graph of the two states
    (Pennsylvania 286 tiles, Ohio 239), each state's pack cut from it. Ohio is 1.2 GB on a phone and
    625 MB to download. On an emulator with app 0.1.45, a phone holding the older Pennsylvania was
    offered "Add Ohio and update Pennsylvania" (1.3 GB); both were installed in one step, the map
    drew in both states without a restart, and a route from Pittsburgh to Cleveland crossed the state
    line in one piece (2 h 8 min, 135 mi). Two searches in Ohio did not put the right row first: a
    landmark typed by its common name, and an address whose street ends in "East" before the town,
    which was read as the town East Cleveland. Both go to the search work. The scheduled run of
    Monday 2026-12-14 is the first weekly run with both states.
    *The owner's answers of 2026-12-04, on the questions the build left open:* one road graph for
    all states, if it fits (above); an app item to update all of a phone's states in one step
    (item 60); when a state fails, the other states are still published that week; house numbers
    outside Pennsylvania come from OpenStreetMap and the Census files; Alaska's islands west of the
    180th meridian are left out of its pack; a state that cannot be fetched keeps last week's pack,
    and no pack is rebuilt from a kept copy of an older extract; a run started by hand publishes
    only when "publish" is ticked.

49. **The app audit's findings** (the owner, 2026-11-26: "have some sonnet agent rip apart the app for
    issues, bugs, odd functions that don't flow well, etc. I'd like to know how we can improve what we
    have"). 27 Sonnet reviewers, every finding checked by two more against the code: 92 upheld (72 by
    both), in `docs/audits/2026-11-26-app-audit.md`, grouped A to H. Proposed order (the owner
    chooses): first the rough edges of what 0.1.37 added and the update safety (group A, F7, F8);
    then "no silent failures" (group B: every failure says what happened and what to do); then the
    polish of search, the map, States, online, driving and layout (C to H).
    *0.1.38 (the owner, 2026-11-26: "Start"), built:* F1 (an estimate is not the next intent: Undo
    after End works with a place window open), F2/F3 (below full height the problem with Retry and
    "Choose start", "Finding routes...", the first warning and "Tolls" on the small card; the middle
    height has "To <destination>" and Cancel), F7 (a silent update waits for no trip in any phase and
    no state download or install: `AppGraph.quietForUpdate`), F8 (Download uses the list's entry when
    the sheet opened while it loaded; a refused start says why on the sheet), F11/F33/F34 (pickers,
    the map style sheet and the arrival card scroll; the style sheet closes when a drive starts), F20
    (a screen sliding out keeps what it showed: `keptWhileLeaving`), F21 (the stops editor closes with
    the trip by any path), F26 (the estimate plans with the trip's type, waits 350 ms after a tap, is
    asked again at the first fix, never runs ahead of a trip's plan), F27 (the swapped destination is
    "Where you were"; Start says "Guidance starts from where you are."), F28 (the drive screens keep
    their heights and "Show all steps" while a screen covers them: a SaveableStateHolder), F29 (a route
    card chosen again shows the whole route), F30 (the stops editor counts in the camera's insets;
    its buttons name their stop), F31 (Back at full height steps down; X or Back at the lower heights
    closes the route with "Directions closed" and Undo: `UndoEnd` takes back a closed route too), F36
    ("These stops are already in the best order."), F40 (the packs-changed notice stays until the last
    answer). Tests: UndoEndTest (estimate between End and Undo; a closed route back), screen tests
    (problem and Cancel at the middle height; Back steps down), AppRulesTest. 945 unit, 24 drive, 13
    search and 4 States screen tests pass. Not done in it: Undo for a removed stop (F30), the steps
    preview's "At the light" wording (F40), the arrival card's own TalkBack words and a saved flag (F34).
    *Found by the owner after 0.1.38 (2026-11-26), missed by the code audit:* (1) zoomed in on the
    States map, a tap on a state away from the centre picked another one: the map's gesture handler
    starts on the first touch (the pinch) and kept that moment's zoom; it now reads the zoom at each
    tap (StatesMapTapTest: on the old code a tap on Ohio gave Oklahoma). (2) The map refitted to the
    directions window only after the slide and a 180 ms settle: every sheet now reports how far it
    still has to slide (`LocalSheetLag`, ui/theme), so the camera gets the height the sheet is going to
    as it starts; the settle is 60 ms (RouteSheetHeightsTest: on the old code three frames in the
    camera had 255 of 575 dp).
    *Built in 0.1.44* (groups C, D, E and H and the rest of F89; every open part was checked against the
    code of 0.1.43 first and fixed with a test that failed before, except F62 part 3, the gesture repeated
    each second while a finger moves the map: the app has no JVM seam for that repeat, its test of the
    camera's side passed before too, and a 30 s swipe on an emulator checked it; the rules are marked
    "0.1.44, audit F<n>" in `docs/architecture.md`, `docs/architecture-saved-places.md`, `docs/architecture-downloads.md` and
    `docs/online-design.md`; per finding: `docs/audits/2026-11-26-app-audit.md`, "Status after 0.1.44").
    Search and the place window: Back from a search opened over results brings the pins, the list and the
    words back [F10]; "Search this area" keeps the list's height [F42]; a place you edited keeps its hours in
    the result rows [F43]; "opens Thu at 8 AM" when the opening is not today, an extension shown but not
    dialled, "Holiday hours may differ" wherever the status shows [F44]; hours and Call that a busy file held
    back come within a minute [F45]; Save and Rename stay whole on a phone on its side with the keyboard up,
    and the keyboard's Done saves [F47]; the X on a recent has Undo [F49]; the Search key closes the keyboard
    in every mode, a tap copies the address, "View all" stays in sight, "Use my position" shows greyed with
    its reason, recents and saved matches say whether they are open [F50]; a state whose search part cannot
    be used is named, a guess in another town or state says so, a house number typed without a town is found
    along the road you are on, and "View all" lists the types of the state you search in [F57]; the window's
    lowest height never drops its buttons (in a very short window they are reached by raising it) and a long
    label ends in "…" [F41]; the window and the list stay behind Android's location question and the End or
    Drop question, and Back from the new route returns to them [F19]; a stray tap beside Save or Rename keeps
    the typed name [F46]; "Nothing found in this area" and "Searching this area…" are notes, not buttons, and
    a map moved during an area search is offered again [F51]; at the arrival the destination's window sits
    above the arrival card so Done stays in reach, has no Directions, and closes with the trip [F96].
    Map and camera: a picked place or the results turn the compass off, and the sensor rests while the app is
    not on screen; after a tapped place my-location says "Show my position", as its press does [F58]; closing a window after guidance ended no longer slides the map back to the car [F59];
    a pinch or a two-finger turn while following keeps following at the zoom you chose, a long pan while
    guiding is not cut by Recenter's timer, and a tap up to 20 dp from a label still hits it [F62];
    my-location says "Looking for your position" until a fix comes, a compass tap without a heading says why,
    and End while driving keeps following you, north up [F63]; one camera move at Start and End, not two
    [F60]; Overview and Recenter take a tap anywhere in 48 dp [F64]; coming back through Recents after Android
    closed the app opens the map on your position [F94]; zooming in after a pick's tap turns its button on,
    a point outside the states has one line, a point saved before its street was known gets the street line
    in the same run, a read-only saved file keeps its sentence after OK, and a row of the list opened from
    Settings opens its Edit menu [F97]. States and downloads: each tap on "Search states" brings the field up [F65]; the list
    follows every selection, the same state again too, an update shows "↻" on the map, and a pan while zoomed
    in no longer leaves the map blank when the finger lifts [F66]; Free up
    space asks Android for the whole need, with two fallbacks [F67]; a failed update leaves a normal row, a
    paused update says so, the Update sheet's house-number box is its own, Check again says "Checking the
    list…" and then the time, and stopping an update says the state stays [F70]; TalkBack reads the job
    card's title, not every tick, a greyed Update says why, and "... is ready" or a failure come with the
    phone's normal sound [F71]; the Cancel question closes when the job can no longer be cancelled, Details
    and OK act on their own banner, the map no longer flashes before the first-run picker, a busy installer
    is waited for quietly, and a file missing for a moment no longer deletes the download [F68]; the States
    screen never opens under the first-run picker [F69]. First run, layout and messages: Back on "Choose your
    state" is the bar's second button, "Look at the map while you wait" is remembered at the next start, it
    reads "Look at the map" after a failure, and a refusal at Start is not asked again by a download [F93];
    bars sit above an open window instead of over its buttons, and TalkBack reads bars and message cards
    [F22]; the failed-map card sits with the other messages, says what happened, and has Try again, States
    and OK [F23]; a line said again keeps its whole 4 s, and a sent note ends with "Note sent to
    OpenStreetMap", a refused one with "OpenStreetMap did not accept a note." [F24]; Settings and Saved
    places keep clear of the camera hole and a side navigation bar, their rows at most 600 dp wide [F98]. The planner's texts: the far-stop warning in the user's units with
    the stop's name, a problem names the place instead of "Stop 2", Retry only where asking again can help,
    and a stop on a lake or empty land of an installed state reads "No road on the installed maps is near
    ..." instead of asking to install a state [F89]. The re-check found F52 and F59 fixed already (F59's
    one remaining path is the fix above).
    *Left for the owner in 0.1.44:* every place looked at stays a recent, the 0.1.40 decision [F48]; an
    empty tap on the map closes the place window, a raised one too, item 47's decision [F62 part 5]; a tap
    on a stop's or the destination's pin opens nothing, and while a trip exists a place tapped low on the
    map can end up under its window [F62 parts 6, 7b]; a house the search engine itself located in another
    town still reads "Exact address" [F57 part 2]; "Street only" stays where no point or range along the
    road covers the number [F57 part 3]; after a picked place the first my-location press turns the map
    north up before it goes to you (rules K1a, K1b; the button now says so) [F58 part 4]; the overview goes
    back by itself after 10 s, with no countdown [F64 parts 2, 3]; a point with no named street within 60 m
    keeps its coordinates: "Near <town>" or a wider reach for the street, to choose [F97 part 3a]; a States
    button on a failed route sheet, and with it naming the missing state ("Install the Ohio map") [F89 part
    3]; a pin on a lake of an installed state still says "Outside the installed maps" in its window [F89
    part 6]; what only a real phone shows: a pinch while following, a pin from a long press low on the map,
    the sound of "... is ready", and whether the phone's storage page reads the bytes Free up space sends
    (the whole need, as Android's documentation asks) as the total [F62, F67, F71]; a double tap while the
    map follows a moving position still loses its zoom at the next position [F62]. Older than 0.1.44 and
    seen in its checks: after Download on the States screen the new job's card is added above the part of
    the list in view, so it is not seen until the list is scrolled up; while guiding, a place window opens
    over Recenter and the speed signs.
    *The stale search test*: the test of an address found by its house-number range took a Brookville
    street that later gained address points, so it failed on a correct answer; it now picks, by a fixed
    query of the address file, a street with ranges and no points whose number no namesake has, and keeps
    its checks unchanged. It passes.
    *The owner's answers (2026-12-04, on the report of 0.1.44: "Go with your recommendations. Go ahead with
    0.1.44."):* Free up space sends Android the full size the download needs, as Android's documentation asks,
    not the part that is missing: built into 0.1.44 [F67]. Kept as they are: every place looked at becomes a
    recent [F48]; an empty tap on the map closes a raised place window [F62 part 5]; after a picked place the
    first press of the position button turns the map north up before it goes to you, and the button says so [F58
    part 4]; the overview goes back by itself after 10 s, with no countdown [F64 parts 2, 3]; a pin on a lake
    inside an installed state says "Outside the installed maps" in its window [F89 part 6]. Waiting for the
    search reference data, which is not on the build PC: "Street only" answers [F57 part 3] and "Exact address"
    for a house the search engine itself located in another town [F57 part 2]. Chosen for a coming batch:
    `Near <town>` instead of the coordinates for a point with no named street within 60 m, item 57 [F97 part 3a].
    Small items, not chosen for a batch yet: a States button on a failed route sheet, with the missing state's
    name [F89 part 3]; a tap on a stop's or the destination's pin opens its window [F62 part 6]; the two older
    ones named above (the new job's card out of view after Download with the phone upright; a place window over
    Recenter and the speed signs while guiding); and, also seen in the checks of 0.1.44: "Search this area"
    sometimes opens its new list scrolled, and lists some places twice (a fuel point and its shop); after Undo
    of "Directions closed", Back goes to the bare map, not to the place window; in a raised place window the
    button row scrolls sideways with no hint, so Call or Website can be cut at the edge; looks: Alaska's
    selection outline is a white blob, Saved places has a lighter top band than Settings, the speed sign touches
    the map credit, "Fastest" can label the slower route when highways cannot be avoided, the arrival window has
    a small extra gap. For a real phone (emulators could not show them): the checks named above [F62, F67, F71],
    and the double tap named above, a known gap: the owner will say whether it matters [F62]; built and tested
    but not yet seen on a screen: the marks and rows of a state with an update waiting, a failed download's
    notification, the failed-map card, "Note sent to OpenStreetMap" and its refused form, TalkBack's
    announcements, the "Looking for your position" state, the far-stop warning on the route sheet. Weaker than
    the audit asked, as built: in a very short place window (a phone on its side) Save is reached by raising the
    window [F41].
50. **The play test's findings** (the owner, 2026-11-26: "Maybe we need to do another audit of sonnet
    play testers that can look at how the app works rather than the code?"). Sonnet testers used 0.1.39
    on three emulators through screenshots (8 missions); every finding was reproduced by a fresh tester:
    34 yes, 22 partly, 8 no, in `docs/audits/2026-11-26-play-test.md`, grouped A (bugs that get in the
    way), B (confusing flows), C (wording and polish). New against the code audit, among others: in
    landscape with 3-button navigation the Settings and Map style buttons sit under the system buttons
    (P1, F98 confirmed); the raised place window pushes the position button onto Map style (P7); the
    arrival view shows only the destination point, without the car or roads (P4); Add stop's field is
    not focused (P26); Rename puts the cursor before the old name (P56). The owner chooses what to fix.
51. **Add a stop on the map, sorted by the time it adds** (the owner, 2026-11-26: "'Add a stop during a
    trip' should show the map so the user knows where the stop is, and on the list, it should be sorted
    by what takes the least amount of time to route to, like a '+2 min' showing how much time it adds
    to the original route having to route to and from the original path"). Proposed: the route stays
    drawn with the results pinned on the map and a results window below; each row says "+N min" (time
    to the place plus from it to where the stop joins, minus that leg's time now; "On the way" under a
    minute), nearest first among equals; places along the route ahead, not only near the car; a tapped
    row previews the new route with its arrival time and an "Add stop" button. The detours come from
    the routing matrix (Best order's: on the owner's phone a 1x40 took 1.0-1.9 s, experiment 09), so
    the list waits for them briefly rather than re-sorting under the finger.
52. **Directions handed over by another app** (the owner, 2026-11-27, with a screenshot of a restaurant
    app's "Get Directions" chooser listing Maps, Explore, Galaxy, Lyft and OsmAnd: "we should make our
    app work like the rest of these apps do when you click a button for directions"). Beamline appears
    in that chooser: `geo:` links (a point, a point with a label, or `q=` an address), `google.navigation:`
    links and the Google Maps directions links other navigation apps also accept. A point opens the
    route preview to it; an address is looked up in the installed states (one clear match: the route
    preview; otherwise the search with the address typed in; outside the installed states: says so).
    Nothing starts driving on its own (Start stays one tap). During a trip the place is offered as a
    stop (item 51's card) or as the new destination. What another app hands over stays on the phone
    and is never logged (PV2). Was the "place handed over by another app" idea of item 6.
    *Built in 0.1.40* (`docs/architecture.md` 3.11, rules H1-H8): Beamline is listed by the "Get Directions" and "Open
    with" choosers of `geo:` and `google.navigation:` links (Google Maps and OpenStreetMap web links too, once the user
    gives them to Beamline in "Open by default" on Android 12+); a point opens the route preview, named by the link's
    label or what the packs know there; words are looked up offline (one clear match: the route preview; a state not
    on the phone: said so; else the search with the words typed); during a trip the place opens as item 51's card with
    "Add stop" and "Go here instead"; nothing of a link is logged or sent.

53. **Ideas from StreetComplete for the OSM editor** (the owner, 2026-11-27: "Think we can use
    https://github.com/streetcomplete/streetcomplete to improve our OSM editor?"). StreetComplete (v65.0,
    read at commit 8066dcc) is GPL-3.0-only and most of its art CC-BY-SA, so none of its code or images
    comes into Beamline (MIT); its ideas and OSM's tagging conventions do. Usable as they are, with their
    notices: osm-opening-hours (MIT), osmfeatures (Apache-2.0), iD's id-tagging-schema (ISC), the Name
    Suggestion Index (BSD-3; a separate data licence not confirmed), countrymetadata (CC0);
    countryboundaries is LGPL-3.0. The owner chose these, as the next batch after 0.1.40; on 2026-11-28
    the owner narrowed the batch to a place's hours, phone and website plus item 54's app fixes ("We can
    drop Speed-limit sign changes. and Brand and type suggestions ... We can keep the app fixes, 'Were you
    there?' check, and One quick question when you arrive"): the batch is a, c, d, e, g (reshaped) and
    item 54 a and b; b and f are dropped.
    a. **Conflicts per field.** Today any change on OSM after an edit sends the whole edit back for
       review (`OutboxSender`, REVIEW). As StreetComplete does (`StringMapEntryChange.conflictsWith`): each
       changed tag keeps its old value; the edit goes onto the newest version unless someone changed one
       of the same tags to a different value; only then does it come back to the user.
       *Built in 0.1.41:* `EditPlans` checks each tag at send time (a third value, a node moved more than 50 m or a
       deleted place sends it back); a 409 is read again once; what OSM already has is not uploaded again.
    b. *(Dropped by the owner, 2026-11-28.)* **A posted limit says so.** The speed-limit fix (online-design.md 4.7) also writes
       `maxspeed:type=sign`, and offers the yellow advisory sign (`maxspeed:advisory` with
       `maxspeed:type:advisory=sign`), as StreetComplete's AddMaxSpeed does in the United States. A road
       that already uses `source:maxspeed` keeps that key instead.
    c. **"Still right?" in one tap.** At a place (arrived and parked, or standing near it; never while
       guiding) its hours can be confirmed with one tap, which writes `check_date:opening_hours=<YYYY-MM-DD>`;
       the app offers it again when the check is a year old (StreetComplete's interval for hours).
       *Built in 0.1.41 (the pipeline):* `HoursCheck` writes `check_date:opening_hours` only, while OSM still has the
       hours seen; asked again after 365 days of the user's own last check (`HoursCheck.due`). The question
       (`docs/online-design.md` 4.8, rules AP1-AP12): at a place's details height, while the phone stood within 80 m
       in the last 2 minutes, signed in and with Contribute on, never while a trip is driven: "Hours still right?"
       under the week, "Yes" (one tap: `check_date:opening_hours` of the day, no summary, Undo in My reports for 12
       hours) and "Edit hours" (the edit form at its hours); after Yes "Hours confirmed" for the day. Offered again a
       year after the user's own confirmation or hours edit (My reports' items; removing the row forgets it). The
       arrival card asks it too (g).
    d. **Undo after upload** for 12 hours, from My reports: the reverse of the tag change, with the same
       per-field conflict check (StreetComplete's RevertUpdateElementTagsAction).
       *Built in 0.1.41:* "Undo" on a sent edit in My reports for 12 hours; the reverse goes through the outbox, a tag
       changed since is left alone, and the row says when nothing could be undone.
    e. **Were you there?** The app keeps the phone's recent positions (the last 10 minutes, in memory only:
       never stored, sent or logged). An edit made when none of them was within about 80 m of the place
       asks "Are you sure you checked this on-site?" (StreetComplete's SurveyChecker). The owner changes
       the decision of 2026-11-21 (online-design.md 4.2): the changeset of an edit made at the place
       carries `source=survey`; any other edit carries no source. The first time, the app says that this
       tells everyone the user was there at that time.
       *Built in 0.1.41:* the last 10 minutes of positions in memory only; "Are you sure you checked this on-site?"
       beyond 80 m; `source=survey` for an edit made at the place, with a first-time notice ("Your edit says you were
       here"); an edit opened from a question at the place counts as made there.
    f. *(Dropped by the owner, 2026-11-28.)* **Brand and type suggestions** for "Add a missing place" and "This is now a different business":
       osmfeatures with iD's presets and the Name Suggestion Index, trimmed to the United States (typing
       "Sheetz" gives the gas station's type and brand tags); and the fuller list of the old business's
       tags removed on a replacement (StreetComplete's `removePlaceRelatedTags`).
    g. **One question on arrival** (reshaped 2026-11-28 to the batch's focus). Arrived and parked at a
       place whose hours, phone or website OpenStreetMap does not have, at most one quick question
       ("This place has no hours on the map. Add them?") that opens the edit form at that field, with
       "Not now"; never while guiding. (First outline: parking fee or access, EV charging, self-service
       fuel.)
       *Built in 0.1.41* (`docs/online-design.md` 4.8): arrived (ARRIVED, not simulated) and parked (stopped 15 s;
       moving 3 s hides it) at the destination, at the place, signed in: one question in the arrival card above Done:
       no hours, "This place has no hours on the map. Add them?"; hours not confirmed by the user for a year, "Hours
       still right?" with the week (Yes / Edit hours / Not now); no phone or website, "This place has no phone number
       on the map. Add it?" (the website, or both, alike). The edit button opens the form at that field (the phone and
       website with the keyboard up). Only businesses (not churches, hospitals, schools, parks, stations, ...),
       nothing while the user's edit of the place waits, a place answered at most once in 90 days
       (`no_backup/arrival-asked.json`, answers only).
    Not chosen or not fitting: a check for an existing note before posting one (offered, not chosen);
    splitting a way where the limit changes (the app changes tags only); photos on notes (StreetComplete
    runs its own photo server); GPS traces; statistics and achievements; its walking questions.

54. **After 0.1.40's emulator replay** (the owner's answers, 2026-11-27, after the replay of the play
    test on 0.1.40):
    a. **A tapped place wins over following** (P8). While the map follows the car, a place tapped on the
       map today keeps the follow (rule K1b), so at the sheet's full height the place can slide off the
       top. The owner: the tapped place wins. The tap ends following and keeps the place in view above
       the sheet; the location button brings following back.
       *Built in 0.1.41* (rules K1a, K1b): a tap on a place while following ends the following where the map is
       (turned as it was, the compass no longer leading), and the place is kept in view above its window at every
       height as on a map that was not following; one press of the location button gives the following back as it
       was (north up, or turned by the compass); closing the window leaves the map where it is.
    b. **The map while typing in Add a stop** (item 51). The Add stop search opens full screen with the
       keyboard up, and the route map with the pins comes only with a chip, Enter or a row; the typing
       suggestions show distances, and "+N min" comes after Enter. Two testers expected the map while
       typing. The owner: next batch, the trip's route map stays in view above the field while typing.
       *Built in 0.1.41* (rules S12, K8): the Add stop search is a panel over the trip's map: upright on the
       keyboard, half the room under the banner, the map above it; on its side in the start panel, the map beside
       it (while guiding with the keyboard up it covers the banner, as the search page did). The map frames the route
       ahead the search looks along, top-down and north up, the car kept in view; no pins while typing (Enter, a chip
       or a row puts them on the map with "+N min", as before); the speed pair stays above the keyboard. "View all"
       and Saved places still open over the whole screen; an arrival or the end of the trip closes the search.
       The play test of 0.1.41: on its side with the keyboard down the banner and its lane row left room for one
       row; there the banner now leaves out its lane row while the panel or the stop results' window is under it.
    c. **The stop preview keeps its close view** (rule K8): it frames the leg into the stop, not the
       whole new route (the owner, as built).
    Seen in the replay, not decided: the result pins all look the same and bunch where most places are;
    numbered or labelled pins would be a new design.

55. **A house number on a rural state route shows "Street only"** (the owner, 2026-11-28, on 0.1.41,
    with a screenshot: "Why is this street only?"; the address typed stays out of this file). Typed:
    a house number and the road's name, no town. Found on the PC's copy of the PA pack:
    a. With no town or ZIP typed, the street results locate a number only from exact address points
       (`SearchService`: the address lookup with its census ranges runs only with a town or ZIP, so a
       road of that name elsewhere in the state does not win; without a town, the lookup alone indeed
       picks the same number near Pittsburgh). This stretch has no address point near that number.
    b. OSM names the road "William Flinn Highway" (PA 8); the census (TIGER) ranges spell it "William
       Flynn Hwy", so the street the search shows cannot see them by name.
    c. The census range that covers the number is filed under a neighbouring town's ZIP, so even the
       typed town did not match; only that ZIP gave the estimated position.
    *Proposed fix:* when a house number is typed and a street result has no located house, look the
    number up along that street by place, not by name: address points and census ranges whose edges lie
    along the street shown (any spelling, any ZIP), nearest to where the search is ranked; the row then
    says "Estimated" with the number. No town needed, and the answer stays where the user is looking.
    *Built in 0.1.42* (rule S4, `SearchService`, `AddressIndex.alongStreet`): with no town or ZIP typed, a
    house number is looked up along the street row nearest to where the search is ranked (the place the words
    name, else the position; with neither, the first street row); when the engine located the house on that
    street, nothing more. Its own answers first, else those of the road's next pieces (rows of the same name
    whose line starts or ends within 40 m of its line). Census or OSM ranges covering the number count, whatever
    their spelling or ZIP, when their point lies within 25 m of the line on an edge running within 30 degrees of
    it (a crossing street's range at the corner does not count, nor an edge of no length); address points within
    200 m of the line count only on the street's own name (its join key, OSM's other names; never the search
    pack's derived keys, which drop a direction: "main street" for "South Main Street") or its join key's core
    with no part contradicting it ("12 N Main St" is never "12 South Main Street"), or a spelling one letter off
    (cores of 7 letters or more) proven by its own range along the line ("120 Example Hill Ln" is never "120
    Example Mill Lane"); a derived key or a route number's highway alternative ("twp 8" for "sr 8") gives ranges
    only. The closest name wins, then a point, then the nearest to the line, then the nearest to where the search
    is ranked. The answer goes first as "Exact address" or "Estimated address", titled with the number and OSM's
    name when it is under the street's own name, else with the data's name ("120 E Main St" for "Main Street",
    "9161 Breiningsville Rd"), the town and ZIP the data files it under below; not when the engine located a house
    within 200 m of it or of its street's line, or on its own row (no house twice: a road crossing a municipal
    line, the house just past it; a rural house 300 m back from the road; but each piece of a road crossing a
    county line keeps its own number). A road of the
    name elsewhere never answers, not even one the list shows; another state named: nothing. With a town or ZIP of
    the pack's state typed: a house the engine located in or near that place is the answer (the town's lookup is not
    run); else, when the lookup locates no house there (only the street, nothing, or a guess elsewhere:
    case c above, the range filed under the next town's ZIP), the same along the street rows in that place (at most 3,
    nearest first; the answer of the nearest row with one, which only a row joined to it or in its municipality may
    beat: never a road of the name in another of the town's municipalities for a closer name): in a municipality the place is or whose mail it takes (a borough that is the postal town of the
    township around it reaches the township's stretch of the road, though its own piece need not join it), or within 5 km of the place the words name (12 km for a postal town or a ZIP). A match of the typed town
    (the street's municipality served by it, or the answer filed under it) goes first in place of the guess; else
    the answer comes after the engine's rows. A typed town that locates the house: as before, unless the engine
    located that house; another state typed: as before. A link's
    words (H6, item 52) take such an answer as their address only when a typed town matched it (else the search
    list opens, as before).
    Checked on the PA pack with public roads far from the reported one: Lycoming County, OSM "Wolf Run Road" (alternative
    name "Wolfe Run Road"), census "Wolfe Run Rd" in ZIP 17771, no address point: "451 wolf run road" with no town
    gives "451 Wolf Run Road, Trout Run, PA 17771, Estimated address" (screenshot on the emulator, 0.1.42 debug);
    Lehigh County, OSM "Breinigsville Road" (no other name), census "Breiningsville Rd": "9161 breinigsville road"
    gives "9161 Breiningsville Rd", estimated (JVM test). Cost added on the PC's JVM against the PA files, first
    query / the identical query again (its answers kept in memory: a cache hit, as when the same query runs
    again): 280 house-number queries over the state without a town, p50 1.8 / 0.3 ms, p90 3.8 / 0.7 ms, p99 8.6
    / 1.5 ms; Philadelphia's 40 longest streets (Roosevelt Boulevard, the expressways) with a number outside every
    range, p50 6.9 / 0.8 ms, p90 16.7 / 2.3 ms, p99 37 / 3.2 ms (the first query reads the city's 11,000 streets
    once), with a number from the street's id 4.8 / 0.4, 9.6 / 0.9, 18 / 1.0 ms; the 280 with the street's
    municipality typed, the whole address step 6.7 ms at the median against 1.3 ms before (the tail, about 110 ms
    at p90, is the typed-town lookup's own, as before; it is not run when the engine located the house there).
    *Changed in 0.1.46* (rule S4; the owner's answer of 2026-12-14 at the top of this file): with no town typed
    (or words that are no town of the address file), up to three houses with the number lead the list, each with
    its own town on the second line: the houses the search located on the typed street, the answer along the
    street shown (now for the number as typed: "5 1/2" is 5 1/2, not 5), and a lookup by the typed street's name
    or route number around the place the words name, else the position: the streets of that name (and of a like
    name when a type word, a direction or a route form is typed) stored within 25 miles, their points of the
    number, else their ranges covering it. Without a type word, a direction or a route form the lookup runs only
    when the search read no category and no brand, and then for the name as typed only ("11 hill" leads
    nothing). The houses are ordered by the street as typed before a street of a like name, then by the distance
    (an exact point counts 5 km nearer); a house of the lookup never stands before a house the search located
    exactly on the typed street. A house the search located more than 25 miles away leads only as the first row,
    and only when no other house of the number lies within 25 miles, or when the search itself put it first and
    no house along the street shown was found; otherwise it is the search's own row lower down (it can fall off a
    full list: the second limit below). The house along the street shown always keeps one of the three places.
    Words handed over by another app (a link) open such a house straight away only when a typed town or ZIP
    matched it; with none, the list opens with the house first, as for the house along the street since 0.1.42.
    A road of another class found only through the route number (a county road for a typed state route) comes
    after the typed route's. The walk along the road also follows pieces under other local names that share the route
    number of the piece it began on. With a town or ZIP typed, the houses the search located there, the town's
    lookup and the answer along its streets are gathered together and up to three houses in that place lead; when
    nothing at all is found for the town, the lookup by name runs around it, and a house outside the town is the
    last row with its note. Measured in `docs/address-gauge.md` (second reading).
    Known limits of 0.1.46, accepted with it (sizes measured on Pennsylvania with the address gauge of
    `docs/address-gauge.md`, searches typed with no town):
    - At most three houses lead, and not always the three nearest: a house on the street as typed stands before
      one on a street of a like name. Where more streets of the name within 25 miles hold the number, the wanted
      house can be missing from the list; typing the town usually finds it. Of the county address points typed
      with no town (the gauge's set A), about 1 search in 20 leaves a house of the number within 25 miles without
      a place while a farther one leads; that house is the wanted one in fewer than 1 search in 100.
    - A house the search located more than 25 miles away leads only as the first row, and only when no other
      house of the number within 25 miles is found or it is the search's own best row with no house along the
      street shown; when it leads nothing, three leading rows above it can push it off the list of ten rows (2 of
      12,000 searches made 60 km from the house, over four draws). Typing the town usually finds it.
    - An estimate and an exact address with the same number on like-named streets within 500 m are shown as one
      house, the exact one. Mostly that is right, but it can hide the right estimate behind an exact address
      about 200 to 350 m off: 4 searches (3 houses) of 40,000 typed with no town in the gauge's sets A, C and D,
      over four draws.
    - Two state maps merged in one list are checked by tests and by searches typed on an emulator with four
      state maps installed, not by the gauge, which reads one map at a time.
    - A town name that exists in two states: "626 state st erie" with Pennsylvania and Ohio on the phone lists an
      Ohio row second until the state is typed ("626 state st erie pa").

56. **Arrived at the destination, but the app did not say so** (the owner, 2026-11-28, on 0.1.41: "I noticed
    that I can arrive at my destination, but it still doesn't show that I arrived. Is there a certain distance
    I need to get to for it to be marked as arrived?"). Until now an arrival (rules A1-A3) needed GUIDING, a
    deciding fix (accuracy 30 m or better) and the car within 30 m along the route of the route's end (or 40 m
    past it), so it failed for a car parked elsewhere in the lot or more than 30 m short, for one that pulled
    off the route into a lot or driveway the route does not use (off route confirmed: REROUTING, where nothing
    arrives, and the new route from the parked car ended tens of metres away), and for GPS poorer than 30 m by
    buildings. A first design (a stop counted as parked after some seconds off the road or a minute standing,
    no re-route near the stop) was dropped by the owner the same day: "I think it can be simpler than that.
    Simply getting close enough to the location should count as arriving, but not so much focused on the
    location's pin, but the road that the route ends at."
    *Built in 0.1.42* (rule A4, `guidance.json` `arrival.reach_m` 50, `reach_route_m` 200,
    `reach_off_route_max_mps` 10): the end of the leg being driven is reached when a usable fix is within 50 m, in a
    straight line, of the point that leg's route ends at (the road, lot or door point, not the place's pin); in
    GUIDING and in REROUTING, on every leg: an intermediate stop is reached as before (A2), the last leg's end gives
    ARRIVED (A3: the arrival card and the camera's arrival view go on from there unchanged). A1's 30 m along the
    route and 40 m past stay. The re-route near the end is left as it was: the reach arrives in REROUTING too (the
    JVM test of a lot beside the end goes through REROUTING and arrives). Accepted with it: on the route the
    arrival comes about 50 m before the end instead of 30, so a car waiting at a red light 40 m before the end
    arrives. Not in a simulated drive (its car drives the line to the end; the golden trace is unchanged) and not
    on a dead-reckoned tick in a GPS gap.
    The review of A4 (2026-11-28, an independent reader; all fixed in 0.1.42 with a JVM test each that failed
    first): (1) a leg that passes within 50 m of its own end before reaching it (the C6 trip's leg to a stop on
    I-90 passes 25 m from it on the other carriageway, 4.4 km before) reached it there; now on the route the reach
    counts only within 200 m of the end along the route, off the route only at 10 m/s or slower. (2) A stop
    reached 36-50 m short re-routed the car still standing short of it (its next leg starts at the stop); a fix
    within 50 m of the stop just reached no longer counts as off the route. (3) Phone safety: the arrival question
    (item 53g, AP3) could show at a red light short of the end after an early arrival; its 15 s now count only
    while the car stands within 30 m of the route's end or more than 15 m off the route's line. (4) One poor fix
    (31-50 m, a multipath jump) within reach while the car was 120 m back arrived and deleted `trip.json`; such a
    fix now counts only after a usable fix within reach. (5) A stop reached with four or more maneuvers still
    ahead left *U* on its departure; the session now moves past all of them. (6) The re-route asked again after a
    stop reached in REROUTING has a test holding the old answer; the arrival ends the off-route count. (7) A
    skipped stop blocked the arrival (REROUTING back to it from the destination's lot); off the route and slow
    within reach of the destination's end, the trip now ends ARRIVED, the skipped stop left unreached.
    The reviewer's second reading (2026-11-28; fixed in 0.1.42, tests failing first): a skipped stop ends the trip
    only when the car is stopped there and some fix since Start was more than 300 m from the destination's end
    (a round trip standing in its driveway at the start, or a slow pass by the destination on the way to a stop
    beyond it, ended the trip); the spot of the stop reached short stops hiding an off-route car at the first
    fix farther than 50 m from it; the arrival question's check of the route's line looks at its last 1 km only.

57. **A point with no named street close by reads `Near <town>`** (the owner, 2026-12-04, on the report of
    0.1.44: "Go with your recommendations."; item 49, audit F97 part 3a). A dropped pin, or Home and Work set
    from the map, with no named street within 60 m shows its coordinates today (item 31 c); about 7 % of
    Pennsylvania's address points have no named street that close. Of the two ways item 49 names, `Near <town>`
    or a wider reach for the street, the owner chose `Near <town>`, for a coming batch. Not built yet.

58. **A "Safer" route type** (the owner, 2026-12-04: "we have routing options for faster and simpler, but I
    think it would be nice if we had an option for "safer". That will need some research into what safer
    means and how we can apply it, but my first thought is routing the user towards more protected left
    turns instead of unprotected left turns."). For later; research comes first. To weigh in it:
    - What the map data can tell: OpenStreetMap marks traffic lights and turn lanes, but almost never
      whether a light gives left turns their own green arrow. "Protected" can only be estimated (a light
      and a left-turn lane); an unprotected left is easier to recognise (no light, across or onto a larger
      road).
    - How it could be built: Simpler already asks the engine for several candidate routes and picks by a
      count, within a limit on added time (`packbuilder/routing/presets.json`). Safer could count risky
      manoeuvres the same way: left turns across traffic without a light, crossings of a main road without
      a light, U-turns. Whether the engine can be told directly to charge for such turns is to find out.
    - What crash research may add: road types, roundabouts, speed.
    - The name: "Safer" promises more than the data can show; the option should say what it does.
    Not designed, not built. Issue #19.

59. **Sensing turns with the phone's motion sensors** (the owner, 2026-12-04: "taking more advantage of the
    devices compass to tell when the user is starting and completing a turn so we can mark a turn as
    complete more quickly, or telling when a user is turning off route more quickly. This would need some
    work since some users would have their phones mounted, but others maybe pass the phone to a passenger,
    or may just have an unstable compass, so we would need a way to tell when to use the compass and when
    to ignore it during routing."). For later. To weigh in it:
    - Today guidance follows GPS positions and their course, so a finished turn and a wrong turn are
      noticed a few seconds after the car has turned.
    - Which sensor: a turn is a change of direction, which the gyroscope measures without the magnetic
      compass. A car's steel and magnetic mounts disturb the compass; the gyroscope is not affected.
    - When to trust it: only while the phone moves with the car. Signs: its tilt stays the same, and its
      measured turning agrees with the GPS course over the last stretch. A phone picked up or handed over
      changes its tilt at once; then the sensors are ignored and guidance works as today. In doubt, ignore.
    - What a sensed turn may do: bring the next instruction sooner, and start looking for a new route
      sooner; whether it may declare "off route" before a position agrees is to decide.
    - It needs recorded real drives (emulators cannot show it); recordings hold positions and stay off
      the repository. The link to the car (under Later) could give the same signal from the car itself.
    Not designed, not built. Issue #20.

60. **Update all of a phone's states in one step** (the owner agreed on 2026-12-04, on the report of
    the work on every state's packs, item 48). A phone holds routing packs of one road build only, so
    with two states on a phone neither can be updated alone: the app downloads the new pack and then
    refuses it, and the way through today is to remove one state, update the other and add the first
    again. In a week in which one of the two states kept last week's pack, even that leaves the phone
    with one state. Wanted: one action that updates every installed state together, and that keeps
    what works, saying why, when the catalog does not offer all of them in one road build. It matters
    from the day a second state is published. The owner agreed to its behaviour on 2026-12-07: one
    "Update all" with the total size, and a phone with one state sees what it sees today; all states
    are downloaded first and switched in one step, the maps on the phone work until then and the
    switch waits for a trip's end; in a week in which one of the phone's states got no new build, no
    update is offered and the screen names the state it waits for; adding a state while the phone's
    states are a build behind updates them in the same step, and a new state that is itself behind
    is refused before any download; the catalog says which road build each pack comes from, so
    nothing is downloaded in vain; the new packs lie beside the old ones until the switch and the
    app says first how much space that takes. *Built in 0.1.45* (tested on an
    emulator with two and three small states; a phone with one state sees what it saw before).

61. **After a state is updated, the map reads the new file wrongly until the app is restarted**
    (found 2026-12-10 by the emulator check of the first pack from the new weekly build; the fault
    is the app's and is older than that build). When an update is installed while the app is
    running, the map keeps what it had already drawn, but every map tile it reads afterwards fails
    to draw, so ground not yet seen stays empty or coarse; search, house numbers and routing use the
    new pack at once. Restarting the app cures it. Seen on 0.1.44 and on a build before it. Why, as
    far as read: a state's map file keeps its place and name through an update, the app skips a
    map style that reads the same as the one shown, and nothing tells the map that the file behind
    it is a new one. *Built in 0.1.45*: after an update the map reads the state's
    new file at an address of its own, so the style is loaded again and nothing of the old file is
    reused (`docs/architecture.md`, 2.2 rule 5). Checked on an emulator with two states updated
    while the app ran: ground not seen before the update was empty before the fix and draws at once
    with it. It lay on the path of item 60, which switches several states at once.

62. **A chain's name as a row of its own while typing: "See locations"** (the owner, 2026-12-22, with a
    screenshot of another map app). When the letters typed so far begin the name of a chain that has
    places in the installed maps ("she" for Sheetz), a row for the chain itself leads the list: its
    name, and under it "See locations". A tap writes the chain's full name into the search box and
    shows all of its places near the driver, nearest first, in the list and on the map, as a search
    for the full name does (item 29). The search already tells a chain from a single place (a least
    number of typed letters, a least number of places); the row is new. It needs nothing from the
    network and nothing leaves the phone.
    *Open before building:* where the row stands among recent searches and places; whether it shows
    how many places there are and how far the nearest is; whether each row gets an arrow that only
    writes its words into the box; which chain leads when two names begin alike.

63. **The two route cards keep what their names promise** (found by a check of planned trips; the
    owner's decision on what Simpler counts, 2026-12-22). Until 0.1.45 each card was planned alone,
    so the card named Fastest could be slower than the other, and Simpler could have more turns. On
    129 trips between public places of Pennsylvania and Ohio the Fastest card showed more minutes than
    the other on 4 (with Avoid highways on 14), and a quicker route that the planner had seen was not
    on the Fastest card on 24 (37).
    *Built in 0.1.46:* one plan gives both cards and they appear together (`docs/architecture.md`
    2.11 "The route sheet", rule P2); Simpler counts real turns and is a card of its own only when it
    saves at least one; on a trip that starts, stops or ends on a road the driver avoids, Fastest uses
    at most 250 m more of that road than the trip's own avoid route does, and Simpler at most 250 m
    more than Fastest, even when a quicker route would use more (the 250 m: the owner's decision of
    2026-12-22; with none, a much quicker route was left out to save a few metres); a road that can be
    kept within its limit stays within it; the time on Directions is that of the card that will
    stand selected, and the look at a stop before the drive compares like with like; on legs over
    150 km the traffic lights after the first 150 km stand at their own junctions (before, on 4 of
    40 long public trips, 18 of 40 with Avoid highways, some stood too far on or twice, and "At the
    light" was missing or wrong at some turns). The routes gauge counts the names
    (`docs/route-gauge.md`).
    *Left as it is:* a new route during the drive is planned with the trip's type alone, so it can be
    slower than the card's.
    *Not checked yet:* a real phone (the time until the cards show, a long trip).

64. **Six faults found by reading the app's code** (a review of the whole app, 2026-12-22; all six
    are mended in code and tests).
    *Built in 0.1.46:*
    - *A stop is ticked off only when the car can have driven there.* On a route that uses a road
      twice (out to a stop and back), a position could be taken for a later place of the route, and
      the stop was ticked off without a visit: from a lot beside the road, after first driving the
      other way, after an early or a missed turn. Now the search for the car ends at the next stop,
      or as far as the car can have driven since its last position, and of two places of the line
      about equally near the expected one is taken (`docs/architecture.md` 2.4). The price: a stop
      left out on purpose, or one visited only from more than 50 m away (parked deep in a large
      lot), stays open, and the app leads back to it until the driver removes it.
      The first position after Start, and after every new route, is looked for up to the first
      stop only as well (the owner's decision of 2026-12-24). Before that step, when the first
      position carried no course or Start was pressed after the car had set off the other way, a
      stop was ticked off without a visit in 5 of 10 emulator drives; with it in none of the same
      drives. Its price: a trip started after the first stop was passed leads back to that stop.
    - *A damaged file of one state costs only what it holds.* When the check of a state's search
      file or house-number file failed, the whole state left the phone's roads. Now only that
      state's search, or its house numbers, is switched off and routes still plan; a state the app
      cannot use at all stays on the States screen with what to do and Remove.
    - *The search screen names a state whose search is switched off*, beside the rows of the states
      that work.
    - *After an app update the route engine's settings file is written anew* when it is missing or
      not as this version writes it. Before, it was written only when a state was installed or
      removed.
    - *Update all asks only for the free space it needs*: for seven states about 10.3 GB where it
      asked about 12.7 GB.
    - *Search opens only the states it needs*, chosen by their map boxes, and closes a state not
      used for two minutes. Before, it opened every installed state and never closed one.
    - *A damaged file is told in words a driver can act on* (the owner's wording, 2026-12-23). The
      States screen, the notice on the map and the search screen name the state, what does not
      work (search, or house numbers) and what helps: "Search doesn't work in Delaware. Remove it
      and download it again." A state the app cannot use at all reads "Beamline can't use the
      files of Delaware. Remove it, or download it again." A download sheet that is just short of
      space says what is missing ("This phone is 45 MB short.") where it showed the same size
      twice.

    *Tried on emulators, 2026-12-23:* a state with a damaged search file kept its routes and was
    named on the search screen; one with a damaged map file was removed and downloaded again with
    no harm to the other; the settings file came back after a changed value and after deletion;
    search files were closed after two quiet minutes and the next search took under half a second;
    with a course in its positions the car was 28 to 47 m from every stop when it was ticked off.
    Update all for three states ran to its end with 100 MB more free than the 5.3 GB it asked for:
    no message about space, and 0.6 GB was still free at its tightest moment; with too little
    space it refused before any download, and every state went on working.
    *The new texts on an emulator, 2026-12-24:* each read as worded on its screen; the notice on
    the map and the state's row were whole also at twice the font size; with the search file
    damaged, Remove and a new download of the state (six taps from the map) brought its search
    back; 45 MB short the sheet said "This phone is 45 MB short."
    *Open:*
    - Texts a driver cannot act on: the notice on the map still names folder and file for a state
      the app cannot use at all or whose roads are missing; a state whose files are newer than the
      app is told to download it again, where only an update of Beamline helps; with too little
      free space the sheet names no way out inside the app, and the card of a stopped download
      and the sheet of a chosen file can still show the same size twice.
    - A state with a damaged file: the search screen names it only once something is typed, and
      the "Gas" button then lists places of the other states without a word; a search for a house
      number in a state whose house-number file is damaged gives the street without saying why;
      with search and house numbers both damaged the notice on the map is two sentences with the
      same advice.
    - Opening the search screen reads the opening hours of every row under Recent, which opens
      the search files of those rows' states for two minutes; the search itself keeps to the
      states around the place searched from.
    *Not checked yet:* a real phone (a trip with a stop on a road driven twice, with a real course
    in every direction; a real car park; Update all for more than three states).

65. **A state typed after a town, a chain or a place is understood in every state** (found by
    asking drawn questions of all seven published states; the step without a town is the owner's
    decision of 2026-12-24). Until 0.1.45 the state's letters or name at the end of a text were
    read for Pennsylvania only. Of 100 drawn questions like "pizza akron oh" the right place came
    first for 0 to 3 in the six other states, and "akron ohio" found its town for 0 to 7 in five
    of them.
    *Built in 0.1.46:*
    - *A state named after a town or before a ZIP* ("pizza akron oh", "akron ohio", a whole copied
      address ending in "USA"): a kind or a chain with a town and the state comes first for 96 to
      100 of 100 in the six states, a town with its state for 98 to 99. Near a state line the
      named state's rows are used alone when one lies in the town; otherwise the other installed
      states are asked for the same thing around it (`docs/architecture.md` 3.8, rule S4).
    - *A state named with no town* ("walmart ohio", "cedar point oh"): a well-known place with the
      state's letters comes first for 91 to 99 of 100 (without this step 20 to 47), with the
      state's name for 91 to 99 in five states (9 to 28). With several states installed, a chain
      and a state other than Pennsylvania or New York gives a first row in that state for 1,335
      of 1,343 questions (25). What it costs: a name half typed up to letters that are also a state's
      ("hotel de") comes first for 376 of 569 until the next letter is typed (415 without the
      step); a name that begins with the state's name, typed the other way round with the letters
      ("state police de"), is found less often in Ohio and Delaware. "pizza ohio" and "library
      ohio" still list the places with both words in their name.
    - *A name with a connecting word inside is found by its own name* ("Cornwall-on-Hudson",
      "University at Buffalo", "Mentor-on-the-Lake"): of 357 such towns and places 352 come first
      by their name (81 before; 201 were not found at all), of 1,723 sampled businesses 1,705
      (1,099). "pizza on main" is read both ways: the shop of that name and pizza on Main Street
      nearby.
    - *A misspelled chain keeps its nearest branch* when a town and its state are typed near a
      state line.
    - *In the pack builder:* "route 9" finds a state's own numbered roads in every state (New York:
      46 of 100 before, 100 with a newly built file), and a street outside a town gets its ZIP and
      postal town. A tool asks drawn questions of any state's search file and counts the right
      answers (`packbuilder/search/quality.py`).
    The 524 hand-written Pennsylvania searches stand as before (506 right first, 517 within the
    first five), the phone's engine gives the reference's answer on all 1,206 comparison
    questions in Pennsylvania, Ohio and New York, and a search that ends in a town and a state
    takes as long as the same search without the state.
    *Open:* the weekly build still uses the pack builder as it was, so "route 9" and the ZIPs
    outside a town reach a phone only with packs built by the new one; New Jersey, Maryland,
    Delaware and West Virginia have not been built with it yet. A name with a connecting word
    only half typed is still split. "rt 9d" and "sr 9d" find nothing where "route 9d" does.
    *Not checked yet:* a phone or an emulator.

66. **The night map comes before sunset and stays until after sunrise** (the owner, 2026-12-31: it
    was getting dark outside and the app was still light; a light map in the dark distracts a
    driver, a dark map in daylight can still be read). Until 0.1.46 Automatic (item 4) waited for
    civil dusk, the end of the first part of twilight: at Erie 30 to 38 minutes after sunset with
    the app open, later than street lights usually come on, and in the morning it turned light 25
    to 31 minutes before sunrise.
    *Built in 0.1.47:* the night map shows while the sun is lower than 3 degrees above the
    horizon: at Erie from 18 to 22 minutes before sunset until 23 to 28 minutes after sunrise, the
    whole year. The margin that keeps it from switching back and forth is as before. "Same as
    phone", Day and Night are unchanged. The driving arrow's headlight beam shows with the night
    map, so it comes earlier too.
    *On an emulator* in downtown Erie, with the app's clock moved to 2026-12-31: day at 4:25 PM,
    night by the app's own timer at 4:37 PM (sunset 4:58 PM), still night at 8:10 AM, day at
    8:20 AM (sunrise 7:49 AM). *Not checked yet:* a phone.
    *Open:* a dark storm at midday or a tunnel still shows the day map; only the phone's light
    sensor could tell (item 4, left for another day).

67. **The route goes to a comma device** (the owner, 2026-12-31: the phone stays its own screen, and
    the comma's driving model uses the route that Beamline has worked out, with its stops, without
    any extra step).
    *Built in 0.1.48:* "Send route to comma" in Settings, off by default. While a real trip is
    guided, the phone sends the route, its turns and speed limits, its position and the roads that
    the comma asks for over Bluetooth to the one paired comma. Format:
    [comma-link.md](comma-link.md); rules: architecture.md, section 4. The other side is the branch
    `beamline-bridge` of SpysyWeeb/Spysypilot, which only records and never engages.
    *On this PC:* both sides against each other over a local connection, with made-up routes; route,
    turns, limits and roads arrive unchanged. *Not checked yet:* real Bluetooth, pairing, a drive.

## Later (not the next round)

- **Linking Beamline to the real vehicle through the comma 3X** (owner, 2026-11-16). The driving
  arrow's headlight beam and brake lenses are guesses today: the beam shows with the night map, and
  the lenses light when the position stops moving. With the car's own signals they would show what
  the car is doing: brake lights when the brake is pressed, the beam when the headlights are on.
  The same link could give more: the car's own speed and standstill in place of GPS guesses (a
  steadier arrow, guidance through tunnels), turn signals, reverse gear. To find out when the 3X
  work starts: which of these signals openpilot exposes for the owner's car, and how the phone or
  the 3X build of the app would read them. Keep the arrow's inputs (beam on, brakes on, speed) as
  plain values in the map scene, as they are now, so that a vehicle source can feed them later
  without a redesign.
