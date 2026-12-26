package com.plantmonitor.routes;

import com.plantmonitor.db.Database;
import com.plantmonitor.service.ImageAnalysisService;
import com.plantmonitor.service.NotificationService;
import com.plantmonitor.util.JsonUtil;
import com.plantmonitor.ws.SocketHub;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.UploadedFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Porte de routes/ingest.js — escrita vinda dos dispositivos (ESP32). */
public class IngestController {
    private static final long MAX_PHOTO_BYTES = 5L * 1024 * 1024;

    public static void register(Javalin app) {
        app.post("/api/ingest/sensors", IngestController::handleSensors);
        app.post("/api/ingest/history", IngestController::handleHistory);
        app.post("/api/ingest/photo", IngestController::handlePhoto);
    }

    @SuppressWarnings("unchecked")
    private static void handleSensors(Context ctx) {
        Map<String, Object> body = ctx.bodyAsClass(Map.class);

        String deviceId = (String) body.get("device_id");
        Object plantsRaw = body.get("plants");
        if (deviceId == null || !(plantsRaw instanceof List)) {
            ctx.status(400).json(Map.of("error", "device_id e plants[] são obrigatórios"));
            return;
        }
        List<Map<String, Object>> plants = (List<Map<String, Object>>) plantsRaw;

        touchDevice(deviceId);

        Double tempC = JsonUtil.asDouble(body.get("temp_c"));
        Double humidityPct = JsonUtil.asDouble(body.get("humidity_pct"));
        Double lightPct = JsonUtil.asDouble(body.get("light_pct"));

        for (Map<String, Object> p : plants) {
            Integer channel = JsonUtil.asInt(p.get("channel"));
            if (channel == null) continue;

            Map<String, Object> plant = Database.queryOne(
                "SELECT * FROM plants WHERE device_id = ? AND channel = ?", deviceId, channel);
            if (plant == null) {
                // Canal ainda sem planta: guarda só a última leitura para o dashboard oferecer o vínculo.
                Database.update(
                    "INSERT INTO detected_channels (device_id, channel, moisture_pct, temp_c, humidity_pct, light_pct, last_seen) " +
                    "VALUES (?, ?, ?, ?, ?, ?, datetime('now')) ON CONFLICT(device_id, channel) DO UPDATE SET " +
                    "moisture_pct = excluded.moisture_pct, temp_c = excluded.temp_c, humidity_pct = excluded.humidity_pct, " +
                    "light_pct = excluded.light_pct, last_seen = datetime('now')",
                    deviceId, channel, JsonUtil.asDouble(p.get("moisture_pct")), tempC, humidityPct, lightPct);
                continue;
            }

            // sem o sensor no vaso, o pino solto do ESP32 devolve um número qualquer: descarta
            boolean hasSoil = CommandsController.has(plant, "has_soil_sensor");
            boolean hasLight = CommandsController.has(plant, "has_light_sensor");
            Double moisturePct = hasSoil ? JsonUtil.asDouble(p.get("moisture_pct")) : null;
            boolean pumpActive = JsonUtil.asBool(p.get("pump_active"));
            long plantId = JsonUtil.asLong(plant.get("id"));
            // cada planta pode ter seu próprio sensor de luz; sem ele vale o do dispositivo
            Double plantLightPct = p.containsKey("light_pct") ? JsonUtil.asDouble(p.get("light_pct")) : lightPct;
            if (!hasLight) plantLightPct = null;
            boolean lampOn = JsonUtil.asBool(p.get("lamp_on"));

            Database.update(
                "INSERT INTO readings (plant_id, moisture_pct, temp_c, humidity_pct, light_pct, pump_active, soil_raw, light_raw, lamp_on) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                plantId, moisturePct, tempC, humidityPct, plantLightPct, pumpActive ? 1 : 0,
                hasSoil ? JsonUtil.asInt(p.get("soil_raw")) : null, hasLight ? JsonUtil.asInt(p.get("light_raw")) : null, lampOn ? 1 : 0);

            Map<String, Object> readingPayload = new HashMap<>();
            readingPayload.put("plant_id", plantId);
            readingPayload.put("moisture_pct", moisturePct);
            readingPayload.put("temp_c", tempC);
            readingPayload.put("humidity_pct", humidityPct);
            readingPayload.put("light_pct", plantLightPct);
            readingPayload.put("lamp_on", lampOn);
            readingPayload.put("pump_active", pumpActive);
            readingPayload.put("ts", JsonUtil.nowIso());
            SocketHub.broadcast("reading:new", readingPayload);

            // firmware antigo não manda o campo: não mexe no estado
            if (p.containsKey("water_lockout")) {
                updateLockout(plant, JsonUtil.asBool(p.get("water_lockout")));
            }
        }

        if (body.get("waterings") instanceof List) {
            for (Map<String, Object> w : (List<Map<String, Object>>) body.get("waterings")) {
                saveWatering(deviceId, w);
            }
        }

        ctx.status(201).json(Map.of("ok", true));
    }

