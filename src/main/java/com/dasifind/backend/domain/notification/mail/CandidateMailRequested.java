package com.dasifind.backend.domain.notification.mail;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.util.List;

/** One committed card update, with no addresses, message text or attached entities. */
public record CandidateMailRequested(Long cardId, Long analysisId, List<Entry> entries) {
    public CandidateMailRequested {
        entries = List.copyOf(entries);
    }

    @Embeddable
    public record Entry(@Column(name = "notification_id", nullable = false) Long notificationId,
                        @Column(name = "candidate_id", nullable = false) Long candidateId,
                        @Column(name = "police_item_version", nullable = false) Long policeItemVersion) {}
}
