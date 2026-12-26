package com.plantmonitor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Porte de scripts/simulate-device.js — simula um ESP32 real: cadastra (se
 * preciso) duas plantas de teste e passa a enviar leituras periódicas +
 * responder a comandos de rega manual. Uso: java -jar app.jar simulate
 * (com o backend já rodando em outro terminal).
 */
public class Simulator {
    private static final String BASE_URL = System.getenv().getOrDefault("BASE_URL", "http://localhost:3000");
    private static final String DEVICE_ID = "esp32-sim-1";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HttpClient client = HttpClient.newHttpClient();
    private static final ObjectMapper mapper = new ObjectMapper();

    private static class ChannelState {
        final int channel;
        final String name;
        final String species;
        double moisture;
        boolean justWatered;
        boolean lampOn;
        // valores da config do backend, como no firmware; atualizados a cada leitura
        int moistureMin = 30, moistureMax = 65, lightMin = 40;
        String waterMode = "moisture";
        boolean hasPump = true;
        String lampMode = "off";

        ChannelState(int channel, String name, String species, double moisture) {
            this.channel = channel;
            this.name = name;
            this.species = species;
            this.moisture = moisture;
            this.hasPump = channel == 0;
        }
    }

    private static final String BOOT_ID = Long.toHexString(System.currentTimeMillis());
    private static final List<Map<String, Object>> pendingWaterings = new ArrayList<>();
    private static int wateringSeq;
    private static double dayPhase; // um "dia" de luz natural dura 40 leituras

    private static final List<ChannelState> channels = List.of(
        new ChannelState(0, "Samambaia (simulada)", "Nephrolepis exaltata", 55),
        new ChannelState(1, "Jiboia (simulada)", "Epipremnum aureum", 40)
    );

    public static void run() throws Exception {
        System.out.println("Simulando dispositivo \"" + DEVICE_ID + "\" contra " + BASE_URL);
        ensurePlantsExist();

        ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        executor.scheduleAtFixedRate(Simulator::safeTick, 3, 3, TimeUnit.SECONDS);
        executor.scheduleAtFixedRate(Simulator::safeSendReadings, 0, 5, TimeUnit.SECONDS);

        new java.util.concurrent.CountDownLatch(1).await();
    }

    private static void safeTick() {
        try {
            tick();
        } catch (Exception e) {
            System.err.println("Erro no poll de comandos: " + e.getMessage());
        }
    }

    private static void safeSendReadings() {
        try {
            sendReadings();
        } catch (Exception e) {
            System.err.println("Erro ao enviar leitura: " + e.getMessage());
        }
    }

    private static void ensurePlantsExist() throws Exception {
        JsonNode existing = apiGet("/api/plants");
        for (ChannelState ch : channels) {
            boolean found = false;
            for (JsonNode p : existing) {
                if (DEVICE_ID.equals(p.path("device_id").asText())
                    && p.path("channel").asInt() == ch.channel) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                System.out.println("Criando planta de teste \"" + ch.name + "\" (canal " + ch.channel + ")...");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("name", ch.name);
                body.put("species", ch.species);
                body.put("device_id", DEVICE_ID);
                body.put("channel", ch.channel);
                body.put("moisture_min", 30);
                body.put("moisture_max", 65);
                // um vaso completo e um só com sensores, para ver os dois jeitos no painel
                body.put("has_pump", ch.hasPump);
                body.put("has_lamp", ch.hasPump);
                body.put("has_camera", false);
                body.put("lamp_mode", ch.hasPump ? "auto" : "off");
                apiPost("/api/plants", body);
            }
        }
    }

    private static void tick() throws Exception {
        JsonNode commands = apiGet("/api/devices/" + DEVICE_ID + "/commands");
        for (JsonNode cmd : commands) {
            if ("water_now".equals(cmd.path("action").asText())) {
                int channel = cmd.path("channel").asInt();
                for (ChannelState ch : channels) {
                    if (ch.channel == channel) {
                        System.out.println("[comando] Regando manualmente canal " + ch.channel + " (" + ch.name + ")");
                        water(ch, "manual");
                    }
                }
            }
        }
    }

