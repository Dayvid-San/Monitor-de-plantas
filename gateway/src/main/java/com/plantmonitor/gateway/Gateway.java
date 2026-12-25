package com.plantmonitor.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsContext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Porta de entrada da horta na internet (roda no Railway). Não guarda nada: o servidor de casa
 * abre um WebSocket até aqui (/agent) e cada pedido do app da família é repassado por ele.
 * Com a casa desconectada responde 503 na hora: nada fica na fila, para ninguém regar horas depois.
 */
public class Gateway {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MIN_KEY_LENGTH = 32;
    private static final int MAX_FRAME_BYTES = 8 * 1024 * 1024; // foto de até 5 MB em base64

    private final String appKey;
    private final String homeKey;
    private final Duration timeout;
    private final Map<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private volatile WsContext home;
    private volatile Instant lastSeen;

    Gateway(String appKey, String homeKey, Duration timeout) {
        requireKey("APP_KEY", appKey);
        requireKey("HOME_KEY", homeKey);
        if (appKey.equals(homeKey)) throw new IllegalArgumentException("APP_KEY e HOME_KEY precisam ser diferentes");
        this.appKey = appKey;
        this.homeKey = homeKey;
        this.timeout = timeout;
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        new Gateway(System.getenv("APP_KEY"), System.getenv("HOME_KEY"), Duration.ofSeconds(15)).create().start(port);
    }

    private static void requireKey(String name, String value) {
        if (value == null || value.length() < MIN_KEY_LENGTH) {
            throw new IllegalArgumentException(name + " precisa ter pelo menos " + MIN_KEY_LENGTH + " caracteres");
        }
    }

    Javalin create() {
        Javalin app = Javalin.create(config -> {
            config.http.maxRequestSize = 64 * 1024;
            config.jetty.modifyWebSocketServletFactory(factory -> {
                factory.setMaxTextMessageSize(MAX_FRAME_BYTES);
                factory.setIdleTimeout(Duration.ofSeconds(60));
            });
        });

        app.get("/health", ctx -> ctx.json(Map.of("ok", true)));

        app.before("/v1/*", ctx -> {
            if (!authorized(ctx.header("Authorization"), appKey)) {
                ctx.status(401).json(Map.of("error", "Chave ausente ou inválida"));
                ctx.skipRemainingHandlers();
            }
        });
        app.get("/v1/status", ctx -> {
            Map<String, Object> body = new HashMap<>();
            body.put("online", home != null);
            body.put("last_seen", lastSeen == null ? null : lastSeen.toString());
            ctx.json(body);
        });

        // Só isto é alcançável de fora. O servidor de casa confere a mesma lista (GatewayAgent).
        app.get("/v1/plants", ctx -> forward(ctx, "/api/plants"));
        app.patch("/v1/plants/{id}", ctx -> forward(ctx, plantPath(ctx, "")));
        app.get("/v1/plants/{id}/history", ctx -> {
            Integer hours = ctx.queryParam("hours") == null ? null : ctx.queryParamAsClass("hours", Integer.class).get();
            forward(ctx, plantPath(ctx, "/history") + (hours == null ? "" : "?hours=" + hours));
        });
        app.get("/v1/plants/{id}/waterings", ctx -> forward(ctx, plantPath(ctx, "/waterings")));
        app.get("/v1/plants/{id}/events", ctx -> forward(ctx, plantPath(ctx, "/events")));
        app.post("/v1/plants/{id}/water-now", ctx -> forward(ctx, plantPath(ctx, "/water-now")));
        app.get("/v1/photos/{file}", ctx -> {
            if (!ctx.pathParam("file").matches("[A-Za-z0-9_-]+\\.jpg")) {
                ctx.status(404).json(Map.of("error", "Foto não encontrada"));
                return;
            }
            forward(ctx, "/photos/" + ctx.pathParam("file"));
        });

        app.ws("/agent", ws -> {
            ws.onConnect(this::homeConnected);
            ws.onMessage(ctx -> {
                if (!isHome(ctx)) return;
                lastSeen = Instant.now();
                JsonNode reply = JSON.readTree(ctx.message());
                CompletableFuture<JsonNode> waiting = pending.remove(reply.path("id").asText());
                if (waiting != null) waiting.complete(reply);
            });
            ws.onClose(this::homeGone);
            ws.onError(this::homeGone);
        });
        return app;
    }

    private static String plantPath(Context ctx, String suffix) {
        return "/api/plants/" + ctx.pathParamAsClass("id", Long.class).get() + suffix;
    }

    private static boolean authorized(String header, String key) {
        if (header == null || !header.startsWith("Bearer ")) return false;
        return MessageDigest.isEqual(
            header.substring(7).getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8));
    }

    private boolean isHome(WsContext ctx) {
        WsContext current = home;
        return current != null && current.sessionId().equals(ctx.sessionId());
    }

    private synchronized void homeConnected(WsConnectContext ctx) {
        if (!authorized(ctx.header("Authorization"), homeKey)) {
            ctx.closeSession(4401, "chave invalida");
            return;
        }
        // reconexão antes de a conexão velha ser dada como morta: vale a nova
        if (home != null) home.closeSession(4409, "substituida por outra conexao");
        home = ctx;
        lastSeen = Instant.now();
        ctx.enableAutomaticPings(20, TimeUnit.SECONDS);
        System.out.println("[gateway] casa conectada");
    }

    private synchronized void homeGone(WsContext ctx) {
        if (!isHome(ctx)) return;
        home = null;
        pending.values().forEach(f -> f.completeExceptionally(new IllegalStateException("casa desconectada")));
        pending.clear();
        System.out.println("[gateway] casa desconectada");
    }

    private void forward(Context ctx, String path) throws Exception {
        WsContext target = home;
        if (target == null) {
            offline(ctx);
            return;
        }
        String id = UUID.randomUUID().toString();
        ObjectNode request = JSON.createObjectNode()
            .put("id", id).put("method", ctx.method().name()).put("path", path).put("body", ctx.body());
        CompletableFuture<JsonNode> reply = new CompletableFuture<>();
        pending.put(id, reply);
        try {
            target.send(request.toString());
        } catch (Exception e) {
            pending.remove(id);
            offline(ctx); // não chegou a sair daqui
            return;
        }
        try {
            JsonNode r = reply.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            ctx.status(r.path("status").asInt(502)).contentType(r.path("content_type").asText("application/json"));
            ctx.result(Base64.getDecoder().decode(r.path("body_base64").asText("")));
        } catch (TimeoutException | ExecutionException e) { // mudo, ou caiu com o pedido no caminho
            ctx.status(504).json(Map.of("error", "A horta não respondeu a tempo. Confira antes de repetir: o pedido pode ter sido executado."));
        } finally {
            pending.remove(id);
        }
    }

    private static void offline(Context ctx) {
        ctx.status(503).json(Map.of("error", "A horta está sem conexão. Em casa, use o painel pela rede local."));
    }
}
