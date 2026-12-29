package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import jakarta.persistence.*;
import lombok.Getter;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.LocalDateTime;

/** Presence means unfinished. Only the card version or snapshot boundary is persisted. */
@Entity
@Table(name = "matching_task")
class MatchingTask {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Getter
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "search_card_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    private SearchCard card;
    @Column(name = "search_card_id", insertable = false, updatable = false)
    private Long cardId;
    private Long analysisId;
    @Getter
    private LocalDateTime scanSince;

    protected MatchingTask() {}

    MatchingTask(SearchCard card) {
        this.card = card;
        this.cardId = card.getId();
        this.analysisId = card.getAnalysisId();
    }

    MatchingTask(LocalDateTime scanSince) {
        this.scanSince = scanSince;
    }

    CardMatching.Requested request() {
        return new CardMatching.Requested(cardId, analysisId);
    }
}
