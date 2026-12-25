package com.pandora.server.crm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

public interface CrmStoreSyncClient {
    enum ItemKind { MEMBER, ORDER }
    record Cursor(OffsetDateTime updatedAt, String externalId) {}
    record Item(ItemKind kind, String externalId, OffsetDateTime updatedAt, long version, JsonNode payload) {}
    record Page(List<Item> items, Cursor cursor, boolean hasMore) {}

    Page fetch(Cursor cursor) throws IOException, InterruptedException;

    default Page fetch(Cursor cursor, boolean initialPage) throws IOException, InterruptedException {
        return fetch(cursor);
    }
}

@Component
class HttpCrmStoreSyncClient implements CrmStoreSyncClient {
    private final CrmStoreSyncProperties properties;
    private final ObjectMapper json;
    private final HttpClient client;

    HttpCrmStoreSyncClient(CrmStoreSyncProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(properties.getTimeoutSeconds())).build();
    }

    @Override
    public Page fetch(Cursor cursor) throws IOException, InterruptedException {
        return fetch(cursor, true);
    }

    @Override
    public Page fetch(Cursor cursor, boolean initialPage) throws IOException, InterruptedException {
        if (properties.getEndpoint().isBlank()) throw new IOException("未配置商城同步接口 PANDORA_STORE_SYNC_ENDPOINT");
        StringBuilder url = new StringBuilder(properties.getEndpoint());
        url.append(properties.getEndpoint().contains("?") ? '&' : '?');
        append(url, "limit", Integer.toString(properties.getPageSize()));
        if (cursor != null) {
            if (initialPage && properties.getOverlapSeconds() > 0) {
                append(url, "updatedSince", cursor.updatedAt().minusSeconds(properties.getOverlapSeconds()).toString());
            } else {
                append(url, "updatedSince", cursor.updatedAt().toString());
                if (cursor.externalId() != null && !cursor.externalId().isBlank()) {
                    append(url, "afterId", cursor.externalId());
                }
            }
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url.toString()))
                .timeout(Duration.ofSeconds(properties.getTimeoutSeconds())).GET();
        if (!properties.getToken().isBlank()) request.header("Authorization", "Bearer " + properties.getToken());
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IOException("商城同步接口返回 HTTP " + response.statusCode());
        try {
            JsonNode root = json.readTree(response.body());
            if (!root.path("items").isArray()) throw new IOException("商城同步接口缺少 items 数组");
            List<Item> items = new ArrayList<>();
            for (JsonNode node : root.path("items")) {
                if (!node.path("version").isNumber()) throw new IOException("商城同步明细缺少数值版本号");
                Item item = new Item(ItemKind.valueOf(node.path("type").asText()), node.path("externalId").asText(),
                        OffsetDateTime.parse(node.path("updatedAt").asText()), node.path("version").asLong(), node.path("payload"));
                if (item.externalId().isBlank() || item.externalId().length() > 100 || item.version() < 0
                        || !node.path("payload").isObject()) throw new IOException("商城同步明细缺少编号或数据");
                items.add(item);
            }
            JsonNode next = root.path("cursor");
            Cursor nextCursor = next.hasNonNull("updatedAt")
                    ? new Cursor(OffsetDateTime.parse(next.get("updatedAt").asText()), next.path("externalId").asText(""))
                    : items.isEmpty() ? cursor : new Cursor(items.getLast().updatedAt(), items.getLast().externalId());
            if (root.path("hasMore").asBoolean(false) && nextCursor == null)
                throw new IOException("商城同步接口未返回下一页游标");
            return new Page(items, nextCursor, root.path("hasMore").asBoolean(false));
        } catch (IllegalArgumentException e) {
            throw new IOException("商城同步接口数据格式无效", e);
        }
    }

    private static void append(StringBuilder url, String name, String value) {
        url.append(URLEncoder.encode(name, StandardCharsets.UTF_8)).append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8)).append('&');
    }
}
