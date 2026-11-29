#!/usr/bin/env python3
"""Battery cost of the Wear tiles (com.wristvolume, com.thermotile) from Android batterystats.

    battery.py reset  --serial W            reset batterystats, note level and time (start of a window)
    battery.py report --serial W [--save D] per-app mAh, wakelocks, network, CPU, as % of capacity per day
    battery.py report --file DUMP [--uid com.wristvolume=u0a82 ...]   the same from a saved dump

Read-only apart from `reset`. Run through `./run battery ...` (venv). Plan: docs/latency.md
"Battery and perf"; rule (docs/plan.md): more than ~1 % of capacity a day -> back off refresh periods.
"""
import argparse
import json
import re
import subprocess
import sys
import time
from pathlib import Path

PACKAGES = ["com.wristvolume", "com.thermotile"]
STATE = Path.home() / ".local/share/volume-complication/battery"
LIMIT_PCT_PER_DAY = 1.0

_UNITS = {"d": 86400.0, "h": 3600.0, "m": 60.0, "s": 1.0, "ms": 0.001}


def parse_duration(text):
    """'1d 2h 11m 28s 817ms' -> seconds (float). Unknown text -> 0."""
    return sum(float(n) * _UNITS[u] for n, u in re.findall(r"(\d+)(ms|d|h|m|s)\b", text))


def parse_dump(text, uids):
    """Parse a `dumpsys batterystats` dump. uids: {package: 'u0a82'}. Returns a dict (see report())."""
    out = {"apps": {}}
    m = re.search(r"Time on battery: (.+?) \(", text)
    out["on_battery_s"] = parse_duration(m.group(1)) if m else 0.0
    m = re.search(r"Capacity: ([\d.]+), Computed drain: ([\d.]+), actual drain: ([\d.\-]+)", text)
    out["capacity_mah"] = float(m.group(1)) if m else None
    out["computed_drain_mah"] = float(m.group(2)) if m else None
    m = re.search(r"^\s*Discharge: ([\d.]+) mAh", text, re.M)
    out["discharge_mah"] = float(m.group(1)) if m else None
    lines = text.splitlines()
    for pkg, uid in uids.items():
        app = {"uid": uid, "mah": 0.0, "breakdown": "", "network": [], "cpu": "", "wakelocks": [], "proc_starts": None}
        m = re.search(r"^\s*UID %s: ([\d.]+)(.*)$" % re.escape(uid), text, re.M)
        if m:
            app["mah"] = float(m.group(1))
            i = text[: m.start()].count("\n") + 1  # line after the UID line
            if i < len(lines):
                app["breakdown"] = lines[i].strip()
        section = _uid_section(lines, uid)
        for line in section:
            s = line.strip()
            if re.match(r"(Mobile|Wi-?Fi) network:", s, re.I):
                app["network"].append(s)
            elif s.startswith("Total cpu time:"):
                app["cpu"] = s.split(":", 1)[1].strip()
            elif s.startswith("Wake lock"):
                app["wakelocks"].append(_wakelock(s))
            elif re.match(r"\d+ starts", s):
                app["proc_starts"] = int(s.split()[0])
        out["apps"][pkg] = app
    return out


def _uid_section(lines, uid):
    """Lines of the per-uid block that starts '  u0a82:' (2-space indent) up to the next block."""
    head = "  %s:" % uid
    for i, line in enumerate(lines):
        if line.rstrip() == head:
            j = i + 1
            while j < len(lines) and (lines[j].startswith("   ") or not lines[j].strip()):
                j += 1
            return lines[i + 1 : j]
    return []


def _wakelock(s):
    """'Wake lock *alarm*: 1s 2ms partial (3 times) ...' -> {name, seconds, times}."""
    m = re.match(r"Wake lock (.+?): (.*?) partial \((\d+) times\)", s)
    if not m:
        return {"name": s[len("Wake lock "):], "seconds": 0.0, "times": 0}
    return {"name": m.group(1), "seconds": parse_duration(m.group(2)), "times": int(m.group(3))}


def pct_per_day(mah, capacity_mah, window_s):
    """mAh used in window_s, as % of capacity per 24 h; None if it can't be worked out."""
    if not capacity_mah or window_s <= 0:
        return None
    return mah / capacity_mah * 100.0 * 86400.0 / window_s


