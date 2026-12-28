package com.dasifind.backend.domain.notification.mail;

import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import jakarta.persistence.*;
import lombok.Getter;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Entity
@Table(name = "candidate_mail_task")
class CandidateMailTask {
    enum Status { PENDING, SENDING, SENT, SKIPPED, FAILED, UNCERTAIN }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Getter
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "search_card_id")
    @OnDelete(action = OnDeleteAction.CASCADE)
    private SearchCard card;

    @Column(nullable = false)
    private Long analysisId;

    @ElementCollection
    @CollectionTable(name = "candidate_mail_entry", joinColumns = @JoinColumn(name = "task_id"),
            uniqueConstraints = @UniqueConstraint(columnNames = "notification_id"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    private Set<CandidateMailRequested.Entry> entries = new LinkedHashSet<>();

    @Getter
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(nullable = false)
    private LocalDateTime updatedAt;

    protected CandidateMailTask() {}

    CandidateMailTask(SearchCard card, CandidateMailRequested request) {
        this.card = card;
        this.analysisId = request.analysisId();
        entries.addAll(request.entries());
        mark(Status.PENDING);
    }

    CandidateMailRequested request() {
        return new CandidateMailRequested(card.getId(), analysisId, List.copyOf(entries));
    }

    void mark(Status next) {
        status = next;
        updatedAt = LocalDateTime.now();
    }
}
