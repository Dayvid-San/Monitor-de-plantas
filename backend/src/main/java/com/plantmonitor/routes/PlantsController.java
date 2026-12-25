package com.plantmonitor.routes;

import com.plantmonitor.db.Database;
import com.plantmonitor.util.JsonUtil;
import io.javalin.Javalin;
import io.javalin.http.Context;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Porte de routes/plants.js — CRUD de plantas para o dashboard. */
public class PlantsController {
    private static final int MAX_HISTORY_HOURS = 24 * 30; // 30 dias

    public static void register(Javalin app) {
        app.get("/api/plants", PlantsController::list);
        app.post("/api/plants", PlantsController::create);
        app.patch("/api/plants/{id}", PlantsController::update);
        app.delete("/api/plants/{id}", PlantsController::delete);
        app.get("/api/plants/{id}/history", PlantsController::history);
        app.get("/api/plants/{id}/events", PlantsController::events);
        app.get("/api/plants/{id}/waterings", PlantsController::waterings);
        app.post("/api/plants/{id}/calibrate", PlantsController::calibrate);
    }

    private static void list(Context ctx) {
        List<Map<String, Object>> plants = Database.queryAll("SELECT * FROM plants ORDER BY name");
        for (Map<String, Object> plant : plants) {
            long id = JsonUtil.asLong(plant.get("id"));
            plant.put("latest_reading", Database.queryOne(
                "SELECT * FROM readings WHERE plant_id = ? ORDER BY ts DESC LIMIT 1", id));
            plant.put("latest_photo", Database.queryOne(
                "SELECT * FROM photos WHERE plant_id = ? ORDER BY ts DESC LIMIT 1", id));
        }
        ctx.json(plants);
    }

    @SuppressWarnings("unchecked")
    private static void create(Context ctx) {
        Map<String, Object> body = ctx.bodyAsClass(Map.class);
        String name = (String) body.get("name");
        String deviceId = (String) body.get("device_id");
        Integer channel = JsonUtil.asInt(body.get("channel"));

        if (name == null || deviceId == null || channel == null) {
            ctx.status(400).json(Map.of("error", "name, device_id e channel são obrigatórios"));
            return;
        }

        String species = (String) body.get("species");
        int moistureMin = body.get("moisture_min") != null ? JsonUtil.asInt(body.get("moisture_min")) : 30;
        int moistureMax = body.get("moisture_max") != null ? JsonUtil.asInt(body.get("moisture_max")) : 70;
        boolean autoWater = body.get("auto_water") == null || JsonUtil.asBool(body.get("auto_water"));

        Map<String, Object> needs = new HashMap<>(DEFAULT_LIGHT);
        needs.put("moisture_min", moistureMin);
        needs.put("moisture_max", moistureMax);
        for (String field : DEFAULT_LIGHT.keySet()) {
            if (body.get(field) != null) needs.put(field, body.get(field));
        }
        String invalid = validateNeeds(needs);
        if (invalid != null) {
            ctx.status(400).json(Map.of("error", invalid));
            return;
        }
        boolean autoLight = JsonUtil.asBool(body.get("auto_light"));

        long id;
        try {
            id = Database.update(
                "INSERT INTO plants (name, species, device_id, channel, moisture_min, moisture_max, auto_water, " +
                "light_min, light_start_min, light_end_min, auto_light) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                name, species, deviceId, channel, moistureMin, moistureMax, autoWater ? 1 : 0,
                needs.get("light_min"), needs.get("light_start_min"), needs.get("light_end_min"), autoLight ? 1 : 0);
        } catch (Database.DbException e) {
            if ("SQLITE_CONSTRAINT_UNIQUE".equals(e.sqliteErrorCode)) {
                ctx.status(409).json(Map.of("error", "Já existe uma planta cadastrada em \"" + deviceId + "\" canal " + channel));
                return;
            }
            throw e;
        }

        ctx.status(201).json(Database.queryOne("SELECT * FROM plants WHERE id = ?", id));
    }

