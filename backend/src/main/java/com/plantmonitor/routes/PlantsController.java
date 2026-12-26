package com.plantmonitor.routes;

import com.plantmonitor.db.Database;
import com.plantmonitor.util.JsonUtil;
import io.javalin.Javalin;
import io.javalin.http.Context;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Porte de routes/plants.js — CRUD de plantas para o dashboard. */
public class PlantsController {
    private static final int MAX_HISTORY_HOURS = 24 * 30; // 30 dias

    public static void register(Javalin app) {
        app.get("/api/equipment", PlantsController::equipment);
        app.get("/api/plants", PlantsController::list);
        app.post("/api/plants", PlantsController::create);
        app.patch("/api/plants/{id}", PlantsController::update);
        app.delete("/api/plants/{id}", PlantsController::delete);
        app.get("/api/plants/{id}/history", PlantsController::history);
        app.get("/api/plants/{id}/events", PlantsController::events);
        app.get("/api/plants/{id}/waterings", PlantsController::waterings);
        app.post("/api/plants/{id}/calibrate", PlantsController::calibrate);
    }

    /** Equipamentos que já falaram com o backend e ainda não estão ligados a nenhuma planta. */
    private static void equipment(Context ctx) {
        Map<String, Object> out = new HashMap<>();
        out.put("channels", Database.queryAll(
            "SELECT d.device_id, d.channel, d.moisture_pct, d.temp_c, d.humidity_pct, d.light_pct, d.last_seen " +
            "FROM detected_channels d WHERE NOT EXISTS " +
            "(SELECT 1 FROM plants p WHERE p.device_id = d.device_id AND p.channel = d.channel) " +
            "ORDER BY d.device_id, d.channel"));
        out.put("cameras", Database.queryAll(
            "SELECT c.camera_id, c.last_seen FROM cameras c WHERE NOT EXISTS " +
            "(SELECT 1 FROM plants p WHERE p.camera_id = c.camera_id) ORDER BY c.camera_id"));
        ctx.json(out);
    }

