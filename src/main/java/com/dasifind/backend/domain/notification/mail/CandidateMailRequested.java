package com.dasifind.backend.domain.notification.mail;

import java.util.List;

/** One committed card update, with no addresses, message text or attached entities. */
public record CandidateMailRequested(Long cardId, Long analysisId, List<Entry> entries) {
    public CandidateMailRequested {
        entries = List.copyOf(entries);
    }

    public record Entry(Long notificationId, Long candidateId, Long policeItemVersion) {}
}
