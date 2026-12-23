# Setting up a PC to work on Beamline

How to go from a fresh PC to building, testing and releasing Beamline. Written for the move to a new
machine in 2026-11; every step is something the old machine had. `android/README.md` has the build
details; this file is the order to do things in. The steps are written for Windows; "On Linux" notes say
where a Linux PC differs.

## 1. Tools

- **Git for Windows** (Git Bash: the round scripts are `sh`), **Python 3.12**, **GitHub CLI** (`gh auth
  login` as the repository's owner: releases and issues need it).
- **A JDK 17 or newer** to start Gradle. Gradle itself runs on the JDK in
  `android/gradle/gradle-daemon-jvm.properties` (Java 25), downloading it if needed.
- **Android SDK:** from the repo root, `python tools/fetch_android_sdk.py --accept-licenses` (read Google's
  SDK terms first; that flag means you accept them). It installs the pinned platforms, build-tools, the
  emulator and the `android-36` x86_64 system image, by default in `%LOCALAPPDATA%/Android/Sdk`.
- **On Linux:** any `sh`, Python 3.12 or newer, `git` and `gh`; the SDK goes to `~/Android/Sdk`; the
  emulator needs `/dev/kvm`. A PC with no `java` on PATH and no `JAVA_HOME` names a JDK in
  `android/local.properties` instead (`beamline.jdk`, section 3). The round scripts pick the Windows or
  the Linux commands themselves.
- Optional, for building state packs on the PC (`packbuilder/`): the `tools/fetch_*.py` scripts fetch the
  map, routing and SQLite tools; packs are normally built on GitHub by the `beamline-packs` repository.

## 2. The repository

```
git clone https://github.com/SpysyWeeb/beamline.git
cd beamline
git config user.name SpysyWeeb
git config user.email SpysyWeeb@users.noreply.github.com
```

The map style is in git. The whole-US overview map the app ships with is not
(`android/app/assets-local/`): take it from the newest published APK, then check both copies:

```
gh release download --repo SpysyWeeb/beamline --pattern "beamline-*-arm64.apk" -D data/apk-latest
mkdir -p android/app/assets-local/basemap
unzip -j data/apk-latest/beamline-*-arm64.apk "assets/basemap/*" -d android/app/assets-local/basemap
python android/scripts/sync_assets.py check       # "in sync"
```

Without it every build of the app stops with "No overview map".

`.gitattributes` stores LF; Windows checkouts may show "CRLF will be replaced by LF" warnings, which are
harmless.

## 3. `android/local.properties` (git-ignored, never committed)

```
sdk.dir=C\:/Users/<you>/AppData/Local/Android/Sdk
beamline.catalogUrl=https://github.com/SpysyWeeb/beamline-packs/releases/download/catalog/catalog.json
beamline.searchDb=C\:/<repo>/data/search/pa-search.sqlite
beamline.addressesDb=C\:/<repo>/data/addresses/pa-addresses-slim.sqlite
```

Escape the drive colon (`C\:`) in every path (lint's PropertyEscape check). The catalog line lets debug
builds download state packs from the public catalog (without it, debug builds have downloads off; the
development server of `android/README.md` "Run" is the other choice).

On Linux the paths are plain (`sdk.dir=/home/<you>/Android/Sdk`), and a PC without `java` on PATH adds
`beamline.jdk=<a JDK 17+ folder>` (for example one Gradle downloaded into `~/.gradle/jdks/`):
`tools/round/env.sh` starts Gradle and `avdmanager` with it.

Releases also need the owner's signing key: `beamline.releaseKeystore`, `beamline.releaseKeyAlias` and
`beamline.releaseKeyPassword`. The key file and its password are private: the owner brings them; they are
never in the repository, a commit, a log or a chat.

## 4. Test data (`data/`, git-ignored)

The search and address tests read Pennsylvania's search and address databases; without them those tests
skip. Take them from the latest published Pennsylvania pack:

```
gh release list --repo SpysyWeeb/beamline-packs            # newest "Pennsylvania <date>" tag, e.g. us-pa-202611250200
gh release download <tag> --repo SpysyWeeb/beamline-packs --pattern "search.sqlite.gz" --pattern "addresses.sqlite.gz" -D data/pack-latest
mkdir -p data/search data/addresses data/r3-packs
gzip -dc data/pack-latest/search.sqlite.gz > data/search/pa-search.sqlite
cp data/search/pa-search.sqlite data/r3-packs/pa-search.sqlite
gzip -dc data/pack-latest/addresses.sqlite.gz > data/addresses/pa-addresses-slim.sqlite
```

`tools/round/env.sh` finds them there. The routing-pack tests need a work folder of about 1.8 GB
(`-Pbeamline.routingPacksWork=...`, see `android/README.md` "Build").

## 5. First build and tests

```
BL_SLOT_WAIT=3600 sh tools/round/gradle.sh i :app:assembleDebug
BL_SLOT_WAIT=3600 sh tools/round/gradle.sh i --continue test
python tools/check_contracts.py                   # "all the same" and "all unchanged"
python android/scripts/check_private_logs.py scan # 0 breaches
python android/scripts/check_network_rule.py scan # 0 findings
python tools/ci/run_python_tests.py               # the Python tests; the last line gives the counts
```

## 6. Emulators

`sh tools/round/emulator.sh <key> start` creates `beamline_<key>` from the android-36 image on first use
(keys and ports in `tools/round/env.sh`). It keeps running while the emulator is up, so start it in the
background, then:

```
sh tools/round/adb.sh a shell getprop sys.boot_completed                  # 1 when booted
sh tools/round/adb.sh a install -r data/gradle/i/build/app/outputs/apk/debug/app-debug.apk
python tools/round/play.py a launch
python tools/round/play.py a geo 42.1292 -80.0851                         # Erie, Pennsylvania
```

On each emulator play testers use (`a`, `g`, `i`), open the app once, choose "Offline only", and download
Pennsylvania from the "Choose your state" screen (about 1.5 GB per emulator). Emulator `m` is the owner's
viewing setup: do not use it for tests.

## 7. Before the first change

Read `CLAUDE.md` (how work is done), `ROADMAP.md` and the open issues (what is next), and the
`docs/next-round.md` item of whatever you work on.
