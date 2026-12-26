package com.plantmonitor.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.websocket.WsContext;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class FamilyAppLinkTest {
    @Test
    void onlyListedRoutesRunEvenIfTheAppAsks() {
        assertTrue(FamilyAppLink.isAllowed("GET", "/api/plants"));
        assertTrue(FamilyAppLink.isAllowed("POST", "/api/plants/3/water-now"));
        assertTrue(FamilyAppLink.isAllowed("GET", "/photos/cam-1-123-ab.jpg"));
        assertFalse(FamilyAppLink.isAllowed("DELETE", "/api/plants/3"));
        assertFalse(FamilyAppLink.isAllowed("POST", "/api/ingest/sensors"));
        assertFalse(FamilyAppLink.isAllowed("GET", "/photos/../vapid.json"));
        assertFalse(FamilyAppLink.isAllowed("GET", "@evil.com/api/plants"));
    }

    @Test
    void keyIsNeverSentUnencrypted() {
        assertThrows(IllegalArgumentException.class, () -> new FamilyAppLink("http://horta.example", "k", 3000));
        assertThrows(IllegalArgumentException.class, () -> new FamilyAppLink("https://horta.example", " ", 3000));
        assertDoesNotThrow(() -> new FamilyAppLink("https://horta.example/", "k", 3000));
    }

    /** API do app de mentira de um lado, servidor da horta de mentira do outro. */
    @Test
    void answersRequestsFromTheAppAndReconnects() throws Exception {
        LinkedBlockingQueue<WsContext> connections = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<String> replies = new LinkedBlockingQueue<>();
        Javalin home = Javalin.create()
            .patch("/api/plants/{id}", ctx -> ctx.status(200).json(java.util.Map.of("got", ctx.body()))).start(0);
        Javalin api = Javalin.create().ws("/horta/agent", ws -> {
            ws.onConnect(ctx -> {
                if ("Bearer k".equals(ctx.header("Authorization"))) connections.add(ctx);
            });
            ws.onMessage(ctx -> replies.add(ctx.message()));
        }).start(0);
        FamilyAppLink link = new FamilyAppLink("http://localhost:" + api.port() + "/horta/", "k", home.port());
        try {
            link.start();
            WsContext first = connections.poll(5, TimeUnit.SECONDS);
            assertNotNull(first, "conecta com a chave");
            first.send("{\"id\":\"1\",\"method\":\"PATCH\",\"path\":\"/api/plants/3\",\"body\":\"lamp\"}");
            JsonNode ok = new ObjectMapper().readTree(replies.poll(5, TimeUnit.SECONDS));
            assertEquals("1", ok.get("id").asText());
            assertEquals(200, ok.get("status").asInt());
            assertEquals("{\"got\":\"lamp\"}", new String(Base64.getDecoder().decode(ok.get("body_base64").asText())));

            first.send("{\"id\":\"2\",\"method\":\"DELETE\",\"path\":\"/api/plants/3\",\"body\":\"\"}");
            assertEquals(403, new ObjectMapper().readTree(replies.poll(5, TimeUnit.SECONDS)).get("status").asInt());

            first.closeSession();
            assertNotNull(connections.poll(5, TimeUnit.SECONDS), "reconecta sozinho");
        } finally {
            link.stop();
            api.stop();
            home.stop();
        }
    }
}
