# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project overview

Home plant monitoring + auto-watering system. Independently-deployed pieces communicate over plain HTTP/JSON (and one raw WebSocket) on the home LAN (no message broker):

- `firmware/plant-node` — ESP-IDF (C) firmware for an ESP32 that reads soil moisture / DHT22 / LDR sensors for several plants and drives relays per plant: a pump to water it and, optionally, a grow lamp.
- `firmware/plant-cam` — ESP-IDF (C) firmware for an ESP32-CAM that takes periodic photos and uploads them.
- `backend/` — Java/Maven server (Javalin): ingests sensor data and photos, stores history in SQLite, runs a color-heuristic "plant health" check on photos, pushes live updates to the dashboard over a raw WebSocket, and sends Web Push notifications.
- `frontend/` — a plain HTML/CSS/JS PWA dashboard, served as static files directly by the backend.

## Commands

### Backend (`backend/`)

```bash
mvn package                                        # builds target/plant-monitor-backend.jar (fat jar, maven-shade-plugin)
java -jar target/plant-monitor-backend.jar          # starts the server, http://localhost:3000 (override with PORT env var)
java -jar target/plant-monitor-backend.jar simulate # fakes an ESP32 (device_id "esp32-sim-1"), auto-creates 2 test
                                                     # plants on channels 0/1 and posts readings — use this to exercise
                                                     # the whole pipeline without any hardware
java -jar target/plant-monitor-backend.jar generate-vapid  # one-time: writes backend/data/vapid.json (VAPID keypair).
                                                            # Without it, NotificationService logs a warning and push is disabled.
```

```bash
mvn test        # JUnit 5: ingest/commands/photo flow, API-key guard, retention (boots the real app on a random port, temp data dir)
mvn verify      # what CI runs (.github/workflows/backend.yml)
docker build -t plant-monitor .   # whole-repo image (backend + frontend); systemd alternative in deploy/plant-monitor.service
```

Optional backend env vars (all unset by default; template in `deploy/plant-monitor.env.example`): `PORT`, `DATA_DIR` (default `data`), `DEVICE_API_KEY` (see decision 10), `CORS_ORIGINS` (default none — the dashboard is same-origin), `READINGS_RETENTION_DAYS`/`PHOTOS_RETENTION_DAYS`/`EVENTS_RETENTION_DAYS` (defaults 90/30/180, `0` disables), `FAMILY_APP_URL`/`FAMILY_APP_KEY` (decision 18).

