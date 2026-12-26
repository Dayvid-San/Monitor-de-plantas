package com.plantmonitor;

import com.plantmonitor.db.Database;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Necessidades por planta: lâmpada, calibração, histórico de regas e rega suspensa. */
class PlantNeedsTest {

    private static Map<String, Object> payload(Map<String, Object> plant, List<?> waterings) {
        return Map.of("device_id", "esp-1", "temp_c", 22.5, "humidity_pct", 55.0, "light_pct", 60.0,
            "plants", List.of(plant), "waterings", waterings);
    }

    private static Map<String, Object> watering(String uid, int ageSeconds) {
        return Map.of("uid", uid, "channel", 0, "reason", "auto", "duration_s", 6,
            "moisture_before", 25, "moisture_after", 40, "age_s", ageSeconds);
    }

    private static List<?> list(TestServer s, String path) throws Exception {
        return (List<?>) s.get(path).json();
    }

    @Test
    void lampSettingsAndClockReachTheDevice(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            s.postJson("/api/plants", Map.of("name", "Tomate", "device_id", "esp-1", "channel", 0,
                "light_min", 70, "light_start_min", 360, "light_end_min", 1200, "has_lamp", true, "lamp_mode", "auto"));

            Map<?, ?> c = (Map<?, ?>) list(s, "/api/devices/esp-1/config").get(0);
            assertEquals(70, c.get("light_min"));
            assertEquals(360, c.get("light_start_min"));
            assertEquals(1200, c.get("light_end_min"));
            assertEquals("auto", c.get("lamp_mode"));
            assertEquals(java.time.LocalDate.now().toEpochDay(), (Integer) c.get("now_local_min") / 1440);
            assertFalse(c.containsKey("soil_raw_dry"), "sem calibração, o firmware usa a dele");
        }
    }

    @Test
    void manualLampReachesDeviceQuicklyAndReturnsToPreviousModeAfterTwelveHours(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            String url = "/api/plants/" + s.createPlant("A", "esp-1", 0);
            assertEquals(400, s.patchJson(url, Map.of("lamp_mode", "forte")).status());
            assertEquals(200, s.patchJson(url, Map.of("has_lamp", true, "lamp_mode", "auto")).status());
            assertEquals(200, s.patchJson(url, Map.of("lamp_mode", "on")).status());

            List<?> commands = list(s, "/api/devices/esp-1/commands");
            assertEquals(1, commands.size(), "mudanças seguidas viram um pedido só");
            assertEquals("refresh_config", ((Map<?, ?>) commands.get(0)).get("action"));
            assertEquals("on", ((Map<?, ?>) list(s, "/api/devices/esp-1/config").get(0)).get("lamp_mode"));

            Database.update("UPDATE plants SET lamp_mode_at = datetime('now', '-13 hours')");
            assertEquals("auto", ((Map<?, ?>) list(s, "/api/devices/esp-1/config").get(0)).get("lamp_mode"));
        }
    }

    @Test
    void potWithoutEquipmentIsMonitoredButNeverControlled(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            String url = "/api/plants/" + s.createPlant("Só sensor de luz", "esp-1", 0);
            assertEquals(400, s.patchJson(url, Map.of("has_soil_sensor", false)).status(), "rega por umidade sem sensor");
            assertEquals(200, s.patchJson(url, Map.of("has_soil_sensor", false, "has_pump", false)).status());

            Map<?, ?> c = (Map<?, ?>) list(s, "/api/devices/esp-1/config").get(0);
            assertEquals("manual", c.get("water_mode"));
            assertEquals(false, c.get("auto_water"));
            assertEquals("off", c.get("lamp_mode"));
            assertEquals(false, c.get("has_soil_sensor"));
            assertEquals(409, s.postJson(url + "/water-now", Map.of()).status());

            s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "moisture_pct", 77, "light_pct", 30), List.of()));
            Map<?, ?> r = (Map<?, ?>) list(s, url + "/history").get(0);
            assertNull(r.get("moisture_pct"), "pino solto não vira umidade");
            assertEquals(30.0, r.get("light_pct"));
        }
    }

    @Test
    void scheduleStartsAtNextTimeAndUnrelatedEditsKeepIt(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            String url = "/api/plants/" + s.createPlant("A", "esp-1", 0);
            Map<String, Object> schedule = Map.of("water_mode", "schedule", "water_time_min", 0, "water_every_days", 3, "water_seconds", 4);
            Map<?, ?> p = (Map<?, ?>) s.patchJson(url, schedule).json();
            int since = (Integer) p.get("water_since");
            // 00:00 já passou hoje (a menos que o teste rode exatamente à meia-noite)
            assertEquals(since / 1440 + (since % 1440 == 0 ? 0 : 1), p.get("water_start_day"));

            Database.update("UPDATE plants SET water_since = 5, water_start_day = 7");
            Map<String, Object> form = new HashMap<>(schedule);
            form.put("moisture_max", 80);
            p = (Map<?, ?>) s.patchJson(url, form).json();
            assertEquals(5, p.get("water_since"));
            assertEquals(7, p.get("water_start_day"));
            assertEquals(400, s.patchJson(url, Map.of("water_every_days", 0)).status());
        }
    }

    @Test
    void invalidRangesAreRejected(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            Map<String, Object> body = new HashMap<>(Map.of("name", "A", "device_id", "esp-1", "channel", 0));
            body.put("moisture_min", 70);
            body.put("moisture_max", 30);
            assertEquals(400, s.postJson("/api/plants", body).status());
            body.put("moisture_max", 80);
            body.put("light_start_min", 1200);
            body.put("light_end_min", 300);
            assertEquals(400, s.postJson("/api/plants", body).status());
        }
    }

    @Test
    void perPlantLightOverridesSharedSensor(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            long id = s.createPlant("A", "esp-1", 0);
            s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "moisture_pct", 50, "light_pct", 12, "lamp_on", true), List.of()));
            Map<?, ?> r = (Map<?, ?>) list(s, "/api/plants/" + id + "/history").get(0);
            assertEquals(12.0, r.get("light_pct"));
            assertEquals(1, r.get("lamp_on"));
        }
    }

    @Test
    void calibrationUsesLatestRawReadingAndRefusesEqualPoints(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            String url = "/api/plants/" + s.createPlant("A", "esp-1", 0) + "/calibrate";
            assertEquals(409, s.postJson(url, Map.of("point", "dry")).status());

            s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "soil_raw", 2900), List.of()));
            assertEquals(200, s.postJson(url, Map.of("point", "dry")).status());
            assertEquals(409, s.postJson(url, Map.of("point", "wet")).status());
            assertEquals(400, s.postJson(url, Map.of("point", "x")).status());

            s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "soil_raw", 1300), List.of()));
            assertEquals(200, s.postJson(url, Map.of("point", "wet")).status());
            Map<?, ?> c = (Map<?, ?>) list(s, "/api/devices/esp-1/config").get(0);
            assertEquals(2900, c.get("soil_raw_dry"));
            assertEquals(1300, c.get("soil_raw_wet"));
        }
    }

    @Test
    void resentWateringIsStoredOnceWithItsOwnTimeAndLaterMoisture(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            long id = s.createPlant("A", "esp-1", 0);
            Map<String, Object> plant = Map.of("channel", 0, "moisture_pct", 58);
            for (int i = 0; i < 2; i++) {
                assertEquals(201, s.postJson("/api/ingest/sensors",
                    payload(plant, List.of(watering("b1-1", 1200), watering("b1-2", 0)))).status());
            }

            List<?> w = list(s, "/api/plants/" + id + "/waterings");
            assertEquals(2, w.size());
            assertNull(((Map<?, ?>) w.get(0)).get("moisture_later"), "rega de agora ainda não tem resposta");
            assertEquals(58.0, ((Map<?, ?>) w.get(1)).get("moisture_later"));
            assertEquals(25.0, ((Map<?, ?>) w.get(1)).get("moisture_before"));
        }
    }

    @Test
    void lockoutIsNotifiedOncePerSuspension(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            long id = s.createPlant("A", "esp-1", 0);
            for (boolean lockout : new boolean[]{false, true, true, false, true}) {
                s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "moisture_pct", 10, "water_lockout", lockout), List.of()));
            }
            // firmware antigo (sem o campo) não altera o estado
            s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "moisture_pct", 10), List.of()));

            assertEquals(2, list(s, "/api/plants/" + id + "/events").size());
            assertEquals(1, ((Map<?, ?>) list(s, "/api/plants").get(0)).get("water_lockout"));
        }
    }

    @Test
    void readingsKeptDuringOutageFillTheHistoryOnce(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            String url = "/api/plants/" + s.createPlant("A", "esp-1", 0);
            Map<String, Object> body = Map.of("device_id", "esp-1", "samples", List.of(
                Map.of("age_s", 7200, "plants", List.of(Map.of("channel", 0, "moisture_pct", 40, "light_pct", 10), Map.of("channel", 9, "moisture_pct", 1))),
                Map.of("age_s", 6600, "plants", List.of(Map.of("channel", 0, "moisture_pct", 39, "light_pct", 12)))));
            assertEquals(201, s.postJson("/api/ingest/history", body).status());
            assertEquals(201, s.postJson("/api/ingest/history", body).status());

            List<?> history = list(s, url + "/history");
            assertEquals(2, history.size(), "reenvio não duplica");
            assertEquals(40.0, ((Map<?, ?>) history.get(0)).get("moisture_pct"));
            assertEquals(400, s.postJson("/api/ingest/history", Map.of("device_id", "esp-1")).status());
        }
    }

    @Test
    void oldWaterNowIsNotDeliveredAfterAnOutage(@TempDir Path dir) throws Exception {
        try (TestServer s = new TestServer(dir, null)) {
            String url = "/api/plants/" + s.createPlant("A", "esp-1", 0);
            s.postJson(url + "/water-now", Map.of());
            Database.update("UPDATE commands SET created_at = datetime('now', '-10 minutes')");
            assertEquals(202, s.postJson(url + "/water-now", Map.of()).status());
            assertEquals(1, list(s, "/api/devices/esp-1/commands").size());
        }
    }

    @Test
    void databaseFromPreviousVersionGainsNewColumns(@TempDir Path dir) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("plants.db"));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE plants (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, species TEXT, "
                + "device_id TEXT NOT NULL, channel INTEGER NOT NULL, moisture_min INTEGER NOT NULL DEFAULT 30, "
                + "moisture_max INTEGER NOT NULL DEFAULT 70, auto_water INTEGER NOT NULL DEFAULT 1, "
                + "created_at TEXT NOT NULL DEFAULT (datetime('now')), UNIQUE(device_id, channel))");
            st.execute("CREATE TABLE readings (id INTEGER PRIMARY KEY AUTOINCREMENT, plant_id INTEGER NOT NULL, moisture_pct REAL, "
                + "temp_c REAL, humidity_pct REAL, light_pct REAL, pump_active INTEGER NOT NULL DEFAULT 0, "
                + "ts TEXT NOT NULL DEFAULT (datetime('now')))");
            st.execute("INSERT INTO plants (name, device_id, channel, auto_water) VALUES ('Antiga', 'esp-1', 0, 0)");
        }
        try (TestServer s = new TestServer(dir, null)) {
            Map<?, ?> p = (Map<?, ?>) list(s, "/api/plants").get(0);
            assertEquals("Antiga", p.get("name"));
            assertEquals("manual", p.get("water_mode"), "auto_water = 0 vira rega manual");
            assertEquals("off", p.get("lamp_mode"), "lâmpada começa desligada para quem já usava");
            assertEquals(201, s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "lamp_on", true), List.of())).status());
        }
        Database.close();
    }
}
