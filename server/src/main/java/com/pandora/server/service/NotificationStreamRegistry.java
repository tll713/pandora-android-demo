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
    private static final long EMITTER_TIMEOUT_MS = 30L * 60_000L;
    private static final long TICKET_TTL_SECONDS = 30L;
    private static final SecureRandom RANDOM = new SecureRandom();

    private record Ticket(String userId, Instant expiresAt) {}

    private final ConcurrentHashMap<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> streams = new ConcurrentHashMap<>();

    public String issueTicket(String userId) {
        purgeExpiredTickets();
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tickets.put(ticket, new Ticket(userId, Instant.now().plusSeconds(TICKET_TTL_SECONDS)));
        return ticket;
    }

    public String consumeTicket(String ticket) {
        if (ticket == null || ticket.isBlank()) return null;
        Ticket entry = tickets.remove(ticket);
        if (entry == null || Instant.now().isAfter(entry.expiresAt())) return null;
        return entry.userId();
    }

    public SseEmitter subscribe(String userId) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list = streams.computeIfAbsent(userId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable remove = () -> {
            list.remove(emitter);
            if (list.isEmpty()) streams.remove(userId, list);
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

    public void push(String userId, Map<String, Object> payload) {
        CopyOnWriteArrayList<SseEmitter> list = streams.get(userId);
        if (list == null || list.isEmpty()) return;
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("notification").data(payload));
            } catch (IOException | IllegalStateException e) {
                dead.add(emitter);
            }
        }
        if (!dead.isEmpty()) {
            list.removeAll(dead);
            if (list.isEmpty()) streams.remove(userId, list);
        }
    }

    @Scheduled(fixedRate = 25000)
    public void heartbeat() {
        purgeExpiredTickets();
        streams.forEach((userId, list) -> {
            List<SseEmitter> dead = new ArrayList<>();
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                } catch (IOException | IllegalStateException e) {
                    dead.add(emitter);
                }
            }
            if (!dead.isEmpty()) {
                list.removeAll(dead);
                if (list.isEmpty()) streams.remove(userId, list);
            }
        });
    }

    private void purgeExpiredTickets() {
        Instant now = Instant.now();
        tickets.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
    }
}
