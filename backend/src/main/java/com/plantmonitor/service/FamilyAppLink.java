package com.plantmonitor.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Liga este servidor ao módulo da horta na API do app da família, se FAMILY_APP_URL estiver definida.
 * A conexão sai daqui para fora, então não é preciso abrir portas no roteador; se a internet
 * cair, só o acesso de fora para, e a reconexão é automática.
 */
public class FamilyAppLink {
    private static final int MAX_BACKOFF_SECONDS = 60;
    private static final int DEAD_AFTER_SECONDS = 70; // a API manda ping a cada 20 s
    private static final int MAX_WAIT_SECONDS = 10; // menos que o prazo da API (15 s)
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Tudo o que o app pode pedir: mesmo que a API dele seja invadida, só isto é executado aqui. */
    private static final List<Pattern> ALLOWED = List.of(
        Pattern.compile("GET /api/plants"),
        Pattern.compile("PATCH /api/plants/\\d+"),
        Pattern.compile("GET /api/plants/\\d+/history(\\?hours=-?\\d+)?"),
        Pattern.compile("GET /api/plants/\\d+/(waterings|events)"),
        Pattern.compile("POST /api/plants/\\d+/water-now"),
        Pattern.compile("GET /photos/[A-Za-z0-9_-]+\\.jpg"));

    private final URI endpoint;
    private final String key;
    private final String localBase;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    // uma thread só: pedidos em ordem e um sendText por vez, como a API do WebSocket exige
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "family-app-link");
        t.setDaemon(true);
        return t;
    });
    private WebSocket socket;
    private int backoffSeconds = 1;
    private volatile long lastHeardNanos;
    private volatile boolean stopped;

    public FamilyAppLink(String appUrl, String key, int localPort) {
        URI uri = URI.create(appUrl.replaceFirst("^http", "ws").replaceAll("/+$", "") + "/agent");
        boolean local = "localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost());
        if (!"wss".equals(uri.getScheme()) && !local) {
            throw new IllegalArgumentException("FAMILY_APP_URL precisa ser https:// (a chave passaria sem criptografia)");
        }
        if (key == null || key.isBlank()) throw new IllegalArgumentException("FAMILY_APP_KEY não definida");
        this.endpoint = uri;
        this.key = key;
        this.localBase = "http://localhost:" + localPort;
    }

    public void start() {
        worker.execute(this::connect);
        worker.scheduleAtFixedRate(this::dropIfDead, 10, 10, TimeUnit.SECONDS);
    }

    public void stop() {
        stopped = true;
        worker.execute(() -> {
            if (socket != null) socket.abort();
        });
        worker.shutdown();
    }

    private void connect() {
        if (stopped) return;
        try {
            lastHeardNanos = System.nanoTime();
            socket = client.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + key)
                .buildAsync(endpoint, new Listener())
                .get(15, TimeUnit.SECONDS);
            System.out.println("[app-familia] conectado a " + endpoint.getHost());
        } catch (Exception e) {
            retryLater("sem conexão com " + endpoint.getHost());
        }
    }

    private void retryLater(String why) {
        socket = null;
        if (stopped) return;
        System.err.println("[app-familia] " + why + "; nova tentativa em " + backoffSeconds + " s");
        worker.schedule(this::connect, backoffSeconds, TimeUnit.SECONDS);
        backoffSeconds = Math.min(backoffSeconds * 2, MAX_BACKOFF_SECONDS);
    }

    // Rede que some sem fechar a conexão: sem os pings da API, derruba e reconecta.
    private void dropIfDead() {
        if (socket != null && System.nanoTime() - lastHeardNanos > TimeUnit.SECONDS.toNanos(DEAD_AFTER_SECONDS)) {
            socket.abort();
            retryLater("conexão parada");
        }
    }

    private void closed(WebSocket ws, String why) {
        worker.execute(() -> {
            if (ws == socket) retryLater(why);
        });
    }

    private void handle(WebSocket ws, String message) {
        String id = null;
        try {
            JsonNode request = JSON.readTree(message);
            id = request.path("id").asText();
            HttpResponse<byte[]> r = callLocal(
                request.path("method").asText(), request.path("path").asText(), request.path("body").asText(""));
            reply(ws, id, r == null ? 403 : r.statusCode(),
                r == null ? "application/json" : r.headers().firstValue("Content-Type").orElse("application/json"),
                r == null ? "{\"error\":\"Rota não permitida de fora\"}".getBytes(StandardCharsets.UTF_8) : r.body());
            backoffSeconds = 1; // só um pedido atendido prova que a conexão e a chave estão boas
        } catch (Exception e) {
            System.err.println("[app-familia] falha ao atender pedido: " + e);
            if (id != null) reply(ws, id, 502, "application/json", "{\"error\":\"Falha no servidor da horta\"}".getBytes(StandardCharsets.UTF_8));
        }
    }

    static boolean isAllowed(String method, String path) {
        String route = method + " " + path;
        return ALLOWED.stream().anyMatch(p -> p.matcher(route).matches());
    }

    private HttpResponse<byte[]> callLocal(String method, String path, String body) throws Exception {
        if (!isAllowed(method, path)) return null;
        HttpRequest request = HttpRequest.newBuilder(URI.create(localBase + path))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
            .build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private void reply(WebSocket ws, String id, int status, String contentType, byte[] body) {
        try {
            String frame = JSON.createObjectNode().put("id", id).put("status", status).put("content_type", contentType)
                .put("body_base64", Base64.getEncoder().encodeToString(body)).toString();
            ws.sendText(frame, true).get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            System.err.println("[app-familia] resposta não enviada: " + e.getMessage());
        }
    }

    private class Listener implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            lastHeardNanos = System.nanoTime();
            text.append(data);
            if (last) {
                String message = text.toString();
                text.setLength(0);
                long received = System.nanoTime();
                worker.execute(() -> {
                    // atrasado na fila: quem pediu já recebeu erro, então regar agora seria surpresa
                    if (System.nanoTime() - received < TimeUnit.SECONDS.toNanos(MAX_WAIT_SECONDS)) handle(ws, message);
                });
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
            lastHeardNanos = System.nanoTime();
            ws.request(1);
            return CompletableFuture.completedFuture(null); // o pong é automático
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed(ws, code == 4401 ? "chave recusada (confira FAMILY_APP_KEY)" : "conexão encerrada (" + code + ")");
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            closed(ws, "conexão perdida");
        }
    }
}
