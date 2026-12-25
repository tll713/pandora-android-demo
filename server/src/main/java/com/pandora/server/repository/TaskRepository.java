package com.pandora.server.repository;

import com.pandora.server.model.Task;
import com.pandora.server.model.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TaskRepository extends JpaRepository<Task, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM Task t WHERE t.id = :id")
    Optional<Task> findForUpdate(@Param("id") String id);

    @EntityGraph(attributePaths = {"owners", "owners.user"})
    List<Task> findByDeletedFalse();
    List<Task> findByDeletedFalseAndCreatorId(String creatorId);

    long countByTagId(String tagId);

    /** 删除标签时把任务的标签引用清空，避免留下悬空的 tag_id。 */
    @Modifying
    @Transactional
    @Query("UPDATE Task t SET t.tagId = null WHERE t.tagId = :tagId")
    int clearTag(@Param("tagId") String tagId);
    
    @Query("SELECT t FROM Task t JOIN t.owners o WHERE t.deleted = false AND o.user.id = :userId")
    List<Task> findVisibleToUser(@Param("userId") String userId);
    
    @EntityGraph(attributePaths = {"owners", "owners.user"})
    @Query("""
            SELECT t FROM Task t WHERE t.deleted = false AND (t.creatorId = :userId OR EXISTS (
                SELECT o FROM TaskOwner o WHERE o.task = t AND (o.user.id = :userId OR
                    (o.user.department = :department AND ((:departmentManager = true AND o.user.role IN :managerRoles) OR o.user.role = :employeeRole)))
            ))
            """)
    List<Task> findVisibleToCreatorOrDepartmentOwner(@Param("userId") String userId, @Param("department") String department,
                                                       @Param("departmentManager") boolean departmentManager,
                                                       @Param("managerRoles") Collection<User.Role> managerRoles,
                                                       @Param("employeeRole") User.Role employeeRole);
    
    @EntityGraph(attributePaths = {"owners", "owners.user"})
    @Query("SELECT t FROM Task t WHERE t.deleted = false AND (t.creatorId = :userId OR EXISTS (SELECT o FROM TaskOwner o WHERE o.task = t AND o.user.id = :userId))")
    List<Task> findVisibleToCreatorOrOwner(@Param("userId") String userId);

    @Query("SELECT DISTINCT t FROM Task t JOIN FETCH t.owners o JOIN FETCH o.user " +
           "WHERE t.deleted = false AND COALESCE(t.startAt, t.dueAt) < :endExclusive AND t.dueAt >= :start " +
           "AND EXISTS (SELECT owned FROM TaskOwner owned WHERE owned.task = t AND owned.user.id = :userId) " +
           "ORDER BY COALESCE(t.startAt, t.dueAt), t.dueAt, t.id")
    List<Task> findCalendarTasks(@Param("userId") String userId, @Param("start") LocalDateTime start,
                                 @Param("endExclusive") LocalDateTime endExclusive);
}
