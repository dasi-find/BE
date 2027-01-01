package com.dasifind.backend.domain.searchcard.image.repository;

import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SearchCardImageRepository extends JpaRepository<SearchCardImage, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<SearchCardImage> findAllByUserIdOrderByIdAsc(Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<SearchCardImage> findByIdAndSearchCardIdIsNullAndCreatedAtBefore(Long id, LocalDateTime cutoff);

    List<SearchCardImage> findTop100BySearchCardIdIsNullAndCreatedAtBeforeOrderByIdAsc(
            LocalDateTime createdAt
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<SearchCardImage> findAllByIdInOrderByIdAsc(Collection<Long> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<SearchCardImage> findForUpdateBySearchCardIdOrderByIdAsc(Long searchCardId);

    List<SearchCardImage> findAllBySearchCardIdOrderByIdAsc(Long searchCardId);

    boolean existsBySearchCardId(Long searchCardId);

    @Query("""
            select count(i) > 0 from SearchCardImage i, SearchCard c
            where i.id = :imageId and i.searchCardId = c.id and i.userId = c.userId
              and c.analysisId = :analysisId and c.photoAnalysisConsent = true
              and c.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.ACTIVE
              and c.searchExpiresAt >= :now
            """)
    boolean canComparePhoto(Long imageId, Long analysisId, LocalDateTime now);
}