    private static synchronized void water(ChannelState ch, String reason) {
        double before = ch.moisture;
        ch.moisture = Math.min(ch.moistureMax, before + 25);
        ch.justWatered = true;
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("uid", BOOT_ID + "-" + wateringSeq++);
        w.put("channel", ch.channel);
        w.put("reason", reason);
        w.put("duration_s", (int) Math.max(1, Math.round((ch.moisture - before) / 3)));
        w.put("moisture_before", Math.round(before));
        w.put("moisture_after", Math.round(ch.moisture));
        w.put("age_s", 0);
        pendingWaterings.add(w);
    }

    private static void refreshConfig() throws Exception {
        for (JsonNode c : apiGet("/api/devices/" + DEVICE_ID + "/config")) {
            for (ChannelState ch : channels) {
                if (ch.channel != c.path("channel").asInt()) continue;
                ch.moistureMin = c.path("moisture_min").asInt();
                ch.moistureMax = c.path("moisture_max").asInt();
                ch.waterMode = c.path("water_mode").asText();
                ch.lampMode = c.path("lamp_mode").asText();
                ch.lightMin = c.path("light_min").asInt();
            }
        }
    }

    private static synchronized void sendReadings() throws Exception {
        refreshConfig();
        dayPhase += 2 * Math.PI / 40;
        double naturalLight = Math.max(0, 80 * Math.sin(dayPhase));
        List<Map<String, Object>> plants = new ArrayList<>();
        for (ChannelState ch : channels) {
            ch.moisture = jitter(ch.moisture - 0.6, 1.5);
            if ("moisture".equals(ch.waterMode) && ch.moisture < ch.moistureMin) water(ch, "auto");
            if (!ch.hasPump && ch.moisture < ch.moistureMin - 5) ch.moisture = ch.moistureMax; // alguém regou com o regador
            ch.moisture = Math.max(5, Math.min(95, ch.moisture));
            // ignora os horários de rega e de lâmpada: o "dia" simulado não acompanha o relógio
            ch.lampOn = "on".equals(ch.lampMode) || "schedule".equals(ch.lampMode) || ("auto".equals(ch.lampMode) && naturalLight < ch.lightMin);
            double light = Math.min(100, naturalLight + (ch.lampOn ? 50 : 0));
            boolean reportedPumpActive = ch.justWatered;
            ch.justWatered = false;

            Map<String, Object> plantPayload = new LinkedHashMap<>();
            plantPayload.put("channel", ch.channel);
            plantPayload.put("moisture_pct", Math.round(ch.moisture * 10) / 10.0);
            plantPayload.put("pump_active", reportedPumpActive);
            plantPayload.put("soil_raw", (int) (2800 - 16 * ch.moisture));
            plantPayload.put("light_pct", Math.round(light));
            plantPayload.put("light_raw", (int) (light * 40.95));
            plantPayload.put("lamp_on", ch.lampOn);
            plantPayload.put("water_lockout", false);
            plants.add(plantPayload);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("device_id", DEVICE_ID);
        payload.put("temp_c", Math.round(jitter(23, 1.5) * 10) / 10.0);
        payload.put("humidity_pct", Math.round(jitter(55, 5)));
        payload.put("plants", plants);
        payload.put("waterings", pendingWaterings);

        apiPost("/api/ingest/sensors", payload);
        pendingWaterings.clear();

        StringBuilder log = new StringBuilder();
        for (Map<String, Object> p : plants) {
            if (log.length() > 0) log.append(" | ");
            log.append("canal ").append(p.get("channel")).append(": ").append(p.get("moisture_pct")).append("%");
            if ((Boolean) p.get("pump_active")) log.append(" (bombeando)");
        }
        System.out.println("[leitura] " + log);
    }

    private static double jitter(double value, double amount) {
        return value + (RANDOM.nextDouble() * 2 - 1) * amount;
    }

    private static JsonNode apiGet(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(BASE_URL + path)).GET().build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) throw new RuntimeException(path + " -> HTTP " + resp.statusCode());
        return mapper.readTree(resp.body());
    }

    private static JsonNode apiPost(String path, Object body) throws Exception {
        String json = mapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder(URI.create(BASE_URL + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) throw new RuntimeException(path + " -> HTTP " + resp.statusCode());
        return resp.body().isBlank() ? mapper.createObjectNode() : mapper.readTree(resp.body());
    }
}