def report(parsed, level_note=None):
    """Plain-text report of parse_dump()'s result."""
    w = parsed["on_battery_s"]
    cap = parsed["capacity_mah"]
    r = ["On battery %.1f h, capacity %s mAh, discharge %s mAh (computed %s)."
         % (w / 3600, cap, parsed["discharge_mah"], parsed["computed_drain_mah"])]
    if level_note:
        r.append(level_note)
    for pkg, a in parsed["apps"].items():
        p = pct_per_day(a["mah"], cap, w)
        verdict = "" if p is None else ("  OVER %.0f %%/day: back off the refresh periods" % LIMIT_PCT_PER_DAY
                                        if p > LIMIT_PCT_PER_DAY else "  (under %.0f %%/day)" % LIMIT_PCT_PER_DAY)
        r.append("%s (%s): %.4f mAh = %s %% of capacity per day%s"
                 % (pkg, a["uid"], a["mah"], "?" if p is None else "%.3f" % p, verdict))
        if a["breakdown"]:
            r.append("  power: " + a["breakdown"])
        if a["cpu"]:
            r.append("  cpu: " + a["cpu"])
        for n in a["network"]:
            r.append("  " + n)
        wl = sorted(a["wakelocks"], key=lambda x: -x["seconds"])
        r.append("  wakelocks: %d, %.1f s held in total, %d acquires" %
                 (len(wl), sum(x["seconds"] for x in wl), sum(x["times"] for x in wl)))
        for x in wl[:5]:
            r.append("    %s: %.1f s, %d times" % (x["name"], x["seconds"], x["times"]))
        if a["proc_starts"] is not None:
            r.append("  process starts: %d" % a["proc_starts"])
    return "\n".join(r)


def adb(serial, *args):
    return subprocess.run(["adb", "-s", serial, *args], check=True, capture_output=True, text=True).stdout


def uid_of(serial, pkg):
    m = re.search(r"(?:userId|appId)=(\d+)", adb(serial, "shell", "dumpsys", "package", pkg))
    if not m:
        return None
    n = int(m.group(1))
    return "u0a%d" % (n - 10000) if n >= 10000 else str(n)


def battery_level(serial):
    m = re.search(r"level: (\d+)", adb(serial, "shell", "dumpsys", "battery"))
    return int(m.group(1)) if m else None


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["reset", "report"])
    ap.add_argument("--serial", help="the watch's adb serial (connect-watch)")
    ap.add_argument("--file", help="report from a saved dumpsys batterystats dump instead of adb")
    ap.add_argument("--uid", action="append", default=[], help="package=u0aNN, with --file")
    ap.add_argument("--save", help="directory to save the raw dump and the report in")
    a = ap.parse_args(argv)
    STATE.mkdir(parents=True, exist_ok=True)
    if a.cmd == "reset":
        if not a.serial:
            ap.error("reset needs --serial")
        adb(a.serial, "shell", "dumpsys", "batterystats", "--reset")
        note = {"reset_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "level": battery_level(a.serial), "serial": a.serial}
        (STATE / "last_reset.json").write_text(json.dumps(note) + "\n")
        print("batterystats reset at %(reset_at)s, battery %(level)s %%" % note)
        return 0
    if a.file:
        text = Path(a.file).read_text()
        uids = dict(u.split("=", 1) for u in a.uid)
        note = None
    else:
        if not a.serial:
            ap.error("report needs --serial or --file")
        text = adb(a.serial, "shell", "dumpsys", "batterystats")
        uids = {p: u for p in PACKAGES if (u := uid_of(a.serial, p))}
        note = None
        last = STATE / "last_reset.json"
        if last.exists():
            r = json.loads(last.read_text())
            note = "Reset %s at %s %% battery; now %s %%." % (r["reset_at"], r["level"], battery_level(a.serial))
    rep = report(parse_dump(text, uids), note)
    print(rep)
    if a.save:
        d = Path(a.save)
        d.mkdir(parents=True, exist_ok=True)
        stamp = time.strftime("%Y%m%d-%H%M")
        (d / ("batterystats-%s.txt" % stamp)).write_text(text)
        (d / ("battery-report-%s.txt" % stamp)).write_text(rep + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
