# Leaf Logger

Android app that logs data from a 2019 Nissan Leaf via an ELM327 BLE adapter (LELink).

## Build & run
1. Android Studio → **Open** → this folder. Let Gradle sync; accept any SDK download prompts
   (AGP 9.5.3, Gradle 9.6.0, compileSdk 37, JDK 17+ — Studio's bundled JDK is fine).
2. Phone: enable Developer options → USB debugging, plug in, press **Run**.

## Use
1. Car ON (or charging), adapter plugged into the OBD port.
2. **Choose adapter** → pick the LELink (often named `OBDBLE` or similar) from the list.
3. **Start**. Logging continues with the screen off (foreground service + notification).
4. **Stop**, then **Share log** to send the latest session's two CSVs anywhere.

Logs live in `Android/data/dev.leaflogger/files/logs/` (also reachable via Studio's Device Explorer):
- `*_data.csv` — one decoded row per poll (~2 Hz): GPS speed/position, pack V/A/kW, SOC, Hx, Ah, cell stats, temps
- `*_raw.csv` — every reply exactly as received, for checking/fixing decoders

## Decoder status
| Value | Source | Status |
|---|---|---|
| Cell voltages | LBC `21 02` | confident |
| Pack voltage | LBC `21 01` | fairly confident — compare with Σ cells on screen |
| Current (scale, sign), SOC, Hx, Ah | LBC `21 01` | **unverified** offsets, may differ on ZE1 |
| Pack temperatures | LBC `21 04` | fairly confident |
| Speed | phone GPS | — |
| Outside temp, dash SOC | — | not yet; need a known request |

Offsets are constants at the top of `LeafDecoders.kt`. LBC `2103/2105/2106/2161` are logged raw once a minute for later decoding.
