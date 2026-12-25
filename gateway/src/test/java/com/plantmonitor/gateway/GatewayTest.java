package com.plantmonitor.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GatewayTest {
    private static final String APP = "a".repeat(32), HOME = "h".repeat(32);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private Javalin server;

    @BeforeEach
    void start() {
        server = new Gateway(APP, HOME, Duration.ofSeconds(1)).create().start(0);
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private HttpResponse<String> call(String method, String path, String key) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path))
            .method(method, HttpRequest.BodyPublishers.noBody());
        if (key != null) b.header("Authorization", "Bearer " + key);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Casa de mentira: responde 200 com o caminho pedido, ou fica muda. */
    private class FakeHome implements WebSocket.Listener {
        final LinkedBlockingQueue<Integer> closed = new LinkedBlockingQueue<>();
        final WebSocket ws;
        final boolean mute;

        FakeHome(String key, boolean mute) throws Exception {
            this.mute = mute;
            ws = client.newWebSocketBuilder().header("Authorization", "Bearer " + key)
                .buildAsync(URI.create("ws://localhost:" + server.port() + "/agent"), this).get(5, TimeUnit.SECONDS);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            ws.request(1);
            if (mute) return null;
            try {
                JsonNode r = JSON.readTree(data.toString());
                ws.sendText(JSON.createObjectNode().put("id", r.get("id").asText()).put("status", 200)
                    .put("content_type", "text/plain").put("body_base64", Base64.getEncoder().encodeToString(
                        (r.get("method").asText() + " " + r.get("path").asText()).getBytes())).toString(), true);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed.add(code);
            return null;
        }
    }

    private void waitOnline(boolean online) throws Exception {
        for (int i = 0; i < 50; i++) {
            if (JSON.readTree(call("GET", "/v1/status", APP).body()).get("online").asBoolean() == online) return;
            Thread.sleep(50);
        }
        fail("status online deveria ser " + online);
    }

    @Test
    void everythingNeedsTheAppKey() throws Exception {
        assertEquals(401, call("GET", "/v1/plants", null).statusCode());
        assertEquals(401, call("GET", "/v1/status", HOME).statusCode(), "a chave da casa não serve para o app");
        assertEquals(200, call("GET", "/health", null).statusCode());
        assertThrows(IllegalArgumentException.class, () -> new Gateway("curta", HOME, Duration.ofSeconds(1)));
    }

    @Test
    void homeWithWrongKeyIsRejected() throws Exception {
        assertEquals(4401, new FakeHome(APP, false).closed.poll(5, TimeUnit.SECONDS));
        waitOnline(false);
    }

    @Test
    void requestsAreForwardedOnlyWhileHomeIsConnected() throws Exception {
        assertEquals(503, call("POST", "/v1/plants/1/water-now", APP).statusCode());
        FakeHome home = new FakeHome(HOME, false);
        waitOnline(true);
        assertEquals("GET /api/plants", call("GET", "/v1/plants", APP).body());
        assertEquals("POST /api/plants/1/water-now", call("POST", "/v1/plants/1/water-now", APP).body());
        assertEquals("GET /api/plants/2/history?hours=24", call("GET", "/v1/plants/2/history?hours=24", APP).body());
        home.ws.abort();
        waitOnline(false);
        assertEquals(503, call("GET", "/v1/plants", APP).statusCode());
    }

    @Test
    void otherRoutesAreNotReachable() throws Exception {
        new FakeHome(HOME, false);
        waitOnline(true);
        assertEquals(404, call("DELETE", "/v1/plants/1", APP).statusCode());
        assertEquals(404, call("POST", "/v1/ingest/sensors", APP).statusCode());
        assertEquals(400, call("GET", "/v1/plants/x/history", APP).statusCode());
        assertEquals(404, call("GET", "/v1/photos/..%2Fplants.db", APP).statusCode());
    }

    @Test
    void silentHomeTimesOutAndNewConnectionReplacesOldOne() throws Exception {
        FakeHome old = new FakeHome(HOME, true);
        waitOnline(true);
        assertEquals(504, call("GET", "/v1/plants", APP).statusCode());
        new FakeHome(HOME, false);
        assertEquals(4409, old.closed.poll(5, TimeUnit.SECONDS));
        waitOnline(true);
        assertEquals(200, call("GET", "/v1/plants", APP).statusCode());
    }
}
