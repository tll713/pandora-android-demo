package com.pandora.server.repository;

import com.pandora.server.model.WorkspaceNotification;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface WorkspaceNotificationRepository extends JpaRepository<WorkspaceNotification, String> {
    List<WorkspaceNotification> findTop200ByRecipientIdOrderByCreatedAtDescIdDesc(String recipientId);
    long deleteByCreatedAtBefore(LocalDateTime cutoff);

    @Modifying
    @Query("UPDATE WorkspaceNotification n SET n.readAt = :readAt WHERE n.recipientId = :recipientId AND n.readAt IS NULL AND n.id IN :ids")
    int markReadByIds(@Param("recipientId") String recipientId, @Param("ids") Collection<String> ids, @Param("readAt") LocalDateTime readAt);

    @Modifying
    @Query("UPDATE WorkspaceNotification n SET n.readAt = :readAt WHERE n.recipientId = :recipientId AND n.readAt IS NULL")
    int markAllRead(@Param("recipientId") String recipientId, @Param("readAt") LocalDateTime readAt);
}
