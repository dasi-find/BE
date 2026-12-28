package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.entity.CandidateEvidence;
import com.dasifind.backend.domain.candidate.model.EvidenceType;
import com.dasifind.backend.domain.candidate.model.ScoreElement;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.notification.entity.Notification;
import com.dasifind.backend.domain.notification.mail.CandidateMailRequested;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
@RequiredArgsConstructor
class CandidateAlerts {
    private final CandidateRepository candidates;
    private final NotificationRepository notifications;
    private final UserRepository users;
    private final ApplicationEventPublisher events;

    // MatchingStore holds the card's write lock through both the history check and insert.
    void create(SearchCard card, Set<Long> changed) {
        if (changed.isEmpty()) return;
        var top = candidates.findVisiblePage(card.getId(), null, false, PageRequest.of(0, MatchingStore.TOP))
                .getContent().stream()
                .filter(c -> changed.contains(c.getId()) && !c.isNotificationSuppressed())
                .toList();
        if (top.isEmpty()) return;
        var notified = notifications.findNotifiedCandidateIds(top.stream().map(Candidate::getId).toList());
        var user = users.findById(card.getUserId()).orElseThrow();
        var entries = new ArrayList<CandidateMailRequested.Entry>();
        var now = LocalDateTime.now();
        if (!card.isActiveAt(now)) return;
        for (var candidate : top) {
            if (notified.contains(candidate.getId())) continue;
            var reasons = reasons(candidate);
            if (reasons.size() < 2) continue;
            var notice = notifications.save(Notification.forCandidate(user, candidate, "유사한 습득물 후보가 있어요",
                    message(candidate, reasons), now));
            entries.add(new CandidateMailRequested.Entry(notice.getId(), candidate.getId(),
                    candidate.getAssessedPoliceItemVersion()));
        }
        if (user.isEmailNotificationEnabled() && !entries.isEmpty()) {
            events.publishEvent(new CandidateMailRequested(card.getId(), card.getAnalysisId(), entries));
        }
    }

    // Text policy v1 emits one fact each for name, color and category. A date alone is not item evidence.
    private static List<String> reasons(Candidate candidate) {
        var date = candidate.getPoliceItem().getFoundDate();
        if (!Assessment.POLICY.equals(candidate.getScorePolicyVersion()) || candidate.getTotalScore().signum() <= 0
                || candidate.getEvidenceCoverage().signum() <= 0
                || (date != null && date.isBefore(candidate.getSearchCard().getLostDate()))) return List.of();
        return candidate.getEvidence().stream()
                .filter(e -> e.getType() == EvidenceType.MATCH)
                .filter(e -> e.getElement() == ScoreElement.TEXT || e.getElement() == ScoreElement.ATTRIBUTE)
                .filter(e -> candidate.getScores().valueOf(e.getElement()).signum() > 0)
                .map(CandidateEvidence::getMessage).distinct().toList();
    }

    private static String message(Candidate candidate, List<String> reasons) {
        var police = candidate.getPoliceItem();
        var score = candidate.getTotalScore().setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        var coverage = candidate.getEvidenceCoverage().movePointRight(2).setScale(0, RoundingMode.HALF_UP);
        return "‘%s’ 수색카드의 후보 ‘%s’ · 적합도 %s점 · 근거 충족도 %s%% · 보관기관 %s\n%s".formatted(
                label(candidate.getSearchCard().getItemName()), label(police.getItemName()), score, coverage,
                label(police.getStoragePlace()), String.join(" ", reasons));
    }

    // Labels also appear in plain-text mail. Only the separately generated detail links should be clickable.
    private static String label(String value) {
        if (value == null) return "정보 없음";
        String plain = value.replaceAll("[^\\p{L}\\p{M}\\p{N}()_-]+", " ").strip();
        return plain.isEmpty() ? "정보 없음" : plain;
    }
}
