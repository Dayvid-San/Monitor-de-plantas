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
                "light_min", 70, "light_start_min", 360, "light_end_min", 1200, "auto_light", true));

            Map<?, ?> c = (Map<?, ?>) list(s, "/api/devices/esp-1/config").get(0);
            assertEquals(70, c.get("light_min"));
            assertEquals(360, c.get("light_start_min"));
            assertEquals(1200, c.get("light_end_min"));
            assertEquals(true, c.get("auto_light"));
            assertTrue((Integer) c.get("now_min") >= 0 && (Integer) c.get("now_min") < 1440);
            assertFalse(c.containsKey("soil_raw_dry"), "sem calibração, o firmware usa a dele");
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
            st.execute("INSERT INTO plants (name, device_id, channel) VALUES ('Antiga', 'esp-1', 0)");
        }
        try (TestServer s = new TestServer(dir, null)) {
            Map<?, ?> p = (Map<?, ?>) list(s, "/api/plants").get(0);
            assertEquals("Antiga", p.get("name"));
            assertEquals(0, p.get("auto_light"), "lâmpada começa desligada para quem já usava");
            assertEquals(201, s.postJson("/api/ingest/sensors", payload(Map.of("channel", 0, "lamp_on", true), List.of())).status());
        }
        Database.close();
    }
}
