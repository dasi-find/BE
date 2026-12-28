package com.dasifind.backend.domain.searchcard.repository;

import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.List;
import java.time.LocalDateTime;

public interface SearchCardRepository extends JpaRepository<SearchCard, Long> {

    @Query("""
            select card from SearchCard card
            where card.userId = :userId
                and card.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.ACTIVE
                and card.searchExpiresAt >= :now
            order by card.createdAt desc, card.id desc
            """)
    List<SearchCard> findActiveForHome(@Param("userId") Long userId, @Param("now") LocalDateTime now);

    @Query("""
            select card.id from SearchCard card
            where card.id > :afterId and card.searchExpiresAt >= :now
                and card.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.ACTIVE
            order by card.id
            """)
    List<Long> findActiveIdsAfter(@Param("afterId") long afterId, @Param("now") LocalDateTime now, Pageable page);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update SearchCard card
            set card.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.EXPIRED,
                card.closedAt = card.searchExpiresAt,
                card.closeReason = null,
                card.updatedAt = :now
            where card.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.ACTIVE
                and card.searchExpiresAt < :now
            """)
    int expireDueCards(@Param("now") LocalDateTime now);

    boolean existsByAnalysisId(Long analysisId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select searchCard from SearchCard searchCard where searchCard.id = :id")
    Optional<SearchCard> findByIdForUpdate(@Param("id") Long id);

    Page<SearchCard> findByUserId(Long userId, Pageable pageable);

    Page<SearchCard> findByUserIdAndStatus(
            Long userId,
            SearchCardStatus status,
            Pageable pageable
    );
}
