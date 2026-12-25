package com.plantmonitor.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GatewayAgentTest {
    @Test
    void onlyListedRoutesRunEvenIfTheGatewayAsks() {
        assertTrue(GatewayAgent.isAllowed("GET", "/api/plants"));
        assertTrue(GatewayAgent.isAllowed("POST", "/api/plants/3/water-now"));
        assertTrue(GatewayAgent.isAllowed("GET", "/photos/cam-1-123-ab.jpg"));
        assertFalse(GatewayAgent.isAllowed("DELETE", "/api/plants/3"));
        assertFalse(GatewayAgent.isAllowed("POST", "/api/ingest/sensors"));
        assertFalse(GatewayAgent.isAllowed("GET", "/photos/../vapid.json"));
        assertFalse(GatewayAgent.isAllowed("GET", "@evil.com/api/plants"));
    }

    @Test
    void keyIsNeverSentUnencrypted() {
        assertThrows(IllegalArgumentException.class, () -> new GatewayAgent("http://horta.example", "k", 3000));
        assertThrows(IllegalArgumentException.class, () -> new GatewayAgent("https://horta.example", " ", 3000));
        assertDoesNotThrow(() -> new GatewayAgent("https://horta.example/", "k", 3000));
    }
}