`Main.java` dispatches on `args[0]` (`start` is the default if omitted) — `App`, `Simulator`, `GenerateVapidKeys` are the three entry points, all bundled into the same jar. Backend tests live in `backend/src/test/java` (`TestServer` is the shared harness); there is no linter, and no firmware tests or firmware CI (ESP-IDF isn't available in CI/cloud sessions).

### Simulator (`simulador/`)

`cd simulador && docker compose up --build` runs the real `plant-node` firmware under Espressif's QEMU against the real backend. `esp32/sim.c` replaces Wi-Fi, ADC, DHT22, pump and lamp with linker `--wrap` (no `#ifdef` in the firmware); `mundo/mundo.py` simulates soil, light and router. Adding a hardware call to the firmware may need a matching wrap in `montar.sh` and `sim.c`. See `doc/simulador.md`.

### Firmware (`firmware/plant-node`, `firmware/plant-cam`)

Requires ESP-IDF v5.x exported into the shell (`. $IDF_PATH/export.sh` or equivalent) — not available in every environment, so firmware changes may need to be validated by careful reading rather than a build.

```bash
idf.py set-target esp32
idf.py menuconfig   # project-specific Kconfig.projbuild menu: "Plant Node Configuration"
                     # or "Plant Cam Configuration" — Wi-Fi, device_id/camera_id, backend
                     # host:port, read/poll intervals
idf.py build
idf.py -p /dev/ttyUSB0 flash monitor
```

- `plant-node` will not build until `main/plant_config.h` exists — copy it from the checked-in `main/plant_config.example.h`. It defines the per-channel pin mapping (`PLANT_CHANNELS[]`: soil and light ADC channels, pump and lamp GPIOs, fallback soil calibration) and relay polarity (`PUMP_ACTIVE_LEVEL`, `LAMP_ACTIVE_LEVEL`); it's gitignored because it's hardware-specific.
- `plant-cam` depends on the `espressif/esp32-camera` component pulled by the ESP-IDF component manager (declared in `main/idf_component.yml`) — the first build needs internet access to fetch it into `managed_components/`.
- Each firmware project's `build/`, `sdkconfig`, and `managed_components/` are generated/local and gitignored.

### Frontend (`frontend/`)

No build step — plain static HTML/CSS/JS, served by the backend via Javalin's static file handler (`Location.EXTERNAL`, pointed at `../frontend`). Edit and reload the browser; no compiler/watcher involved. `Chart.js` is vendored directly at `frontend/vendor/chart.umd.js` (checked into the repo, not fetched from a CDN or `node_modules`) so the dashboard works on the home LAN without internet — if it's ever upgraded, replace that file with a newer UMD build.

## Architecture

```
ESP32 (plant-node)    --HTTP POST readings-->     backend (Java/Javalin)   --WebSocket-->  dashboard (PWA)
                       <--HTTP GET commands/config--                        --Web Push-->  phone (even if closed)
ESP32-CAM (plant-cam) --HTTP POST photo (multipart)--> backend
                                                          --sqlite-jdbc--> backend/data/plants.db
```

Decisions baked into the code that matter for making consistent changes:

1. **Auto-watering logic lives on the ESP32, not the backend.** `firmware/plant-node/main/main.c` decides when to open a relay from its own in-memory `s_effective[]` thresholds. The backend never issues an "auto water" command — this is deliberate, so watering keeps working if the backend is down. The dashboard's per-pot settings only take effect once the device polls `GET /api/devices/:device_id/config` (`CommandsController`), which it does every read cycle (default 60s) and right away when it receives the `refresh_config` command that every plant `PATCH` queues (~8s lag). The values in `plant_config.h` are just the offline fallback.

2. **`(device_id, channel)` is the join key everywhere.** A row in the `plants` table is identified by `device_id` (matches `CONFIG_PLANT_DEVICE_ID` set via `idf.py menuconfig`) + `channel` (matches an entry's `.channel` in that device's `PLANT_CHANNELS[]`). `IngestController.handleSensors` silently drops any incoming reading whose `(device_id, channel)` doesn't match a registered plant — that's the first thing to check if "a plant isn't showing data."

3. **Manual watering is command-queued, not a direct call.** `POST /api/plants/:id/water-now` only inserts a row into the `commands` table; the ESP32 finds out on its next short-poll of `GET /api/devices/:id/commands` (default every `CONFIG_PLANT_COMMAND_POLL_INTERVAL_SEC` = 8s) and the command is marked consumed on that first fetch — fire-and-forget, no ack path back from the device.

4. **Image "health" is a color heuristic, not ML.** `ImageAnalysisService` decodes with `ImageIO`/`BufferedImage` and buckets pixels by hue (green vs. yellow/brown) into `health_score`/`health_label`. It's deliberately the only place that knows this — swapping in a real model later shouldn't require touching `IngestController` or the schema.

5. **Photo upload from the camera is streamed multipart, not buffered whole.** `firmware/plant-cam/main/upload_client.c` writes the multipart header, then the raw JPEG bytes, then the footer as three separate `esp_http_client_write()` calls instead of concatenating into one buffer — avoids doubling RAM usage on top of the camera framebuffer.

6. **Real-time transport is a raw WebSocket, not Socket.IO.** The dashboard originally used the Socket.IO protocol; that was dropped when the backend moved to Java (keeping protocol parity would have required a separate library — `netty-socketio` — running its own server on a second port). `SocketHub` (backend) and the `connectWs()` block in `frontend/app.js` speak a minimal envelope instead: every message is `{"type": "...", "payload": {...}}` over `ws://.../ws`. `frontend/app.js` implements its own reconnect-with-backoff (Socket.IO did this for free) — if you touch that logic, keep the backoff cap (30s) so a dead backend doesn't get hammered.

7. **Timestamp formats differ by source, and there's one shared fix.** SQLite stores UTC as `YYYY-MM-DD HH:MM:SS` (space, no `Z`); WebSocket events carry `Instant.now().truncatedTo(MILLIS).toString()` (`...T...Z`, via `JsonUtil.nowIso()`). `frontend/app.js` has a single `toUtcDate()` helper for this — route any new timestamp-parsing code through it rather than appending `'Z'` inline (a real bug here previously produced "há NaN min" for live-updated readings).

8. **No ORM.** `Database` (`db/Database.java`) is a thin, synchronous wrapper over plain JDBC (`queryAll`/`queryOne`/`update`, mirroring better-sqlite3's `.all()/.get()/.run()` from before the Java rewrite) — a single shared `Connection`, no pool, no connection-per-request. Keep new queries in that same style rather than introducing a persistence framework.

9. **Gitignored, machine/hardware-specific files must be created locally before running things** (see the root `.gitignore`): `backend/data/vapid.json` (`java -jar ... generate-vapid`), `firmware/plant-node/main/plant_config.h` (copy from `plant_config.example.h`), and each firmware project's `sdkconfig`/`build/`.

10. **Optional device API key.** If the backend env `DEVICE_API_KEY` is set, `ApiKeyGuard` requires header `X-API-Key` on `/api/ingest/*` and `/api/devices/*` (401 otherwise). The firmwares send it from Kconfig `PLANT_API_KEY` / `PLANT_CAM_API_KEY` (empty = no header). Dashboard endpoints (`/api/plants/*`, including `water-now`) are deliberately NOT guarded — the dashboard has no login, so don't expose the backend to the internet.

11. **Data retention.** `RetentionService` (daily, started from `App.start()`, not from `App.create()`) deletes readings/photos(+files)/events/consumed commands older than the configured days. `App.create(apiKey, corsOrigins)` builds the server without starting it or its schedulers — that split exists so tests can boot it.

12. **Firmware keeps going offline-first.** `wifi_connect_start()` waits at most 30 s and returns `ESP_ERR_TIMEOUT` (callers must not abort); reconnection is unlimited in the background. `plant-node` also has a task watchdog (30 s, `sdkconfig.defaults`) and an empty-reservoir lockout: after `PUMP_MAX_FAILED_CYCLES` (3) auto-waterings without moisture reaching `moisture_min`, auto-watering for that channel pauses until moisture recovers, a manual `water_now` arrives, or reboot. Existing `sdkconfig` files don't pick up new `sdkconfig.defaults` — delete `sdkconfig` and reconfigure.

13. **Lamp logic also lives on the ESP32** (`update_lamp()` in `plant-node/main/main.c`), one lamp and one LDR per plant. `lamp_mode` is `auto` (when it's dark), `schedule` (lit for the whole window), `on` or `off`; `on` returns to `lamp_return_mode` after 12 h, enforced on both sides. In `auto`, inside the plant's time window it turns on after 3 consecutive readings below `light_min`. The LDR sees its own lamp, so every `LAMP_RECHECK_SEC` (30 min) the lamp goes off for 1 s to measure natural light. The ESP32 has no clock: `/config` carries the server's local time as `now_local_min` (minutes since 1970 local; set `TZ` in Docker), and until the first sync lamps stay off and scheduled watering waits.

14. **Waterings are queued on the device until the backend answers 201**, with a `uid` (boot id + sequence) so a resend isn't stored twice, and `age_s` so an offline watering gets its real time. Suspension after failed cycles is detected by the device (`water_lockout`) and the backend only notifies on the transition.

15. **Schema changes need two edits**: `schema.sql` (new databases) and `Database.ADDED_COLUMNS` (existing ones, since `CREATE TABLE IF NOT EXISTS` never alters a table).

16. **Each pot declares its equipment** (`has_soil_sensor`, `has_pump`, `has_light_sensor`, `has_lamp`, `has_camera`). `/config` downgrades modes the pot can't do (no pump → `water_mode: manual`), ingest discards readings from absent sensors (a floating ADC pin returns garbage), and the dashboard hides what isn't there.

17. **`water_mode`** is `moisture`, `schedule` or `manual` (it replaced the `auto_water` column; the API still accepts `auto_water`, and `/config` still sends it for older firmware). For `schedule` the device computes the due slot from `water_time_min`/`water_time2_min`, `water_every_days` counted from `water_start_day`, ignoring slots before `water_since` (when it was saved). The last served slot is kept in NVS so a reboot doesn't water twice.

18. **Outside access is a module inside the family app's own Java API (another repo), and the home server dials out to it.** There is no separate public API for this project, by user decision. `FamilyAppLink` (started from `App.start()` only when `FAMILY_APP_URL` is set) keeps a WebSocket to `<url>/agent` and runs the requests it receives, limited to `ALLOWED`. Login and permissions are the app's job. Nothing may be queued while home is offline, and `water_now` commands older than 5 minutes are never delivered to a device. Contract: `doc/acesso-de-fora.md`; changing frames or `ALLOWED` affects the other repo.

19. **Emergency networks are automatic, by user requirement: no manual step when an outage happens.** (a) `deploy/horta-wifi.sh` (systemd, NetworkManager only, Debian/Arch families): when the monitor is running and the *router* is gone (not merely the internet: the home Wi-Fi would still be up and the names would clash) for ~1 min, the server PC becomes an access point with the home SSID, password **and its own home IP**, so nodes and phones need no change. (b) `plant-node`: after 3 min without the backend (`EMERGENCY_AFTER_SEC`, deliberately longer than (a)), it opens `Horta-XXXX` and serves `panel.html` at 192.168.4.1 (`local_panel.c`; requires Kconfig `PLANT_AP_PASSWORD`). HTTP handlers run in another task: they only read published state and record requests; the main loop drives the relays.

20. **`plant-node` survives power cuts.** The last `/config` is kept in NVS (written only when it changes) and 48 h of 10-min samples in RAM; unsent ones go to `POST /api/ingest/history` when the backend returns. With no clock after a reboot, scheduled pots with a soil sensor fall back to the moisture minimum. Changing `remote_plant_config_t` invalidates the saved blob only if its size changes: reordering same-size fields would misread it.

## Backend request contracts

- `IngestController` — device-facing writes: `POST /api/ingest/sensors` (`{device_id, temp_c, humidity_pct, light_pct?, plants:[{channel, moisture_pct, pump_active, soil_raw?, light_pct?, light_raw?, lamp_on?, water_lockout?}], waterings?:[{uid, channel, reason, duration_s, moisture_before, moisture_after, age_s}]}`; fields marked `?` are absent in older firmware), `POST /api/ingest/history` (`{device_id, samples:[{age_s, plants:[{channel, moisture_pct, light_pct}]}]}`, readings kept during an outage) and `POST /api/ingest/photo` (multipart; fields `camera_id`, optional `plant_id`, file field `photo`).
- `CommandsController` — device-facing reads: `GET /api/devices/:deviceId/commands`, `GET /api/devices/:deviceId/config`; dashboard-facing: `POST /api/plants/:id/water-now`.
- `PlantsController` — dashboard CRUD for plants plus `/history`, `/events`, `/waterings` and `POST /calibrate` (`{point: dry|wet|dark|bright}`).
- `PushController` — Web Push VAPID public key + subscribe.

WebSocket events broadcast to the dashboard via `SocketHub.broadcast(type, payload)` (see `IngestController`, `SchedulerService`): `reading:new`, `photo:new`, `event:new`, `watering:new`, `plant:lockout`, `plant:lamp-mode`.

## Data model

See `backend/src/main/resources/schema.sql` (SQLite via `sqlite-jdbc`, WAL mode). Tables: `plants` (identity is `device_id`+`channel`), `readings` (time series per plant), `waterings` (one row per pump cycle), `photos` (per camera, optionally linked to a plant), `events` (notification/log history), `commands` (pending device commands, consumed once), `push_subscriptions`, `devices` (last-seen tracking for the offline-alert job in `SchedulerService`, a `ScheduledExecutorService` firing every 5 minutes).