    @SuppressWarnings("unchecked")
    private static void update(Context ctx) {
        long id = Long.parseLong(ctx.pathParam("id"));
        Map<String, Object> plant = Database.queryOne("SELECT * FROM plants WHERE id = ?", id);
        if (plant == null) {
            ctx.status(404).json(Map.of("error", "Planta não encontrada"));
            return;
        }

        Map<String, Object> body = ctx.bodyAsClass(Map.class);
        Map<String, Object> updates = new HashMap<>();
        for (String field : new String[]{"name", "species", "moisture_min", "moisture_max", "auto_water",
                "light_min", "light_start_min", "light_end_min", "auto_light"}) {
            if (body.containsKey(field)) {
                Object value = body.get(field);
                updates.put(field, field.startsWith("auto_") ? (JsonUtil.asBool(value) ? 1 : 0) : value);
            }
        }
        if (updates.isEmpty()) {
            ctx.status(400).json(Map.of("error", "Nenhum campo válido para atualizar"));
            return;
        }

        Map<String, Object> needs = new HashMap<>(plant);
        needs.putAll(updates);
        // só quando a faixa muda: planta antiga com faixa inválida ainda pode ser renomeada ou desligada
        boolean needsChanged = updates.keySet().stream().anyMatch(f -> f.startsWith("moisture_") || f.startsWith("light_"));
        String invalid = needsChanged ? validateNeeds(needs) : null;
        if (invalid != null) {
            ctx.status(400).json(Map.of("error", invalid));
            return;
        }

        StringBuilder setClause = new StringBuilder();
        Object[] params = new Object[updates.size() + 1];
        int i = 0;
        for (Map.Entry<String, Object> entry : updates.entrySet()) {
            if (i > 0) setClause.append(", ");
            setClause.append(entry.getKey()).append(" = ?");
            params[i++] = entry.getValue();
        }
        params[i] = id;

        Database.update("UPDATE plants SET " + setClause + " WHERE id = ?", params);
        ctx.json(Database.queryOne("SELECT * FROM plants WHERE id = ?", id));
    }

    private static void delete(Context ctx) {
        long id = Long.parseLong(ctx.pathParam("id"));
        Database.update("DELETE FROM plants WHERE id = ?", id);
        ctx.status(204);
    }

    private static void history(Context ctx) {
        long id = Long.parseLong(ctx.pathParam("id"));
        Double requested = ctx.queryParam("hours") != null ? tryParseDouble(ctx.queryParam("hours")) : null;
        double hours = (requested != null && requested > 0) ? requested : 48;
        hours = Math.min(Math.max(hours, 1), MAX_HISTORY_HOURS);

        List<Map<String, Object>> readings = Database.queryAll(
            "SELECT moisture_pct, temp_c, humidity_pct, light_pct, pump_active, lamp_on, ts FROM readings " +
            "WHERE plant_id = ? AND datetime(ts) >= datetime('now', ?) ORDER BY ts ASC",
            id, "-" + hours + " hours");
        ctx.json(readings);
    }

    private static void events(Context ctx) {
        long id = Long.parseLong(ctx.pathParam("id"));
        ctx.json(Database.queryAll("SELECT * FROM events WHERE plant_id = ? ORDER BY ts DESC LIMIT 50", id));
    }

    // moisture_later: a água leva alguns minutos para se espalhar, então a resposta da terra
    // é a primeira leitura entre 10 e 60 min depois da rega (null enquanto não existir).
    private static void waterings(Context ctx) {
        long id = Long.parseLong(ctx.pathParam("id"));
        ctx.json(Database.queryAll(
            "SELECT w.id, w.reason, w.duration_s, w.moisture_before, w.moisture_after, w.ts, " +
            "(SELECT r.moisture_pct FROM readings r WHERE r.plant_id = w.plant_id AND r.moisture_pct IS NOT NULL " +
            " AND r.ts BETWEEN datetime(w.ts, '+10 minutes') AND datetime(w.ts, '+60 minutes') ORDER BY r.ts LIMIT 1) AS moisture_later " +
            "FROM waterings w WHERE w.plant_id = ? ORDER BY w.ts DESC, w.id DESC LIMIT 50", id));
    }

