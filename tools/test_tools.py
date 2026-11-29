"""Unit tests for tools/battery.py and tools/perf.py (run: ./run test)."""
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import battery  # noqa: E402
import perf  # noqa: E402

FIXTURE = (HERE / "testdata/batterystats-emulator.txt").read_text()


class BatteryTest(unittest.TestCase):
    def test_parse_duration(self):
        self.assertAlmostEqual(688.817, battery.parse_duration("11m 28s 817ms"))
        self.assertAlmostEqual(93784.005, battery.parse_duration("1d 2h 3m 4s 5ms"))
        self.assertEqual(0, battery.parse_duration("nonsense"))

    def test_parse_emulator_dump(self):
        p = battery.parse_dump(FIXTURE, {"com.wristvolume": "u0a82", "com.thermotile": "u0a99"})
        self.assertAlmostEqual(688.817, p["on_battery_s"])
        self.assertEqual(10.0, p["capacity_mah"])
        self.assertEqual(0.0, p["discharge_mah"])
        a = p["apps"]["com.wristvolume"]
        self.assertAlmostEqual(0.000086, a["mah"])
        self.assertTrue(a["breakdown"].startswith("cpu="))
        self.assertEqual("u=223ms s=120ms", a["cpu"])
        self.assertEqual(["Mobile network: 6.08KB received, 1.97KB sent (packets 12 received, 15 sent)"], a["network"])
        self.assertEqual(3, a["proc_starts"])
        self.assertEqual(0.0, p["apps"]["com.thermotile"]["mah"])  # not in the dump

    def test_wakelock_line(self):
        w = battery._wakelock("Wake lock *alarm*: 1s 500ms partial (3 times) max=900 actual=1500 realtime")
        self.assertEqual({"name": "*alarm*", "seconds": 1.5, "times": 3}, w)
        self.assertEqual(0, battery._wakelock("Wake lock time_detector realtime")["times"])

    def test_pct_per_day(self):
        # 3 mAh in 12 h of a 300 mAh battery = 1 % in 12 h = 2 %/day.
        self.assertAlmostEqual(2.0, battery.pct_per_day(3.0, 300.0, 12 * 3600))
        self.assertIsNone(battery.pct_per_day(1.0, None, 100))
        self.assertIsNone(battery.pct_per_day(1.0, 300.0, 0))

    def test_report_flags_over_limit(self):
        p = {"on_battery_s": 86400.0, "capacity_mah": 300.0, "discharge_mah": 100.0, "computed_drain_mah": 90.0,
             "apps": {"com.wristvolume": {"uid": "u0a82", "mah": 6.0, "breakdown": "", "network": [], "cpu": "",
                                          "wakelocks": [], "proc_starts": None}}}
        r = battery.report(p)
        self.assertIn("2.000 % of capacity per day", r)
        self.assertIn("OVER", r)


class PerfTest(unittest.TestCase):
    DAYS = ("#day\tmetric\tcount\tfail\tsum_ms\tmax_ms\tbuckets\n"
            "2026-11-25\tha.set.lan.warm\t10\t1\t900\t300\t0,8,1,1,0,0,0,0\n"
            "2026-11-25\ttile.tap\t4\t0\t8\t3\t4,0,0,0,0,0,0,0\n"
            "2026-11-25\ttile.redraw\t2\t0\t200\t150\t0,1,1,0,0,0,0,0\n"
            "2026-11-25\tbad\tline\n")

    def test_parse_days(self):
        d = perf.parse_days(self.DAYS)
        self.assertEqual({"ha.set.lan.warm", "tile.tap", "tile.redraw"}, set(d["2026-11-25"]))
        self.assertEqual(10, d["2026-11-25"]["ha.set.lan.warm"]["count"])

    def test_quantile(self):
        self.assertEqual(100, perf.quantile_ms([0, 8, 1, 1, 0, 0, 0, 0], 0.5, 300))
        self.assertEqual(250, perf.quantile_ms([0, 8, 1, 1, 0, 0, 0, 0], 0.9, 300))
        self.assertEqual(7000, perf.quantile_ms([0, 0, 0, 0, 0, 0, 0, 2], 0.5, 7000))
        self.assertIsNone(perf.quantile_ms([0] * 8, 0.5, 0))

    def test_summary_totals(self):
        s = perf.summarise("com.wristvolume", perf.parse_days(self.DAYS))
        self.assertIn("2026-11-25: 10 HA calls (1 failed), 6 tile requests (4 taps)", s)
        self.assertIn("(no perf log)", perf.summarise("com.thermotile", {}))


if __name__ == "__main__":
    unittest.main()
