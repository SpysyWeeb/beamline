"""Play-test helper: one tester drives one emulator like a person (Beamline play tests, since 2026-11-26).

    python tools/round/play.py <key> <command> [args]

<key> is the emulator lane (a, d, g or i). Every command goes through tools/round/adb.sh <key>, which
pins that emulator's serial: never another device. Commands:

  shot [label]            screenshot + the on-screen elements; prints the PNG path (open it with Read)
  ui                      the on-screen elements only (text, description, bounds centre, clickable)
  tap X Y                 tap at screen pixels (the screenshot's pixels, 1080 x 2400 portrait)
  tap-text TEXT [N]       tap the Nth (default 1st) element whose text or description contains TEXT
  long X Y [MS]           long press (default 900 ms)
  swipe X1 Y1 X2 Y2 [MS]  swipe / drag (default 300 ms); a slow drag: MS 800+
  type TEXT               type text into the focused field
  key back|home|enter|recent|del
  geo LAT LON             move the emulator's GPS position
  rotate portrait|landscape
  slow on|off             animations ten times slower (on) or normal (off), to watch transitions
  font SCALE              system font scale (1.0 normal, 1.3 large); set it back to 1.0 after
  launch                  open Beamline (or bring it to the front)
  stop                    force-stop Beamline (as if Android killed it); `launch` opens it again
  link URI                open a link as another app's "Get directions" button would (geo:..., https://...)
  wait SECONDS
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
PKG = "io.github.spysyweeb.beamline"
OUT = os.path.join(REPO, "data", "play-out")   # screenshots, git-ignored


def adb(key, *args, binary=False, check=True):
    cmd = ["sh", "tools/round/adb.sh", key, *args]
    r = subprocess.run(cmd, cwd=REPO, capture_output=True, timeout=120)
    if check and r.returncode != 0:
        sys.stderr.write(r.stderr.decode("utf-8", "replace"))
    return r.stdout if binary else r.stdout.decode("utf-8", "replace")


def elements(key):
    adb(key, "shell", "uiautomator", "dump", "/sdcard/ui.xml", check=False)
    xml = adb(key, "shell", "cat", "/sdcard/ui.xml")
    xml = xml[xml.find("<?xml"):] if "<?xml" in xml else xml
    out = []
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return out
    for n in root.iter("node"):
        text = (n.get("text") or "").strip()
        desc = (n.get("content-desc") or "").strip()
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
        if not m or not (text or desc or n.get("clickable") == "true"):
            continue
        x1, y1, x2, y2 = map(int, m.groups())
        if x2 <= x1 or y2 <= y1:
            continue
        out.append({"text": text, "desc": desc, "x": (x1 + x2) // 2, "y": (y1 + y2) // 2,
                    "w": x2 - x1, "h": y2 - y1, "click": n.get("clickable") == "true",
                    "checked": n.get("checked") == "true", "enabled": n.get("enabled") != "false"})
    return out


def print_elements(els):
    for i, e in enumerate(els):
        label = e["text"] or e["desc"] or "(unlabelled)"
        if e["text"] and e["desc"] and e["desc"] != e["text"]:
            label = f"{e['text']}  [desc: {e['desc']}]"
        flags = ("tap " if e["click"] else "") + ("checked " if e["checked"] else "") + ("" if e["enabled"] else "disabled ")
        print(f"{i:3} ({e['x']},{e['y']}) {e['w']}x{e['h']} {flags}{label[:110]}")


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        sys.exit(2)
    key, cmd, args = sys.argv[1], sys.argv[2], sys.argv[3:]
    if key not in ("a", "d", "g", "i"):
        sys.exit("lane must be a, d, g or i")
    os.makedirs(os.path.join(OUT, key), exist_ok=True)
    if cmd == "shot":
        label = re.sub(r"[^A-Za-z0-9_-]+", "-", args[0] if args else "shot")[:40]
        n = len(os.listdir(os.path.join(OUT, key)))
        path = os.path.join(OUT, key, f"{n:03d}-{label}.png")
        png = adb(key, "exec-out", "screencap", "-p", binary=True)
        with open(path, "wb") as f:
            f.write(png)
        print("screenshot:", path)
        print_elements(elements(key))
    elif cmd == "ui":
        print_elements(elements(key))
    elif cmd == "tap":
        adb(key, "shell", "input", "tap", args[0], args[1])
    elif cmd == "tap-text":
        want = args[0].lower()
        nth = int(args[1]) if len(args) > 1 else 1
        els = elements(key)
        # exact (whole text or description) matches first, then the ones that contain it
        exact = [e for e in els if want == e["text"].lower() or want == e["desc"].lower()]
        hits = exact + [e for e in els if e not in exact and (want in e["text"].lower() or want in e["desc"].lower())]
        if len(hits) < nth:
            sys.exit(f"no element with '{args[0]}' (found {len(hits)})")
        e = hits[nth - 1]
        adb(key, "shell", "input", "tap", str(e["x"]), str(e["y"]))
        print(f"tapped ({e['x']},{e['y']}) {e['text'] or e['desc']}")
    elif cmd == "long":
        ms = args[2] if len(args) > 2 else "900"
        adb(key, "shell", "input", "swipe", args[0], args[1], args[0], args[1], ms)
    elif cmd == "swipe":
        ms = args[4] if len(args) > 4 else "300"
        adb(key, "shell", "input", "swipe", *args[:4], ms)
    elif cmd == "type":
        adb(key, "shell", "input", "text", args[0].replace(" ", "%s").replace("'", "\\'"))
    elif cmd == "key":
        codes = {"back": "4", "home": "3", "enter": "66", "recent": "187", "del": "67"}
        adb(key, "shell", "input", "keyevent", codes[args[0]])
    elif cmd == "geo":
        lat, lon = args[0], args[1]
        adb(key, "emu", "geo", "fix", lon, lat)
    elif cmd == "rotate":
        adb(key, "shell", "settings", "put", "system", "accelerometer_rotation", "0")
        adb(key, "shell", "settings", "put", "system", "user_rotation", "1" if args[0] == "landscape" else "0")
    elif cmd == "slow":
        adb(key, "shell", "settings", "put", "global", "animator_duration_scale", "10" if args[0] == "on" else "1")
    elif cmd == "font":
        adb(key, "shell", "settings", "put", "system", "font_scale", args[0])
    elif cmd == "launch":
        adb(key, "shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
    elif cmd == "stop":
        adb(key, "shell", "am", "force-stop", PKG)
    elif cmd == "link":
        # as another app's "Get directions" button: a VIEW intent with this URI (a chooser may show)
        uri = args[0].replace("'", "")
        print(adb(key, "shell", f"am start -W -a android.intent.action.VIEW -d '{uri}'"))
    elif cmd == "wait":
        time.sleep(float(args[0]))
    else:
        sys.exit(f"unknown command {cmd}")


if __name__ == "__main__":
    main()
