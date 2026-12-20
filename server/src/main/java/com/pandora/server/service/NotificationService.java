package com.pandora.server.service;

import com.pandora.server.model.WorkspaceNotification;
import com.pandora.server.repository.WorkspaceNotificationRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

@Service
public class NotificationService {
    private static final int RETENTION_DAYS = 90;
    private final WorkspaceNotificationRepository notifications;
    private final Clock businessClock;
    private final NotificationStreamRegistry streamRegistry;

    public NotificationService(WorkspaceNotificationRepository notifications) {
        this(notifications, Clock.system(ZoneId.of("Asia/Shanghai")), null);
    }

    public NotificationService(WorkspaceNotificationRepository notifications, Clock businessClock) {
        this(notifications, businessClock, null);
    }

    @Autowired
    public NotificationService(WorkspaceNotificationRepository notifications, Clock businessClock,
                               @Autowired(required = false) NotificationStreamRegistry streamRegistry) {
        this.notifications = notifications;
        this.businessClock = businessClock;
        this.streamRegistry = streamRegistry;
    }

    public List<WorkspaceNotification> listOwn(String userId) {
        return notifications.findTop200ByRecipientIdOrderByCreatedAtDescIdDesc(userId);
    }

    @Transactional
    public int markRead(String userId, Collection<String> ids, boolean all) {
        LocalDateTime now = LocalDateTime.now(businessClock);
        if (all) {
            return notifications.markAllRead(userId, now);
        }
        if (ids == null || ids.isEmpty()) return 0;
        List<String> clean = ids.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        if (clean.isEmpty()) return 0;
        return notifications.markReadByIds(userId, clean, now);
    }

    public Map<String, Object> toMap(WorkspaceNotification n) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", n.getId());
        m.put("recipientId", n.getRecipientId());
        m.put("kind", n.getKind());
        m.put("targetId", n.getTargetId());
        m.put("title", n.getTitle());
        m.put("summary", n.getSummary());
        m.put("createdAt", n.getCreatedAt() == null ? null : n.getCreatedAt().toString());
        m.put("readAt", n.getReadAt() == null ? null : n.getReadAt().toString());
        return m;
    }

    @Transactional
    public void publish(Collection<String> recipients, String kind, String targetId, String title, String summary) {
        LocalDateTime at = LocalDateTime.now(businessClock);
        List<WorkspaceNotification> created = new ArrayList<>();
        for (String recipient : new HashSet<>(recipients)) {
            WorkspaceNotification n = new WorkspaceNotification();
            n.setId("notice-" + UUID.randomUUID());
            n.setRecipientId(recipient); n.setKind(kind); n.setTargetId(targetId);
            n.setTitle(title); n.setSummary(summary); n.setCreatedAt(at);
            notifications.save(n);
            created.add(n);
        }
        if (streamRegistry != null && !created.isEmpty()) {
            Runnable dispatch = () -> created.forEach(n -> streamRegistry.push(n.getRecipientId(), toMap(n)));
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { dispatch.run(); }
                });
            } else {
                dispatch.run();
            }
        }
    }

    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Shanghai")
    @Transactional
    public long purgeExpired() {
        return notifications.deleteByCreatedAtBefore(LocalDateTime.now(businessClock).minusDays(RETENTION_DAYS));
    }
}