    /** Ponto de calibração -> {coluna gravada em plants, leitura bruta usada, coluna do ponto oposto}. */
    private static final Map<String, String[]> CALIBRATION_POINTS = Map.of(
        "dry", new String[]{"soil_raw_dry", "soil_raw", "soil_raw_wet"},
        "wet", new String[]{"soil_raw_wet", "soil_raw", "soil_raw_dry"},
        "dark", new String[]{"light_raw_dark", "light_raw", "light_raw_bright"},
        "bright", new String[]{"light_raw_bright", "light_raw", "light_raw_dark"});
    private static final int MIN_CALIBRATION_SPAN = 200; // de 4095; menos que isso a % vira ruído

    // Grava a última leitura bruta do sensor como um dos extremos (0% ou 100%) desta planta.
    @SuppressWarnings("unchecked")
    private static void calibrate(Context ctx) {
        long id = Long.parseLong(ctx.pathParam("id"));
        Map<String, Object> plant = Database.queryOne("SELECT * FROM plants WHERE id = ?", id);
        if (plant == null) {
            ctx.status(404).json(Map.of("error", "Planta não encontrada"));
            return;
        }
        Object point = ctx.bodyAsClass(Map.class).get("point");
        String[] cols = point instanceof String ? CALIBRATION_POINTS.get(point) : null;
        if (cols == null) {
            ctx.status(400).json(Map.of("error", "point precisa ser dry, wet, dark ou bright"));
            return;
        }

        Map<String, Object> reading = Database.queryOne(
            "SELECT " + cols[1] + " AS raw FROM readings WHERE plant_id = ? AND " + cols[1] + " IS NOT NULL " +
            "AND datetime(ts) >= datetime('now', '-3 minutes') ORDER BY ts DESC, id DESC LIMIT 1", id);
        if (reading == null) {
            ctx.status(409).json(Map.of("error", "Sem leitura recente deste sensor. Confira se o ESP32 está ligado e com o firmware atualizado."));
            return;
        }
        int raw = JsonUtil.asInt(reading.get("raw"));
        Integer opposite = JsonUtil.asInt(plant.get(cols[2]));
        if (opposite != null && Math.abs(raw - opposite) < MIN_CALIBRATION_SPAN) {
            ctx.status(409).json(Map.of("error", "A leitura está quase igual à do outro ponto. Espere a próxima leitura e confira o sensor."));
            return;
        }
        Database.update("UPDATE plants SET " + cols[0] + " = ? WHERE id = ?", raw, id);
        ctx.json(Database.queryOne("SELECT * FROM plants WHERE id = ?", id));
    }

    private static final Map<String, Object> DEFAULT_LIGHT =
        Map.of("light_min", 40, "light_start_min", 420, "light_end_min", 1140);

    /** Mensagem de erro, ou null se as faixas fazem sentido (o firmware confia nelas). */
    private static String validateNeeds(Map<String, Object> n) {
        for (String f : new String[]{"moisture_min", "moisture_max", "light_min", "light_start_min", "light_end_min"}) {
            if (!(n.get(f) instanceof Integer)) return f + " precisa ser um número inteiro";
        }
        int min = (Integer) n.get("moisture_min"), max = (Integer) n.get("moisture_max");
        int light = (Integer) n.get("light_min");
        int start = (Integer) n.get("light_start_min"), end = (Integer) n.get("light_end_min");
        if (min < 0 || max > 100 || min >= max) return "A umidade mínima precisa ser menor que a máxima, entre 0 e 100";
        if (light < 0 || light > 100) return "A luz mínima precisa ficar entre 0 e 100";
        if (start < 0 || end > 24 * 60 || start >= end) return "O horário de acender a lâmpada precisa ser antes do de apagar, no mesmo dia";
        return null;
    }

    private static Double tryParseDouble(String s) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
