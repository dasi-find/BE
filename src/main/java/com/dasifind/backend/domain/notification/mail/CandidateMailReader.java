package com.dasifind.backend.domain.notification.mail;

import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Component
@RequiredArgsConstructor
class CandidateMailReader {
    private final SearchCardRepository cards;
    private final CandidateRepository candidates;
    private final UserRepository users;
    private final NotificationRepository notifications;

    record Digest(String email, List<String> sections) {}

    @Transactional(readOnly = true)
    public Digest read(CandidateMailRequested request, String origin) {
        var card = cards.findById(request.cardId()).orElse(null);
        if (card == null || !card.isActiveAt(LocalDateTime.now())
                || !request.analysisId().equals(card.getAnalysisId())) return null;
        var user = users.findById(card.getUserId()).orElse(null);
        if (user == null || !user.isEmailNotificationEnabled()) return null;
        var notices = notifications.findAllById(request.entries().stream()
                .map(CandidateMailRequested.Entry::notificationId).toList());
        var sections = new ArrayList<String>();
        for (var candidate : candidates.findVisiblePage(card.getId(), null, false, PageRequest.of(0, 5))) {
            if (candidate.isNotificationSuppressed() || !candidate.isCurrentAssessment()) continue;
            var entry = request.entries().stream().filter(e -> candidate.getId().equals(e.candidateId())
                    && Objects.equals(e.policeItemVersion(), candidate.getAssessedPoliceItemVersion()))
                    .findFirst().orElse(null);
            if (entry == null) continue;
            notices.stream().filter(n -> n.getId().equals(entry.notificationId())
                    && n.getUser().getId().equals(user.getId()) && n.getCandidate() != null
                    && n.getCandidate().getId().equals(candidate.getId())).findFirst()
                    .ifPresent(n -> sections.add(n.getMessage() + "\n후보 보기  " + origin + "/candidates/" + candidate.getId()));
        }
        return sections.isEmpty() ? null : new Digest(user.getEmail(), sections);
    }
}
