package com.dasifind.backend.domain.candidate.repository;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Collection;
import java.util.List;
import java.time.LocalDateTime;
import java.util.stream.Stream;

public interface CandidateRepository extends JpaRepository<Candidate, Long> {
    String CURRENT = """
            c.assessedAnalysisId = c.searchCard.analysisId
            and c.assessedPoliceItemVersion = c.policeItem.version
            and c.policeItem.custodyEnded = false
            """;
    String INCLUDED = "(c.feedback is null or c.feedback <> com.dasifind.backend.domain.candidate.model.CandidateFeedback.NOT_MINE)";

    Optional<Candidate> findBySearchCardIdAndPoliceItemId(Long searchCardId, Long policeItemId);

    boolean existsBySearchCardIdAndAssessedAnalysisIdAndMatchNoticePendingTrue(Long cardId, Long analysisId);

    interface ItemIdentity {
        PoliceItemSource getSource();
        String getManagementNo();
        int getItemSequence();
    }

    // Custody checks also cover candidates without a picture or outside today's collection window.
    @Query("""
            select i.source as source, i.managementNo as managementNo, i.itemSequence as itemSequence
            from Candidate c join c.policeItem i
            where c.searchCard.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.ACTIVE
              and c.searchCard.searchExpiresAt >= :now and c.totalScore is not null
            """ + " and " + CURRENT + " and " + INCLUDED
            + " group by i.source, i.managementNo, i.itemSequence order by max(c.totalScore) desc, min(c.id)")
    Stream<ItemIdentity> streamCustodyCandidates(@Param("now") LocalDateTime now);

    interface PhotoCandidate extends ItemIdentity {
        Long getCardId();
    }

    // Match the visible ranking, but never spend the photo budget on a partial comparison.
    @Query("""
            select c.searchCard.id as cardId, c.policeItem.source as source,
                   c.policeItem.managementNo as managementNo, c.policeItem.itemSequence as itemSequence
            from Candidate c
            where c.searchCard.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.ACTIVE
              and c.searchCard.searchExpiresAt >= :now and c.totalScore > 0
              and (c.policeItem.foundDate is null or c.policeItem.foundDate >= c.searchCard.lostDate)
              and not exists (select t.id from MatchingTask t where t.scanSince is not null)
              and not exists (select t.id from MatchingTask t where t.cardId = c.searchCard.id
                  and t.analysisId = c.searchCard.analysisId)
              and not exists (select p.id from Candidate p where p.searchCard = c.searchCard
                  and p.assessedAnalysisId = c.searchCard.analysisId and p.matchNoticePending = true)
            """ + " and " + CURRENT + " and " + INCLUDED
            + " order by c.totalScore desc, case when c.policeItem.foundDate is null then 1 else 0 end,"
            + " c.policeItem.foundDate desc, c.id asc")
    Stream<PhotoCandidate> streamPhotoCandidates(@Param("now") LocalDateTime now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Candidate c set c.matchNoticePending = false, c.version = c.version + 1 "
            + "where c.searchCard.id = :cardId and c.matchNoticePending = true")
    void clearPendingNotices(long cardId);

    @Query("select c.policeItem.id from Candidate c where c.searchCard.id = :cardId"
            + " and c.policeItem.id in :itemIds and " + CURRENT)
    List<Long> findCurrentItemIds(@Param("cardId") Long cardId, @Param("itemIds") Collection<Long> itemIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<Candidate> findBySearchCardIdAndPoliceItemIdInOrderByIdAsc(Long cardId, Collection<Long> ids);

    @Query("select c.searchCard.id as searchCardId, count(c) as candidateCount, max(c.totalScore) as bestCandidateScore"
            + " from Candidate c where c.searchCard.userId = :userId and c.searchCard.id in :cardIds and "
            + CURRENT + " and " + INCLUDED + " and c.totalScore is not null group by c.searchCard.id")
    List<CandidateSummaryProjection> summarizeByCardIds(@Param("userId") Long userId,
                                                       @Param("cardIds") Collection<Long> cardIds);

    @EntityGraph(attributePaths = {"searchCard", "policeItem"})
    @Query("select c from Candidate c where c.searchCard.userId = :userId and "
            + " c.searchCard.status = com.dasifind.backend.domain.searchcard.model.SearchCardStatus.ACTIVE"
            + " and c.searchCard.searchExpiresAt >= :now and c.viewedAt is null and "
            + CURRENT + " and " + INCLUDED + " and c.totalScore is not null"
            + " order by c.totalScore desc, case when c.policeItem.foundDate is null then 1 else 0 end,"
            + " c.policeItem.foundDate desc, c.id asc")
    List<Candidate> findNewForHome(@Param("userId") Long userId, @Param("now") LocalDateTime now, Pageable pageable);

    @EntityGraph(attributePaths = {"searchCard", "policeItem"})
    @Query(value = "select c from Candidate c where c.searchCard.id = :cardId and " + CURRENT
            + " and c.totalScore is not null and (:minScore is null or c.totalScore >= :minScore)"
            + " and (:includeExcluded = true or " + INCLUDED + ")"
            + " order by c.totalScore desc, case when c.policeItem.foundDate is null then 1 else 0 end,"
            + " c.policeItem.foundDate desc, c.id asc",
            countQuery = "select count(c) from Candidate c where c.searchCard.id = :cardId and " + CURRENT
            + " and c.totalScore is not null and (:minScore is null or c.totalScore >= :minScore)"
            + " and (:includeExcluded = true or " + INCLUDED + ")")
    Page<Candidate> findVisiblePage(@Param("cardId") Long cardId, @Param("minScore") BigDecimal minScore,
                                   @Param("includeExcluded") boolean includeExcluded, Pageable pageable);

    @EntityGraph(attributePaths = {"searchCard", "policeItem"})
    @Query("select c from Candidate c where c.id = :id")
    Optional<Candidate> findWithItemsById(@Param("id") Long id);

    // Serialize exclusions with the final ranking check. Lock the card before the candidate.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select card from SearchCard card where card.id = (select c.searchCard.id from Candidate c where c.id = :id)")
    Optional<SearchCard> lockCardForFeedback(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Candidate c where c.id = :id")
    Optional<Candidate> findByIdForUpdate(@Param("id") Long id);

    @Query("select count(c) from Candidate c where c.searchCard.id = :cardId and " + CURRENT
            + " and " + INCLUDED + """
             and (c.totalScore > :score or (c.totalScore = :score and (
                 (:date is null and c.policeItem.foundDate is not null)
                 or c.policeItem.foundDate > :date
                 or (((:date is null and c.policeItem.foundDate is null) or c.policeItem.foundDate = :date)
                     and c.id < :id))))
            """)
    long countAhead(@Param("cardId") Long cardId, @Param("score") BigDecimal score,
                    @Param("date") LocalDate date, @Param("id") Long id);
}
