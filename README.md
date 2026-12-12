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

## What the app sends to the car
Only service `0x21` (read data by local identifier) requests to the battery controller (79B → 7BB):
`2101`, `2102`, `2104`, `2106`, `2161`, all of which are polled by OVMS and/or Battery-Emulator.
Plus service `0x22` (read data by identifier) requests to the VCM (797 → 79A): `22121A` speed,
`221146` motor power, `22115D` ambient temperature, from pbutterworth/py-nissan-leaf-obd-ble.
That library sends `10 C0` (diagnostic session) to the VCM first; this app deliberately does not, and stops
asking the VCM if it never answers.
Everything else is `AT` commands, which configure the adapter itself and are not sent onto the CAN bus.
Never add services `10`, `27`, `2E`, `31`, `3B`, `14`: those change ECU state (Battery-Emulator's SOH-reset uses `10 C0`, `27`, `31 03`).

## Decoder status (offsets include the `61 xx` header)
| Value | Source | Status |
|---|---|---|
| Cell voltages | `2102` [2..193] mV | OVMS + Battery-Emulator agree |
| Pack voltage | `2101` [20..21] /100; also `2102` [194..195] /100 | 2102 per OVMS; 2101 plausible on OVMS sample — compare on screen |
| SOC | `2101` [33..35] /10000, ZE1 (53-byte) layout only | OVMS |
| 12 V battery | `2101` [22..23] mV | Battery-Emulator |
| Temperatures | `2104` 3 bytes/sensor, °C in 3rd | OVMS + Battery-Emulator agree |
| Hx, SOH, Ah | `2161` [2..3] /100, [4..5] /100, [14..17] /10000 | Battery-Emulator (OVMS agrees on SOH) |
| Current | `2101` [2..5] s32 /1024 | **unverified**; both projects use broadcast `1DB` instead (EV-CAN, probably not visible to an ELM327) |
| Speed | VCM `22121A` [3..4] s16 /10 km/h; phone GPS as backup | py-nissan-leaf-obd-ble |
| Motor power | VCM `221146` [3..4] s16 ×40 W | py-nissan-leaf-obd-ble |
| Outside temp | VCM `22115D` [3] /2 − 40 °C | py-nissan-leaf-obd-ble |
| Dash SOC | — | not yet |

Sources: OVMS v3 `vehicle_nissanleaf.cpp`, dalathegreat/Battery-Emulator `NISSAN-LEAF-BATTERY.cpp`.
