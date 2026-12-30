package com.dasifind.backend.domain.policeitem.repository;

import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PoliceItemRepository extends JpaRepository<PoliceItem, Long> {
    Optional<PoliceItem> findBySourceAndManagementNoAndItemSequence(
            PoliceItemSource source, String managementNo, int itemSequence);

    List<PoliceItem> findBySourceInAndManagementNoInAndCustodyEndedFalse(
            Collection<PoliceItemSource> sources, Collection<String> numbers);

    @Lock(LockModeType.PESSIMISTIC_READ)
    List<PoliceItem> findAllByIdInOrderByIdAsc(Collection<Long> ids);
}
