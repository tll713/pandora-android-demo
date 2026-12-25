package com.pandora.server.crm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class CrmStoreSyncClientTest {
    private HttpServer server;
    private CrmStoreSyncProperties properties;
    private HttpCrmStoreSyncClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        properties = new CrmStoreSyncProperties();
        properties.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/sync");
        properties.setToken("contract-token");
        properties.setPageSize(25);
        properties.setOverlapSeconds(60);
        properties.setTimeoutSeconds(2);
        client = new HttpCrmStoreSyncClient(properties, new ObjectMapper());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void sendsCursorOverlapLimitAndBearerTokenAndParsesContract() throws Exception {
        java.util.List<String> queries = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        AtomicReference<String> authorization = new AtomicReference<>();
        server.createContext("/sync", exchange -> {
            queries.add(exchange.getRequestURI().getRawQuery());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, """
                    {"items":[{"type":"MEMBER","externalId":"member-1","updatedAt":"2026-11-23T10:01:00Z",
                    "version":1,"payload":{"externalId":"member-1","name":"线上客户"}}],
                    "cursor":{"updatedAt":"2026-11-23T10:01:00Z","externalId":"member-1"},"hasMore":false}
                    """);
        });

        CrmStoreSyncClient.Page page = client.fetch(new CrmStoreSyncClient.Cursor(
                OffsetDateTime.parse("2026-11-23T10:00:00Z"), "member-0"));

        Map<String, String> parameters = parameters(queries.getFirst());
        assertEquals("25", parameters.get("limit"));
        assertEquals(OffsetDateTime.parse("2026-11-23T09:59:00Z"), OffsetDateTime.parse(parameters.get("updatedSince")));
        assertNull(parameters.get("afterId"));
        assertEquals("Bearer contract-token", authorization.get());
        assertEquals(1, page.items().size());
        assertEquals(CrmStoreSyncClient.ItemKind.MEMBER, page.items().getFirst().kind());
        assertEquals("线上客户", page.items().getFirst().payload().get("name").asText());
        assertEquals(new CrmStoreSyncClient.Cursor(OffsetDateTime.parse("2026-11-23T10:01:00Z"), "member-1"), page.cursor());
        assertFalse(page.hasMore());

        client.fetch(page.cursor(), false);
        Map<String, String> nextParams = parameters(queries.get(1));
        assertEquals("25", nextParams.get("limit"));
        assertEquals(OffsetDateTime.parse("2026-11-23T10:01:00Z"), OffsetDateTime.parse(nextParams.get("updatedSince")));
        assertEquals("member-1", nextParams.get("afterId"));
    }

    @Test
    void derivesCursorFromLastItemWhenServerOmitsIt() throws Exception {
        server.createContext("/sync", exchange -> respond(exchange, 200, """
                {"items":[{"type":"MEMBER","externalId":"member-1","updatedAt":"2026-11-23T10:00:00Z","version":1,"payload":{}},
                {"type":"ORDER","externalId":"order-1","updatedAt":"2026-11-23T10:02:00Z","version":2,"payload":{}}]}
                """));

        CrmStoreSyncClient.Page page = client.fetch(null);

        assertEquals(new CrmStoreSyncClient.Cursor(OffsetDateTime.parse("2026-11-23T10:02:00Z"), "order-1"), page.cursor());
        assertEquals(2, page.items().size());
    }

    @Test
    void rejectsHttpErrorsAndMalformedItems() throws Exception {
        server.createContext("/status", exchange -> respond(exchange, 503, "unavailable"));
        server.createContext("/bad", exchange -> respond(exchange, 200, """
                {"items":[{"type":"MEMBER","externalId":"member-1","updatedAt":"2026-11-23T10:00:00Z","payload":{}}]}
                """));

        properties.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/status");
        IOException http = assertThrows(IOException.class, () -> client.fetch(null));
        assertTrue(http.getMessage().contains("503"));
        properties.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/bad");
        IOException malformed = assertThrows(IOException.class, () -> client.fetch(null));
        assertTrue(malformed.getMessage().contains("版本"));
    }

    private static Map<String, String> parameters(String query) {
        return Arrays.stream(query.split("&")).filter(value -> !value.isBlank()).map(value -> value.split("=", 2))
                .collect(Collectors.toMap(pair -> decode(pair[0]), pair -> decode(pair[1])));
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
