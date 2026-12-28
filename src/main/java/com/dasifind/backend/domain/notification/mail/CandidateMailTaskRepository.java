package com.dasifind.backend.domain.notification.mail;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

interface CandidateMailTaskRepository extends JpaRepository<CandidateMailTask, Long> {
    @Query("select t.id from CandidateMailTask t where t.status = :status order by t.id")
    List<Long> findIds(CandidateMailTask.Status status, Pageable limit);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<CandidateMailTask> findForUpdateById(Long id);

    @Modifying
    @Query("""
            update CandidateMailTask t set t.status = :next, t.updatedAt = :now
            where t.status = :current and t.updatedAt < :cutoff
            """)
    int markStale(CandidateMailTask.Status current, CandidateMailTask.Status next,
                  LocalDateTime now, LocalDateTime cutoff);
}
