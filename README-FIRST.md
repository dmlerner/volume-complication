# Building this copy

This is a public snapshot of a personal project; the history is not included, nor are the
design notes the README points to (docs/plan.md, docs/tile.md, docs/latency.md).
Build and test through `./run` (it keeps Gradle output outside the source tree): `./run test`.
Release builds are unsigned here: the author signs them with the Android debug keystore by adding
to gradle.properties

    android.injected.signing.store.file=/absolute/path/to/.android/debug.keystore
    android.injected.signing.store.password=android
    android.injected.signing.key.alias=androiddebugkey
    android.injected.signing.key.password=android

Home Assistant: the app reads its HA base URLs from `app/build.gradle.kts` (LAN first, then a
Nabu Casa URL; both are placeholders here) and a long-lived access token from the file named by
`ha.tokenFile` in local.properties (`tools/mktoken.py` makes one). The token is baked into the APK.

Unit tests: `./run test`.
