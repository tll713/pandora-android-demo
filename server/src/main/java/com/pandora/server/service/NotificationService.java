package com.pandora.server.service;

import com.pandora.server.model.WorkspaceNotification;
import com.pandora.server.repository.WorkspaceNotificationRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

@Service
public class NotificationService {
    private static final int RETENTION_DAYS = 90;
    private final WorkspaceNotificationRepository notifications;
    private final Clock businessClock;

    public NotificationService(WorkspaceNotificationRepository notifications) {
        this(notifications, Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    @Autowired
    public NotificationService(WorkspaceNotificationRepository notifications, Clock businessClock) {
        this.notifications = notifications;
        this.businessClock = businessClock;
    }

    public List<WorkspaceNotification> listOwn(String userId) {
        return notifications.findTop200ByRecipientIdOrderByCreatedAtDescIdDesc(userId);
    }

    @Transactional
    public void publish(Collection<String> recipients, String kind, String targetId, String title, String summary) {
        LocalDateTime at = LocalDateTime.now(businessClock);
        for (String recipient : new HashSet<>(recipients)) {
            WorkspaceNotification n = new WorkspaceNotification();
            n.setId("notice-" + UUID.randomUUID());
            n.setRecipientId(recipient); n.setKind(kind); n.setTargetId(targetId);
            n.setTitle(title); n.setSummary(summary); n.setCreatedAt(at);
            notifications.save(n);
        }
    }

    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Shanghai")
    @Transactional
    public long purgeExpired() {
        return notifications.deleteByCreatedAtBefore(LocalDateTime.now(businessClock).minusDays(RETENTION_DAYS));
    }
}
