# :core:installed

Plain Kotlin/JVM. Owner in the feature round: track P. `InstalledLibrary` implements `:core:api`'s
`InstalledData` (`docs/architecture.md` 2.2; downloads hand-off: `docs/architecture-downloads.md`
6.6). The contract file `InstalledLibrary.kt` only delegates; the work is in `InstalledCore.kt`.

**One flow for all four parts** of a format-3 pack (`docs/pack-format.md`):

1. inspect: the manifest only; `neededBytes` = parts + 64 KiB + (the roads of the states that stay
   + the routing part: the merge's peak) + 4 MiB + `free_space_margin_mb`; free space is never a problem.
2. stage into `packs/.staging-<id>-<n>`, one per pack of the change: an archive is copied and
   hashed in one pass; download folders (`startInstallFromFolder` for one,
   `startInstallFromFolders` for several in one change) are moved (rename) and hashed there, each
   into its own staging, after `.moved-from` (the download folder's path) is written into it;
   `addresses` skipped when asked (left in the download folder). Several folders are checked
   first: no state or pack twice, and one space check (the roads of the states that stay, every
   routing part, then 4 MiB and `free_space_margin_mb` once).
3. per staging: a preliminary `install-record.json` (`routing_merged` false), the cheap checks, the
   routing index against the routing part (size, SHA-256, and its `state` must be the manifest's).
   A pack with another `pack_id` for an installed state is refused (one routing state per state).
   No install starts, and none merges, while a change of the routing set is still pending.
4. one `RoutingPackManager.install` of every routing part of the change (`:routing:packs`,
   `verifyTarHash = false`) into `routing/` (`routing.tar`, `valhalla.json` without `tile_url`):
   the routing commit. The roads of a state whose folder the scan refuses leave the set in it when
   they are of another road build (`giveUp`). A failure or a cancel before this call moves every
   moved part back to its download folder and deletes the stagings (`undo`, the same as after a
   kill). A failure from this call on asks the routing manager whether the commit happened: the call
   returned, or its commit is on disk (`recover` applies it). If not, every staging is undone the
   same way (a refusal in its own words), so nothing changes, also when a pack's routing tiles are
   in the set already; if a commit on disk cannot be applied now, every staging is kept for it.
5. per staging: the staged `routing.tar` and `.moved-from` deleted, the final record
   (`routing_merged` true), the folder renamed into place (an older copy aside, then deleted); then
   **one new generation** for the whole change. A failure once the commit happened is settled from
   the disk as after a crash (below): the change is `Done` when every staging was committed (one
   that cannot be finished now is kept and listed), and the view is published whenever the commit
   happened (if that fails, the next scan publishes it as a new generation; the change stays `Done`).

Removal: refused while held → renamed aside → routing uninstalled (the removed state's, and any
other state no folder owns, in one rewrite) → generation → folder deleted. On a full phone the routing
uninstall (it rewrites the remaining set beside the old one) is tried again once the folder is
deleted, with a second generation when it worked; if it still does not fit, `remove` says so in
plain words and a later scan finishes it. `remove` and `removeOptionalParts` return their failure
in plain words; they never throw at the caller. `InstallStatus.Failed` is always the installer's
own sentence: routing refusals are worded by `PackException.kind`, an unexpected exception gives a
fixed sentence with its class name only. `holdChanges` returns null while a change (or a repair)
runs; a hold changes `changesHeldBy` but not the generation. Optional parts: `startAddOptionalParts`
moves the house numbers into the installed pack and replaces the record; `removeOptionalParts`
replaces the record, publishes, then deletes the file.

**While changes are held** (a trip): `refresh` changes no file and publishes no new generation
(only a process's first scan is published); what it found (a repair, a changed view) runs with a
rescan as soon as the last hold is released.

**Damage.** A damaged search or address file switches off only that part of its state, and `issues`
says so; any other damage refuses the folder (`issues`, not `packs`), whose roads stay in the set as
long as it holds its `routing.json` and until packs of another road build are installed. A pack to
install must pass whole.

**After a crash** (`cleanUp`, on every `refresh`, on the first scan the library starts by itself
when it is made (`refresh` waits for that first scan), and before every change): first the routing
set's own repair (a written commit is applied, any other change dropped); while a change of the
routing set is still pending after it, no staging folder is touched and `issues` says so. Then each
staging folder, of one pack or of the several of one change: one whose routing commit happened
(its `routing.json` equals the routing set's manifest of that state) is rolled forward (if that
fails, the folder is kept, owns its routing state, is listed in `InstalledSet.issues` and is tried
again next time); any other is undone: when its `.moved-from` names a download folder that still
holds the same `manifest.json`, the moved parts go back into it (the download is not lost), then
the staging is deleted. (After a kill the commit may be applied and gone already, so only the
`routing.json` can tell; a running install asks the routing manager instead, step 4, because a
staging whose routing tiles were in the set already looks committed without a commit.) `.old-*` is
restored when nothing replaced it; `.removing-*` is deleted; routing states no folder owns (no pack
folder and no kept staging holds their `routing.json`), and any whose `routing/packs/<state>.json`
cannot be read, are uninstalled in one rewrite. Last, the route engine's settings file
(`routing/valhalla.json`) is compared with what this version of the app writes: when it differs, as
after an app update, or is gone while a state is installed, it is written anew (beside, then
renamed) and a new generation is published, so the engine is opened anew; not while a change of the
routing set is pending. If the write is refused, what is there stays and `issues` says so (folder
`routing`). Nothing in `cleanUp` throws: what it cannot repair now is listed in `issues`
(folder, or `routing/<state>`) and a damaged routing folder never stops a scan.

Tests: `sh tools/round/gradle.sh p :core:installed:test --rerun` (88 tests, about 2.5 minutes).
`InstalledLibraryTest` (32, eight of them for the review findings of report 12 section 9),
`InstalledFolderTest` (5), `InstalledDamageTest` (14: damaged files of an installed state, which
roads stay and which leave), `InstalledSpaceTest` (2: the shared space cases, a small disk) and
`InstalledSeveralTest` (29: several download folders in one change,
the space check, kills before, during and after the moves and the routing commit, faults of the
storage before and after the commit, a refused merge, a pending routing change, the way back of
moved parts) run on small synthetic packs
(`MiniStates.kt`); `RealArchivesInstallTest` (3: archives, update, removal, the folder install,
house numbers) and `RealArchivesRulesTest` (3: hold, busy, space with the merge peak, the round-2
version-2 archive, crash recovery at the four points, fingerprint mismatch) install the real PA and
OH archives of `data/r3-packs` (download folders made of hard links, so the originals are never
changed) and are skipped without them. A test makes one library at a time on its folders and ends
it (cancel and join its scope) before the next and before JUnit deletes the temporary folder: two
libraries on the same folders would take each other's staging folders for crash leftovers, and on
Windows a file still open makes the folder undeletable. No log calls (rule PV2).

Integration (I): `InstalledLibrary(File(filesDir, "packs"), File(filesDir, "routing"),
ComposeRules.readers().copy(addrKeyFingerprint = <S's port>), rules, appScope, Dispatchers.IO)`,
one instance for the app; packs and routing on the same volume as the download folders (moves).
