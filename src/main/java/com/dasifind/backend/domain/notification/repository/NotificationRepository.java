package com.dasifind.backend.domain.notification.repository;

import com.dasifind.backend.domain.notification.entity.Notification;
import com.dasifind.backend.domain.notification.model.NotificationType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;

public interface NotificationRepository extends JpaRepository<Notification, Long> {
    // Keep the original notification for deduplication. Card and system notices have no candidate.
    String VISIBLE = """
            not exists (select c.id from Candidate c
                        where c.id = n.candidate.id and c.policeItem.custodyEnded = true)
            """;
    String INBOX = "n.user.id = :userId and " + VISIBLE;
    String UNREAD = INBOX + " and n.readAt is null";

    @Query("select n from Notification n where " + INBOX)
    Page<Notification> findByUserId(@Param("userId") Long userId, Pageable pageable);

    @Query("select n from Notification n where " + UNREAD)
    Page<Notification> findByUserIdAndReadAtIsNull(@Param("userId") Long userId, Pageable pageable);

    @Query("select count(n) from Notification n where " + UNREAD)
    long countByUserIdAndReadAtIsNull(@Param("userId") Long userId);

    @Query("select n from Notification n where n.id = :id and " + VISIBLE)
    Optional<Notification> findVisibleById(@Param("id") Long id);

    @Query("select n.candidate.id from Notification n where n.candidate.id in :ids")
    Set<Long> findNotifiedCandidateIds(@Param("ids") Collection<Long> ids);

    @Query("select n.searchCard.id from Notification n where n.searchCard.id in :ids and n.type = :type")
    Set<Long> findNotifiedCardIds(Collection<Long> ids, NotificationType type);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Notification n set n.readAt = :now where n.id = :id and " + UNREAD)
    int markRead(@Param("userId") Long userId, @Param("id") Long id, @Param("now") LocalDateTime now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Notification n set n.readAt = :now where " + UNREAD)
    int markAllRead(@Param("userId") Long userId, @Param("now") LocalDateTime now);
}
