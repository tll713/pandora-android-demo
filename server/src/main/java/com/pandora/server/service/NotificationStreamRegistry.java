package com.pandora.server.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 管理在线客户端 SSE 连接与短期一次性流鉴权票据。 */
@Component
public class NotificationStreamRegistry {
    public static final int MAX_EMITTERS_PER_USER = 5;
    private static final long EMITTER_TIMEOUT_MS = 30L * 60_000L;
    private static final long TICKET_TTL_SECONDS = 30L;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record ConsumedTicket(String userId, String sessionId) {}
    private record Ticket(String userId, String sessionId, Instant expiresAt) {}
    private record StreamEntry(SseEmitter emitter, String sessionId) {}

    private final ConcurrentHashMap<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<StreamEntry>> streams = new ConcurrentHashMap<>();

    public String issueTicket(String userId) {
        return issueTicket(userId, null);
    }

    public String issueTicket(String userId, String sessionId) {
        purgeExpiredTickets();
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tickets.put(ticket, new Ticket(userId, sessionId, Instant.now().plusSeconds(TICKET_TTL_SECONDS)));
        return ticket;
    }

    public String consumeTicket(String ticket) {
        ConsumedTicket consumed = consumeTicketDetails(ticket);
        return consumed == null ? null : consumed.userId();
    }

    public ConsumedTicket consumeTicketDetails(String ticket) {
        if (ticket == null || ticket.isBlank()) return null;
        Ticket entry = tickets.remove(ticket);
        if (entry == null || Instant.now().isAfter(entry.expiresAt())) return null;
        return new ConsumedTicket(entry.userId(), entry.sessionId());
    }

    public SseEmitter subscribe(String userId) {
        return subscribe(userId, null);
    }

    public SseEmitter subscribe(String userId, String sessionId) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        StreamEntry entry = new StreamEntry(emitter, sessionId);
        List<SseEmitter> evicted = new ArrayList<>();
        CopyOnWriteArrayList<StreamEntry> list = streams.compute(userId, (k, existing) -> {
            CopyOnWriteArrayList<StreamEntry> current = existing == null ? new CopyOnWriteArrayList<>() : existing;
            while (current.size() >= MAX_EMITTERS_PER_USER) {
                evicted.add(current.remove(0).emitter());
            }
            current.add(entry);
            return current;
        });
        for (SseEmitter old : evicted) {
            try { old.complete(); } catch (Exception ignored) {}
        }
        Runnable remove = () -> {
            streams.computeIfPresent(userId, (k, current) -> {
                current.remove(entry);
                return current.isEmpty() ? null : current;
            });
        };
        emitter.onCompletion(remove);
        emitter.onTimeout(() -> {
            remove.run();
            emitter.complete();
        });
        emitter.onError(ex -> remove.run());
        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("ok", true)));
        } catch (IOException e) {
            remove.run();
            emitter.completeWithError(e);
        }
        return emitter;
    }

    public void disconnectUser(String userId) {
        if (userId == null || userId.isBlank()) return;
        tickets.entrySet().removeIf(e -> userId.equals(e.getValue().userId()));
        CopyOnWriteArrayList<StreamEntry> list = streams.remove(userId);
        if (list == null) return;
        for (StreamEntry entry : list) {
            try { entry.emitter().complete(); } catch (Exception ignored) {}
        }
    }

    public void disconnectSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        tickets.entrySet().removeIf(e -> sessionId.equals(e.getValue().sessionId()));
        List<SseEmitter> toClose = new ArrayList<>();
        streams.forEach((userId, list) -> streams.computeIfPresent(userId, (k, current) -> {
            List<StreamEntry> matched = current.stream()
                    .filter(entry -> sessionId.equals(entry.sessionId())).toList();
            if (!matched.isEmpty()) {
                current.removeAll(matched);
                matched.forEach(entry -> toClose.add(entry.emitter()));
            }
            return current.isEmpty() ? null : current;
        }));
        for (SseEmitter emitter : toClose) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
    }

    public int activeStreamCount(String userId) {
        CopyOnWriteArrayList<StreamEntry> list = streams.get(userId);
        return list == null ? 0 : list.size();
    }

    public void push(String userId, Map<String, Object> payload) {
        CopyOnWriteArrayList<StreamEntry> list = streams.get(userId);
        if (list == null || list.isEmpty()) return;
        List<StreamEntry> dead = new ArrayList<>();
        for (StreamEntry entry : list) {
            try {
                entry.emitter().send(SseEmitter.event().name("notification").data(payload));
            } catch (IOException | IllegalStateException e) {
                dead.add(entry);
            }
        }
        if (!dead.isEmpty()) {
            streams.computeIfPresent(userId, (k, current) -> {
                current.removeAll(dead);
                return current.isEmpty() ? null : current;
            });
        }
    }

    @Scheduled(fixedRate = 25000)
    public void heartbeat() {
        purgeExpiredTickets();
        streams.forEach((userId, list) -> {
            List<StreamEntry> dead = new ArrayList<>();
            for (StreamEntry entry : list) {
                try {
                    entry.emitter().send(SseEmitter.event().comment("ping"));
                } catch (IOException | IllegalStateException e) {
                    dead.add(entry);
                }
            }
            if (!dead.isEmpty()) {
                streams.computeIfPresent(userId, (k, current) -> {
                    current.removeAll(dead);
                    return current.isEmpty() ? null : current;
                });
            }
        });
    }

    private void purgeExpiredTickets() {
        Instant now = Instant.now();
        tickets.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }
}
