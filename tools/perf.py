#!/usr/bin/env python3
"""Pull and summarise the tiles' on-watch perf logs (PerfLog.kt in com.wristvolume and com.thermotile).

    perf.py pull --serial W [--out DIR]   adb pull both apps' perf/ dirs, then summarise
    perf.py summary DIR                   summarise already-pulled files (DIR/<package>/days.tsv)

Each app writes /sdcard/Android/data/<package>/files/perf/days.tsv (daily counters per metric:
count, fail, sum_ms, max_ms, ms buckets) and events.tsv (the last 500 events). Metrics:
ha.<op>.<lan|nabu>.<warm|cold> per HA attempt; tile.tap (tap -> answer), tile.redraw, tile.enter,
tile.send, tile.send.dropped. Run through `./run perf ...` (venv). See docs/latency.md.
"""
import argparse
import subprocess
import sys
import time
from pathlib import Path

PACKAGES = ["com.wristvolume", "com.thermotile"]
BUCKETS_MS = [50, 100, 250, 500, 1000, 2000, 5000]  # must match PerfBook.BUCKETS_MS
OUT = Path.home() / ".local/share/volume-complication/perf"


def parse_days(text):
    """days.tsv -> {day: {metric: {count, fail, sum_ms, max_ms, buckets}}}; bad lines are skipped."""
    days = {}
    for line in text.splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        f = line.split("\t")
        if len(f) != 7:
            continue
        try:
            b = [int(x) for x in f[6].split(",")]
            s = {"count": int(f[2]), "fail": int(f[3]), "sum_ms": int(f[4]), "max_ms": int(f[5]), "buckets": b}
        except ValueError:
            continue
        if len(b) != len(BUCKETS_MS) + 1:
            continue
        days.setdefault(f[0], {})[f[1]] = s
    return days


def quantile_ms(buckets, q, max_ms):
    """Upper bound of the bucket holding quantile q (0..1); the top bucket reports max_ms."""
    n = sum(buckets)
    if n == 0:
        return None
    need = q * n
    seen = 0
    for i, c in enumerate(buckets):
        seen += c
        if seen >= need and c:
            return BUCKETS_MS[i] if i < len(BUCKETS_MS) else max_ms
    return max_ms


def summarise(pkg, days):
    """Plain-text table: per day, totals (HA calls, tile requests, failures) then each metric."""
    r = ["== %s" % pkg]
    if not days:
        return "\n".join(r + ["  (no perf log)"])
    for day in sorted(days):
        m = days[day]
        ha = sum(s["count"] for k, s in m.items() if k.startswith("ha."))
        ha_fail = sum(s["fail"] for k, s in m.items() if k.startswith("ha."))
        tiles = sum(m.get(k, {}).get("count", 0) for k in ("tile.tap", "tile.redraw"))
        r.append("%s: %d HA calls (%d failed), %d tile requests (%d taps), %d tile shows"
                 % (day, ha, ha_fail, tiles, m.get("tile.tap", {}).get("count", 0), m.get("tile.enter", {}).get("count", 0)))
        r.append("  %-24s %6s %5s %7s %7s %7s %7s" % ("metric", "count", "fail", "mean", "p50<=", "p90<=", "max"))
        for k in sorted(m):
            s = m[k]
            mean = s["sum_ms"] / s["count"] if s["count"] else 0
            p50 = quantile_ms(s["buckets"], 0.5, s["max_ms"])
            p90 = quantile_ms(s["buckets"], 0.9, s["max_ms"])
            r.append("  %-24s %6d %5d %7.0f %7s %7s %7d" % (k, s["count"], s["fail"], mean, p50, p90, s["max_ms"]))
    return "\n".join(r)


def summary_dir(d):
    out = []
    for pkg in PACKAGES:
        f = Path(d) / pkg / "days.tsv"
        out.append(summarise(pkg, parse_days(f.read_text()) if f.exists() else {}))
    return "\n\n".join(out)


def pull(serial, out):
    out.mkdir(parents=True, exist_ok=True)
    for pkg in PACKAGES:
        dest = out / pkg
        dest.mkdir(exist_ok=True)
        for name in ("days.tsv", "events.tsv"):
            src = "/sdcard/Android/data/%s/files/perf/%s" % (pkg, name)
            p = subprocess.run(["adb", "-s", serial, "pull", src, str(dest / name)], capture_output=True, text=True)
            if p.returncode != 0:
                print("%s: %s not pulled (%s)" % (pkg, name, (p.stderr or p.stdout).strip()), file=sys.stderr)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("pull")
    p.add_argument("--serial", required=True)
    p.add_argument("--out", help="default ~/.local/share/volume-complication/perf/<time>")
    s = sub.add_parser("summary")
    s.add_argument("dir")
    a = ap.parse_args(argv)
    if a.cmd == "pull":
        out = Path(a.out) if a.out else OUT / time.strftime("%Y%m%d-%H%M")
        pull(a.serial, out)
        print("pulled to %s\n" % out)
        print(summary_dir(out))
    else:
        print(summary_dir(a.dir))
    return 0


if __name__ == "__main__":
    sys.exit(main())
