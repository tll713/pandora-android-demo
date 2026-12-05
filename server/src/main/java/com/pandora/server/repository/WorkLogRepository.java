package com.pandora.server.repository;

import com.pandora.server.model.WorkLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface WorkLogRepository extends JpaRepository<WorkLog, String> {
    @Query("""
            SELECT l FROM WorkLog l WHERE l.authorId = :author AND (:start IS NULL OR l.date >= :start)
                AND l.date <= :end AND (:keyword = '' OR LOWER(CONCAT(l.title, ' ', l.content))
                    LIKE CONCAT('%', :keyword, '%') ESCAPE '!')
            ORDER BY l.date DESC, l.updatedAt DESC, l.id DESC
            """)
    org.springframework.data.domain.Slice<WorkLog> search(@Param("author") String author,
            @Param("start") LocalDate start, @Param("end") LocalDate end, @Param("keyword") String keyword,
            org.springframework.data.domain.Pageable page);
    Optional<WorkLog> findByAuthorIdAndDate(String authorId, LocalDate date);
    List<WorkLog> findByAuthorId(String authorId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT l FROM WorkLog l WHERE l.authorId = :authorId AND l.date = :date")
    Optional<WorkLog> findForUpdateByAuthorAndDate(@Param("authorId") String authorId, @Param("date") LocalDate date);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT l FROM WorkLog l WHERE l.id = :id")
    Optional<WorkLog> findForUpdate(@Param("id") String id);

    
    @Query("SELECT l FROM WorkLog l JOIN User u ON l.authorId = u.id WHERE u.department = :department")
    List<WorkLog> findByDepartment(@Param("department") String department);
    
    @Query("SELECT l FROM WorkLog l WHERE l.date >= :start AND l.date <= :end")
    List<WorkLog> findByDateBetween(@Param("start") LocalDate start, @Param("end") LocalDate end);
    
    @Query("SELECT l FROM WorkLog l WHERE l.date >= :start AND l.date <= :end AND l.authorId = :authorId")
    List<WorkLog> findByAuthorIdAndDateBetween(@Param("authorId") String authorId, @Param("start") LocalDate start, @Param("end") LocalDate end);
}
