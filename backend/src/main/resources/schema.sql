CREATE TABLE IF NOT EXISTS plants (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  species TEXT,
  device_id TEXT NOT NULL,
  channel INTEGER NOT NULL,
  moisture_min INTEGER NOT NULL DEFAULT 30,
  moisture_max INTEGER NOT NULL DEFAULT 70,
  has_soil_sensor INTEGER NOT NULL DEFAULT 1,
  has_pump INTEGER NOT NULL DEFAULT 1,
  has_light_sensor INTEGER NOT NULL DEFAULT 1,
  has_lamp INTEGER NOT NULL DEFAULT 0,
  has_camera INTEGER NOT NULL DEFAULT 1,
  water_mode TEXT NOT NULL DEFAULT 'moisture',
  water_time_min INTEGER NOT NULL DEFAULT 480,
  water_time2_min INTEGER,
  water_every_days INTEGER NOT NULL DEFAULT 1,
  water_seconds INTEGER NOT NULL DEFAULT 5,
  water_since INTEGER NOT NULL DEFAULT 0,
  water_start_day INTEGER NOT NULL DEFAULT 0,
  light_min INTEGER NOT NULL DEFAULT 40,
  light_start_min INTEGER NOT NULL DEFAULT 420,
  light_end_min INTEGER NOT NULL DEFAULT 1140,
  lamp_mode TEXT NOT NULL DEFAULT 'off',
  lamp_mode_at TEXT,
  lamp_return_mode TEXT NOT NULL DEFAULT 'off',
  soil_raw_dry INTEGER,
  soil_raw_wet INTEGER,
  light_raw_dark INTEGER,
  light_raw_bright INTEGER,
  water_lockout INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL DEFAULT (datetime('now')),
  UNIQUE(device_id, channel)
);

CREATE TABLE IF NOT EXISTS readings (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  plant_id INTEGER NOT NULL REFERENCES plants(id) ON DELETE CASCADE,
  moisture_pct REAL,
  temp_c REAL,
  humidity_pct REAL,
  light_pct REAL,
  pump_active INTEGER NOT NULL DEFAULT 0,
  soil_raw INTEGER,
  light_raw INTEGER,
  lamp_on INTEGER NOT NULL DEFAULT 0,
  ts TEXT NOT NULL DEFAULT (datetime('now'))
);
CREATE INDEX IF NOT EXISTS idx_readings_plant_ts ON readings(plant_id, ts);

CREATE TABLE IF NOT EXISTS waterings (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  plant_id INTEGER NOT NULL REFERENCES plants(id) ON DELETE CASCADE,
  uid TEXT NOT NULL,
  reason TEXT NOT NULL,
  duration_s REAL,
  moisture_before REAL,
  moisture_after REAL,
  ts TEXT NOT NULL DEFAULT (datetime('now')),
  UNIQUE(plant_id, uid)
);
CREATE INDEX IF NOT EXISTS idx_waterings_plant_ts ON waterings(plant_id, ts);

CREATE TABLE IF NOT EXISTS photos (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  camera_id TEXT NOT NULL,
  plant_id INTEGER REFERENCES plants(id) ON DELETE SET NULL,
  filepath TEXT NOT NULL,
  health_score REAL,
  health_label TEXT,
  ts TEXT NOT NULL DEFAULT (datetime('now'))
);
CREATE INDEX IF NOT EXISTS idx_photos_ts ON photos(ts);

CREATE TABLE IF NOT EXISTS events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  plant_id INTEGER REFERENCES plants(id) ON DELETE CASCADE,
  type TEXT NOT NULL,
  message TEXT NOT NULL,
  ts TEXT NOT NULL DEFAULT (datetime('now'))
);
CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts);

CREATE TABLE IF NOT EXISTS commands (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id TEXT NOT NULL,
  channel INTEGER NOT NULL,
  action TEXT NOT NULL,
  consumed INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);
CREATE INDEX IF NOT EXISTS idx_commands_device ON commands(device_id, consumed);

CREATE TABLE IF NOT EXISTS push_subscriptions (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  endpoint TEXT NOT NULL UNIQUE,
  keys_json TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS devices (
  device_id TEXT PRIMARY KEY,
  last_seen TEXT NOT NULL DEFAULT (datetime('now')),
  offline_notified INTEGER NOT NULL DEFAULT 0
);

-- Canais de sensor que enviaram leitura mas ainda não têm planta cadastrada (para o dashboard oferecer o vínculo).
CREATE TABLE IF NOT EXISTS detected_channels (
  device_id TEXT NOT NULL,
  channel INTEGER NOT NULL,
  moisture_pct REAL,
  temp_c REAL,
  humidity_pct REAL,
  light_pct REAL,
  last_seen TEXT NOT NULL DEFAULT (datetime('now')),
  PRIMARY KEY (device_id, channel)
);

-- Câmeras que já enviaram foto.
CREATE TABLE IF NOT EXISTS cameras (
  camera_id TEXT PRIMARY KEY,
  last_seen TEXT NOT NULL DEFAULT (datetime('now'))
);
