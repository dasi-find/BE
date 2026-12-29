package com.dasifind.backend.domain.candidate.matching;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

interface MatchingTaskRepository extends JpaRepository<MatchingTask, Long> {
    @Query("select t.id from MatchingTask t where t.scanSince is null and t.id > :after order by t.id")
    List<Long> pendingCards(long after, Pageable page);

    List<MatchingTask> findByScanSinceIsNotNullOrderByIdAsc(Pageable page);

    @Transactional
    void deleteByIdIn(List<Long> ids);
}