    private static void list(Context ctx) {
        CommandsController.expireManualLamps();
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

        Map<String, Object> row = new LinkedHashMap<>(DEFAULTS);
        row.putAll(readSettings(body));
        String invalid = validate(row, row.keySet());
        if (invalid != null) {
            ctx.status(400).json(Map.of("error", invalid));
            return;
        }
        row.put("name", name);
        row.put("species", body.get("species"));
        row.put("camera_id", body.get("camera_id") instanceof String c && !c.isBlank() ? c : null);
        row.put("device_id", deviceId);
        row.put("channel", channel);
        row.putAll(scheduleAnchor(row));

        long id;
        try {
            id = Database.update(
                "INSERT INTO plants (" + String.join(", ", row.keySet()) + ", lamp_mode_at) VALUES (" +
                "?, ".repeat(row.size()) + "datetime('now'))", row.values().toArray());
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
        Map<String, Object> updates = readSettings(body);
        for (String field : new String[]{"name", "species", "camera_id"}) {
            if (body.containsKey(field)) updates.put(field, body.get(field));
        }
        if (updates.isEmpty()) {
            ctx.status(400).json(Map.of("error", "Nenhum campo válido para atualizar"));
            return;
        }

        // o formulário manda tudo: só o que mudou de fato conta (não reinicia horários à toa)
        updates.entrySet().removeIf(e -> Objects.equals(e.getValue(), plant.get(e.getKey())));
        if (updates.isEmpty()) {
            ctx.json(plant);
            return;
        }
        Map<String, Object> merged = new HashMap<>(plant);
        merged.putAll(updates);
        String invalid = validate(merged, updates.keySet());
        if (invalid != null) {
            ctx.status(400).json(Map.of("error", invalid));
            return;
        }
        if (updates.keySet().stream().anyMatch(SCHEDULE_FIELDS::contains)) updates.putAll(scheduleAnchor(merged));
        if ("on".equals(updates.get("lamp_mode"))) updates.put("lamp_return_mode", plant.get("lamp_mode"));

        StringBuilder setClause = new StringBuilder();
        Object[] params = new Object[updates.size() + 1];
        int i = 0;
        for (Map.Entry<String, Object> entry : updates.entrySet()) {
            if (i > 0) setClause.append(", ");
            setClause.append(entry.getKey()).append(" = ?");
            params[i++] = entry.getValue();
        }
        params[i] = id;

        if (updates.containsKey("lamp_mode")) setClause.append(", lamp_mode_at = datetime('now')");
        Database.update("UPDATE plants SET " + setClause + " WHERE id = ?", params);
        CommandsController.requestConfigRefresh(plant);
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

    /** O que cada vaso tem e precisa; vale para POST e PATCH. */
    private static final Map<String, Object> DEFAULTS = new LinkedHashMap<>();
    static {
        DEFAULTS.put("has_soil_sensor", 1);
        DEFAULTS.put("has_pump", 1);
        DEFAULTS.put("has_light_sensor", 1);
        DEFAULTS.put("has_lamp", 0);
        DEFAULTS.put("has_camera", 1);
        DEFAULTS.put("moisture_min", 30);
        DEFAULTS.put("moisture_max", 70);
        DEFAULTS.put("water_mode", "moisture");
        DEFAULTS.put("water_time_min", 480);
        DEFAULTS.put("water_time2_min", null);
        DEFAULTS.put("water_every_days", 1);
        DEFAULTS.put("water_seconds", 5);
        DEFAULTS.put("light_min", 40);
        DEFAULTS.put("light_start_min", 420);
        DEFAULTS.put("light_end_min", 1140);
        DEFAULTS.put("lamp_mode", "off");
    }
    private static final Set<String> SCHEDULE_FIELDS = Set.of("water_mode", "water_time_min", "water_time2_min", "water_every_days");
    private static final Set<String> WATER_MODES = Set.of("moisture", "schedule", "manual");
    private static final Set<String> LAMP_MODES = Set.of("auto", "schedule", "on", "off");

    private static Map<String, Object> readSettings(Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        // nome antigo do campo, de quando só existia ligar/desligar
        if (body.get("auto_water") instanceof Boolean auto) out.put("water_mode", auto ? "moisture" : "manual");
        for (String field : DEFAULTS.keySet()) {
            if (!body.containsKey(field)) continue;
            Object value = body.get(field);
            out.put(field, value instanceof Boolean flag ? (Object) (flag ? 1 : 0) : value);
        }
        return out;
    }

    /**
     * A programação vale a partir de agora: um horário que já passou hoje não dispara ao salvar,
     * e a contagem de "a cada N dias" começa no próximo dia em que ainda há horário por vir.
     */
    private static Map<String, Object> scheduleAnchor(Map<String, Object> n) {
        long now = CommandsController.localMinutes();
        Integer second = JsonUtil.asInt(n.get("water_time2_min"));
        int last = Math.max(JsonUtil.asInt(n.get("water_time_min")), second == null ? -1 : second);
        return Map.of("water_since", now, "water_start_day", now / 1440 + (last >= now % 1440 ? 0 : 1));
    }

    private static boolean inRange(Object value, int min, int max) {
        return value instanceof Integer n && n >= min && n <= max;
    }

    /**
     * Mensagem de erro, ou null se faz sentido (o firmware confia nestes valores). As faixas só são
     * conferidas quando mudam: uma planta antiga com faixa inválida ainda pode ser ajustada.
     */
    private static String validate(Map<String, Object> n, Set<String> changed) {
        for (String field : DEFAULTS.keySet()) {
            if (field.startsWith("has_") && !inRange(n.get(field), 0, 1)) return field + " precisa ser true ou false";
        }
        if (changed.contains("moisture_min") || changed.contains("moisture_max")) {
            if (!inRange(n.get("moisture_min"), 0, 100) || !inRange(n.get("moisture_max"), 0, 100)
                || (Integer) n.get("moisture_min") >= (Integer) n.get("moisture_max"))
                return "A umidade mínima precisa ser menor que a máxima, entre 0 e 100";
        }
        if (!inRange(n.get("light_min"), 0, 100)) return "A luz mínima precisa ficar entre 0 e 100";
        if (!inRange(n.get("light_start_min"), 0, 1439) || !inRange(n.get("light_end_min"), 1, 1440)
            || (Integer) n.get("light_start_min") >= (Integer) n.get("light_end_min"))
            return "O horário de acender a lâmpada precisa ser antes do de apagar, no mesmo dia";
        if (!inRange(n.get("water_time_min"), 0, 1439)
            || (n.get("water_time2_min") != null && !inRange(n.get("water_time2_min"), 0, 1439)))
            return "Horário de rega inválido";
        if (!inRange(n.get("water_every_days"), 1, 60)) return "O intervalo entre regas precisa ser de 1 a 60 dias";
        if (!inRange(n.get("water_seconds"), 1, 60)) return "A duração da rega precisa ser de 1 a 60 segundos";
        if (!WATER_MODES.contains(String.valueOf(n.get("water_mode")))) return "water_mode precisa ser moisture, schedule ou manual";
        if (!LAMP_MODES.contains(String.valueOf(n.get("lamp_mode")))) return "lamp_mode precisa ser auto, schedule, on ou off";
        if (CommandsController.has(n, "has_pump") && "moisture".equals(n.get("water_mode")) && !CommandsController.has(n, "has_soil_sensor"))
            return "A rega por umidade precisa do sensor de umidade no vaso";
        if (CommandsController.has(n, "has_lamp") && "auto".equals(n.get("lamp_mode")) && !CommandsController.has(n, "has_light_sensor"))
            return "Acender quando falta luz precisa do sensor de luz no vaso";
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
