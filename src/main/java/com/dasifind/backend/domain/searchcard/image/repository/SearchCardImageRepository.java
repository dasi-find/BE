package com.dasifind.backend.domain.searchcard.image.repository;

import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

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
}
