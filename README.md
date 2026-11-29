# Wrist Volume

A Wear OS complication and volume screen for Alex's Pixel Watch that sets the volume of the
"sound bar" (WiiM Amp Ultra, HA entity `media_player.soundbar`). Design: `docs/plan.md`; rules and
tickets: `CLAUDE.md`, `pb list --status open -P`. Built so far: Gradle project, HA client, volume logic
(VOL-dw1if3), the volume screen and the complication (VOL-k6yyvy). Checked on the emulator against live HA (VOL-7dx070, see docs/plan.md section 7); not yet on the watch.
Multi-device (VOL-r77ygf): the target list comes from HA, the screen has a picker, the complication
follows the target last changed (docs/plan.md section 10).

## Targets and the picker

The screen reads the target list with one `POST /api/template` rendering HA's `wrist_volume()` macro
(`/home/you/homeassistant/custom_templates/wrist_volume.jinja`): order, names, short labels, every
level, and the default (soundbar if playing, else the first other target playing, else soundbar).
Add or drop a device there, no watch install. If the template fails or its JSON is unreadable,
`HaClient.getTargets` falls back to BuildConfig `TARGETS` (`soundbar/vol=media_player.soundbar`)
and reads the soundbar with `GET /api/states`; if HA is unreachable it tries the template once more,
then shows "Can't reach soundbar".

The screen opens on the target picked with the picker in the last 5 min (`PICK_MEMORY_MS`), else
the list's default. **Tap the name** (top band) or **swipe left** = next target, **swipe right** =
previous (wraps); dots under the name show where you are. Switching shows the level from the list
at once (no extra read), drops values not yet sent to the old target, and keeps the up-limiter per
target. The system swipe-to-dismiss is off on this screen (theme `VolumeScreen`); back, a crown
press or 10 s idle close it.

## The volume screen (`VolumeActivity`, `VolumeView`, `Screen.kt`)

Opens with the last known level dimmed, reads HA on a worker thread, then shows the live level bright.
Crown = volume (haptic tick per point, ring and number follow at once); tap left / right half = -/+ 2
points; tap the number = mute/unmute; closes itself 10 s after the last input, or on back / crown press.
Input before the first read lands is kept as a pending delta and applied to the level that was read.
Sends go through `Sender` (latest wins); 1.5 s after a confirmed send the level is re-read. If that read
disagrees with the send (HA's WiiM state can lag), the sent level stays and it re-reads once more 3 s later,
whose answer is taken (`SENT_HOLD_MS`, `RECHECK_DELAY_MS`). The level
can rise at most 15 points per second. Offline / error show a message; tap retries. The logic is
`VolumeModel` in `Screen.kt` (pure, unit-tested); every tunable is in `Tunables.kt`. `Store.kt` keeps
the last level per entity, the last pick and the last changed target (with times), and the
last-answering URL. Log tag `WristVolume`: one line per list read, read, send and pick.

## The complication ("Wrist volume", `VolumeComplicationService`)

SHORT_TEXT (level, title `vol`, speaker icon; `mute` when muted), RANGED_VALUE (0..100), MONOCHROMATIC_IMAGE.
Re-reads the level from HA every 10 min (one budgeted GET, 4 s max; on failure keeps the stored level) of the target the screen last changed in the
last 30 min (`CONTROLLED_MEMORY_MS`), else the soundbar; the title is the target's short label
(`vol` for the soundbar, `desk`, ...). Tap opens the volume screen. The app pushes an update when a
send is confirmed and when the screen closes.

## The tile ("Wrist volume", `VolumeTileService`)

Always the soundbar. A ring of 11 clickable arc segments (26, 30, ... 66) jumps to that level; the level is
big in the middle; a Mute / Unmute button under it. Add it from the tile carousel, or over adb with
`--es operation add-tile --ecn component com.wristvolume/.VolumeTileService` (first install only; never on reinstall; the carousel is Alex's (todo x41j); emulators are fine). Details, range from the HA
history, click handling: `docs/tile.md`. Logic: `TileLogic.kt` (tests `TileLogicTest.kt`).

## Tap-only complications: "Vol +", "Vol −", "Mute" (VOL-zq40cu)

Three more entries in the complication list, offered only (no slot set; Dense's slots are full, placing
one is Alex's call). A tap acts at once and nothing opens: `PendingIntent.getBroadcast` with an
explicit intent to the non-exported `VolumeTapReceiver`.

| Complication | SHORT_TEXT | Tap |
|---|---|---|
| Vol + (`VolUpComplicationService`) | `+`, title = target's short label (`vol`) | volume +2 (`TAP_STEP`) |
| Vol − (`VolDownComplicationService`) | `−`, same title | volume −2 |
| Mute (`MuteComplicationService`) | `mute` + title; `unmute` (no title) while muted | toggle mute |

All three also offer MONOCHROMATIC_IMAGE (speaker with +, −, or crossed out). The target is the one
"Wrist volume" shows (last changed in 30 min, else the soundbar). The receiver (`goAsync()`, one tap at a
time in order) takes the target's level from `Store` if it was saved under 5 s ago (so a quick second
tap builds on the first even while HA's WiiM state lags), else reads it live; sends one `volume_set` /
`volume_mute`; all within 5 s of the tap (`TAP_BUDGET_MS`, LAN then Nabu Casa). On success it saves
the level and the "last changed" target, ticks the vibrator, and asks the face to redraw all four
complications. The up-limiter applies (15 points a second). Up / down leave mute alone, as the
screen does. A failure (offline, out of time) only logs: `tap UP on media_player.soundbar: ...`.
Logic: `Tap.kt` (pure, `TapTest`). The tap-only ones have no update period (no network); "Wrist
volume" redraws them when its target changes.

## How it reaches Home Assistant

Straight from the watch to HA's REST API, no server of our own. `HaClient` tries
`http://192.168.0.10:8123` (1.5 s connect timeout) and then the Nabu Casa URL, starting with the one
that answered last. Calls: `POST /api/template` (target list), `GET /api/states/<entity>`, `POST /api/services/media_player/volume_set`
(`volume_level` 0..1), `POST /api/services/media_player/volume_mute`. `Sender` coalesces rapid
changes: one request in flight, newest value wins.

## Token

A dedicated HA long-lived token ("wrist volume (Pixel Watch)", 10 years) at
`~/.config/volume-complication/ha_token` (mode 600), baked into the APK as `BuildConfig.HA_TOKEN`.
The build fails with a clear message if the file is missing. Never commit it. Recreate:

    python3 -m venv ~/.local/share/volume-complication/venv
    ~/.local/share/volume-complication/venv/bin/pip install aiohttp
    ~/.local/share/volume-complication/venv/bin/python tools/mktoken.py ~/.config/volume-complication/ha_token

Revoke: HA web UI, your profile (bottom of the sidebar) -> Security -> Long-lived access tokens ->
delete "wrist volume (Pixel Watch)". Then make a new one as above and rebuild.

## Build and test

All Gradle output goes to `~/.local/share/volume-complication/build/` (nothing generated in Drive).

    ./run test                # JVM unit tests
    VOL_LIVE=1 ./run test     # plus a live check: read the soundbar level, no-op volume_set to the same value
    ./run build               # release APK (debug-signed), prints its path

`./run install-emulator` and `./run shot NAME` work against emulator-5608 (VolumeW6); `install-watch` is still a stub. Config overrides go in
`local.properties` (ignored): `ha.urls`, `ha.tokenFile`, `vol.targets` (fallback list, `name/short=entity,...`; short optional).