    // O dispositivo só esvazia a fila de regas depois de um 201, então a mesma rega pode
    // chegar duas vezes (resposta perdida); o uid garante que ela seja gravada uma vez só.
    /** Leituras que o ESP32 guardou enquanto não alcançava este servidor. */
    @SuppressWarnings("unchecked")
    private static void handleHistory(Context ctx) {
        Map<String, Object> body = ctx.bodyAsClass(Map.class);
        if (!(body.get("device_id") instanceof String deviceId) || !(body.get("samples") instanceof List)) {
            ctx.status(400).json(Map.of("error", "device_id e samples[] são obrigatórios"));
            return;
        }
        for (Map<String, Object> sample : (List<Map<String, Object>>) body.get("samples")) {
            Integer age = JsonUtil.asInt(sample.get("age_s"));
            if (age == null || age < 0 || !(sample.get("plants") instanceof List)) continue;
            String ago = "-" + age + " seconds";
            for (Map<String, Object> p : (List<Map<String, Object>>) sample.get("plants")) {
                Map<String, Object> plant = Database.queryOne(
                    "SELECT * FROM plants WHERE device_id = ? AND channel = ?", deviceId, JsonUtil.asInt(p.get("channel")));
                if (plant == null) continue;
                Double moisture = CommandsController.has(plant, "has_soil_sensor") ? JsonUtil.asDouble(p.get("moisture_pct")) : null;
                Double light = CommandsController.has(plant, "has_light_sensor") ? JsonUtil.asDouble(p.get("light_pct")) : null;
                if (moisture == null && light == null) continue;
                // reenvio de um lote que já tinha chegado: as amostras são de 10 em 10 min
                Database.update(
                    "INSERT INTO readings (plant_id, moisture_pct, light_pct, ts) SELECT ?, ?, ?, datetime('now', ?) " +
                    "WHERE NOT EXISTS (SELECT 1 FROM readings WHERE plant_id = ? " +
                    "AND ts BETWEEN datetime('now', ?, '-120 seconds') AND datetime('now', ?, '+120 seconds'))",
                    plant.get("id"), moisture, light, ago, plant.get("id"), ago, ago);
            }
        }
        ctx.status(201).json(Map.of("ok", true));
    }

    private static void saveWatering(String deviceId, Map<String, Object> w) {
        Integer channel = JsonUtil.asInt(w.get("channel"));
        if (channel == null || !(w.get("uid") instanceof String uid)) return;
        Map<String, Object> plant = Database.queryOne(
            "SELECT id FROM plants WHERE device_id = ? AND channel = ?", deviceId, channel);
        if (plant == null) return;
        long plantId = JsonUtil.asLong(plant.get("id"));
        if (Database.queryOne("SELECT id FROM waterings WHERE plant_id = ? AND uid = ?", plantId, uid) != null) return;

        Integer age = JsonUtil.asInt(w.get("age_s"));
        String reason = "manual".equals(w.get("reason")) || "schedule".equals(w.get("reason")) ? (String) w.get("reason") : "auto";
        Database.update(
            "INSERT INTO waterings (plant_id, uid, reason, duration_s, moisture_before, moisture_after, ts) " +
            "VALUES (?, ?, ?, ?, ?, ?, datetime('now', ?))",
            plantId, uid, reason, JsonUtil.asDouble(w.get("duration_s")),
            JsonUtil.asDouble(w.get("moisture_before")), JsonUtil.asDouble(w.get("moisture_after")),
            "-" + Math.max(0, age == null ? 0 : age) + " seconds");
        SocketHub.broadcast("watering:new", Map.of("plant_id", plantId));
    }

    // Quem detecta que a umidade não sobe é o ESP32 (PUMP_MAX_FAILED_CYCLES regas sem efeito);
    // aqui só avisamos uma vez, quando a rega automática passa a ficar suspensa.
    private static void updateLockout(Map<String, Object> plant, boolean lockout) {
        boolean before = JsonUtil.asInt(plant.get("water_lockout")) == 1;
        if (before == lockout) return;
        long plantId = JsonUtil.asLong(plant.get("id"));
        Database.update("UPDATE plants SET water_lockout = ? WHERE id = ?", lockout ? 1 : 0, plantId);
        SocketHub.broadcast("plant:lockout", Map.of("plant_id", plantId, "water_lockout", lockout));
        if (!lockout) return;

        String plantName = (String) plant.get("name");
        String message = "A rega automática de \"" + plantName + "\" foi suspensa: a bomba ligou várias vezes e a umidade não subiu. "
            + "Verifique reservatório e mangueira e use \"Regar agora\" para reativar.";
        Database.update("INSERT INTO events (plant_id, type, message) VALUES (?, 'pump_ineffective', ?)", plantId, message);
        SocketHub.broadcast("event:new", Map.of("plant_id", plantId, "type", "pump_ineffective", "message", message));
        NotificationService.notifyAll("Atenção: " + plantName, message, Map.of("plant_id", plantId));
    }

