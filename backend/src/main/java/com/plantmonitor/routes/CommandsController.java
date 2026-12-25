package com.plantmonitor.routes;

import com.plantmonitor.db.Database;
import com.plantmonitor.util.JsonUtil;
import com.plantmonitor.ws.SocketHub;
import io.javalin.Javalin;
import io.javalin.http.Context;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Porte de routes/commands.js — canal de comandos/config entre dashboard e dispositivos. */
public class CommandsController {

    public static void register(Javalin app) {
        app.post("/api/plants/{id}/water-now", CommandsController::waterNow);
        app.get("/api/devices/{deviceId}/commands", CommandsController::commands);
        app.get("/api/devices/{deviceId}/config", CommandsController::config);
    }

    private static void waterNow(Context ctx) {
        long id = Long.parseLong(ctx.pathParam("id"));
        Map<String, Object> plant = Database.queryOne("SELECT * FROM plants WHERE id = ?", id);
        if (plant == null) {
            ctx.status(404).json(Map.of("error", "Planta não encontrada"));
            return;
        }

        if (!has(plant, "has_pump")) {
            ctx.status(409).json(Map.of("error", "Este vaso não tem bomba"));
            return;
        }

        Database.update("INSERT INTO commands (device_id, channel, action) VALUES (?, ?, 'water_now')",
            plant.get("device_id"), plant.get("channel"));
        Database.update("INSERT INTO events (plant_id, type, message) VALUES (?, 'manual_water_requested', ?)",
            id, "Rega manual solicitada para \"" + plant.get("name") + "\"");

        ctx.status(202).json(Map.of("queued", true));
    }

    private static void commands(Context ctx) {
        String deviceId = ctx.pathParam("deviceId");
        // ESP32 sem contato: regar horas depois do toque no botão seria uma surpresa
        Database.update("UPDATE commands SET consumed = 1 WHERE device_id = ? AND consumed = 0 AND action = 'water_now' " +
            "AND created_at < datetime('now', ?)", deviceId, "-" + WATER_NOW_EXPIRES_MINUTES + " minutes");
        List<Map<String, Object>> pending = Database.queryAll(
            "SELECT id, channel, action FROM commands WHERE device_id = ? AND consumed = 0 ORDER BY id ASC", deviceId);

        if (!pending.isEmpty()) {
            for (Map<String, Object> c : pending) {
                Database.update("UPDATE commands SET consumed = 1 WHERE id = ?", c.get("id"));
            }
        }

        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> c : pending) {
            response.add(Map.of("channel", c.get("channel"), "action", c.get("action")));
        }
        ctx.json(response);
    }

    static final int WATER_NOW_EXPIRES_MINUTES = 5;

    /** Horas que a lâmpada fica acesa na mão antes de voltar ao modo anterior (planta também precisa de escuro). */
    static final int MANUAL_LAMP_HOURS = 12; // igual a LAMP_MANUAL_MAX_SEC no firmware

    static void expireManualLamps() {
        for (Map<String, Object> p : Database.queryAll(
                "SELECT id, lamp_return_mode, has_light_sensor FROM plants WHERE lamp_mode = 'on' AND lamp_mode_at <= datetime('now', ?)",
                "-" + MANUAL_LAMP_HOURS + " hours")) {
            String mode = lampReturnMode(p);
            Database.update("UPDATE plants SET lamp_mode = ?, lamp_mode_at = datetime('now') WHERE id = ?", mode, p.get("id"));
            SocketHub.broadcast("plant:lamp-mode", Map.of("plant_id", p.get("id"), "lamp_mode", mode));
        }
    }

    // o sensor de luz pode ter sido retirado do vaso enquanto a lâmpada estava na mão
    private static String lampReturnMode(Map<String, Object> plant) {
        String mode = (String) plant.get("lamp_return_mode");
        return "auto".equals(mode) && !has(plant, "has_light_sensor") ? "off" : mode;
    }

    static boolean has(Map<String, Object> plant, String equipment) {
        return JsonUtil.asInt(plant.get(equipment)) == 1;
    }

    /**
     * Pede ao ESP32 que busque a config já no próximo poll de comandos (~8 s), em vez de
     * esperar o ciclo de leitura. Um pedido pendente por dispositivo basta.
     */
    static void requestConfigRefresh(Map<String, Object> plant) {
        Object deviceId = plant.get("device_id");
        if (Database.queryOne("SELECT id FROM commands WHERE device_id = ? AND consumed = 0 AND action = 'refresh_config'", deviceId) == null) {
            Database.update("INSERT INTO commands (device_id, channel, action) VALUES (?, ?, 'refresh_config')",
                deviceId, plant.get("channel"));
        }
    }

    /** Hora local em minutos desde 1970-01-01 00:00 local (dia = valor / 1440). */
    static long localMinutes() {
        LocalDateTime now = LocalDateTime.now();
        return now.toLocalDate().toEpochDay() * 1440 + now.toLocalTime().toSecondOfDay() / 60;
    }

    private static void config(Context ctx) {
        String deviceId = ctx.pathParam("deviceId");
        expireManualLamps();
        List<Map<String, Object>> rows = Database.queryAll(
            "SELECT channel, name, moisture_min, moisture_max, has_soil_sensor, has_light_sensor, has_pump, has_lamp, " +
            "water_mode, water_time_min, water_time2_min, water_every_days, water_seconds, water_since, water_start_day, " +
            "light_min, light_start_min, light_end_min, lamp_mode, lamp_return_mode, " +
            "soil_raw_dry, soil_raw_wet, light_raw_dark, light_raw_bright FROM plants WHERE device_id = ? ORDER BY channel",
            deviceId);

        // O ESP32 não tem relógio próprio: a hora local do servidor vai junto da config
        // (fuso do sistema ou da env TZ) para ele cumprir os horários de rega e de luz.
        long now = localMinutes();

        List<Map<String, Object>> response = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : row.entrySet()) {
                // o que está vazio (calibração não feita, segundo horário) não é enviado
                if (e.getValue() != null) item.put(e.getKey(), e.getValue());
            }
            // sem o equipamento no vaso, o ESP32 nunca aciona o relé por conta própria
            String waterMode = has(row, "has_pump") ? (String) row.get("water_mode") : "manual";
            boolean lamp = has(row, "has_lamp");
            item.put("water_mode", waterMode);
            item.put("auto_water", "moisture".equals(waterMode)); // firmware antigo só conhece este campo
            item.put("lamp_mode", lamp ? row.get("lamp_mode") : "off");
            item.put("lamp_return_mode", lamp ? lampReturnMode(row) : "off");
            item.put("has_soil_sensor", has(row, "has_soil_sensor"));
            item.put("has_light_sensor", has(row, "has_light_sensor"));
            item.put("has_pump", has(row, "has_pump"));
            item.put("has_lamp", lamp);
            item.put("now_local_min", now);
            response.add(item);
        }
        ctx.json(response);
    }
}