    private static void handlePhoto(Context ctx) {
        UploadedFile file = ctx.uploadedFile("photo");
        String cameraId = firstNonNull(ctx.formParam("camera_id"), ctx.queryParam("camera_id"));
        String plantIdStr = firstNonNull(ctx.formParam("plant_id"), ctx.queryParam("plant_id"));

        if (cameraId == null || file == null) {
            ctx.status(400).json(Map.of("error", "camera_id e o arquivo \"photo\" são obrigatórios"));
            return;
        }
        if (file.size() > MAX_PHOTO_BYTES) {
            ctx.status(400).json(Map.of("error", "Erro no upload do arquivo: File too large"));
            return;
        }

        String filename = cameraId + "-" + System.currentTimeMillis() + "-" + JsonUtil.randomHex(4) + ".jpg";
        File dest = new File(Database.PHOTOS_DIR, filename);
        try (FileOutputStream out = new FileOutputStream(dest)) {
            file.content().transferTo(out);
        } catch (IOException e) {
            ctx.status(500).json(Map.of("error", "Erro ao salvar a imagem"));
            return;
        }

        ImageAnalysisService.Result result;
        try {
            result = ImageAnalysisService.analyzePhoto(dest.getPath());
        } catch (IOException e) {
            dest.delete();
            ctx.status(400).json(Map.of("error", "Não foi possível processar a imagem enviada (arquivo inválido ou corrompido)"));
            return;
        }

        Database.update(
            "INSERT INTO cameras (camera_id, last_seen) VALUES (?, datetime('now')) " +
            "ON CONFLICT(camera_id) DO UPDATE SET last_seen = datetime('now')", cameraId);

        Long plantId = plantIdStr != null ? Long.valueOf(plantIdStr) : null;
        if (plantId == null) {
            // Sem plant_id no firmware: usa a planta que o dashboard ligou a esta câmera.
            Map<String, Object> linked = Database.queryOne("SELECT id FROM plants WHERE camera_id = ? LIMIT 1", cameraId);
            if (linked != null) plantId = JsonUtil.asLong(linked.get("id"));
        }
        long photoId = Database.update(
            "INSERT INTO photos (camera_id, plant_id, filepath, health_score, health_label) VALUES (?, ?, ?, ?, ?)",
            cameraId, plantId, filename, result.healthScore(), result.healthLabel());

        Map<String, Object> payload = new HashMap<>();
        payload.put("id", photoId);
        payload.put("camera_id", cameraId);
        payload.put("plant_id", plantId);
        payload.put("url", "/photos/" + filename);
        payload.put("health_score", result.healthScore());
        payload.put("health_label", result.healthLabel());
        payload.put("ts", JsonUtil.nowIso());
        SocketHub.broadcast("photo:new", payload);

        if ("critico".equals(result.healthLabel())) {
            String plantName = null;
            if (plantId != null) {
                Map<String, Object> plantRow = Database.queryOne("SELECT name FROM plants WHERE id = ?", plantId);
                if (plantRow != null) plantName = (String) plantRow.get("name");
            }
            String message = "Foto da câmera \"" + cameraId + "\"" + (plantName != null ? " (" + plantName + ")" : "")
                + " indica possível problema de saúde da planta.";
            Database.update("INSERT INTO events (plant_id, type, message) VALUES (?, 'health_critical', ?)", plantId, message);

            Map<String, Object> eventPayload = new HashMap<>();
            eventPayload.put("plant_id", plantId);
            eventPayload.put("type", "health_critical");
            eventPayload.put("message", message);
            SocketHub.broadcast("event:new", eventPayload);

            Map<String, Object> data = new HashMap<>();
            data.put("plant_id", plantId);
            NotificationService.notifyAll("Possível problema na planta", message, data);
        }

        ctx.status(201).json(payload);
    }

    private static void touchDevice(String deviceId) {
        Database.update(
            "INSERT INTO devices (device_id, last_seen, offline_notified) VALUES (?, datetime('now'), 0) " +
            "ON CONFLICT(device_id) DO UPDATE SET last_seen = datetime('now'), offline_notified = 0",
            deviceId);
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }
}
