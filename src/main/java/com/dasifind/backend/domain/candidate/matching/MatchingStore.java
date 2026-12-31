package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.model.MatchingStatus.State;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
class MatchingStore {
    static final int TOP = 5;
    private final SearchCardRepository cards;
    private final SearchCardAnalysisRepository analyses;
    private final PoliceShortlist shortlist;
    private final PoliceItemRepository items;
    private final CandidateRepository candidates;
    private final RankingPhotos photos;
    private final CandidateAlerts alerts;
    private final MatchingTaskRepository tasks;

    @EventListener(ApplicationStartedEvent.class)
    @Transactional
    public void requeueInterrupted() {
        cards.requeueInterruptedMatching();
    }

    // Each transition locks just the current analysis. Never keep a DB lock across the AI call.
    @Transactional
    public boolean startInitial(CardMatching.Requested key) {
        var card = cards.findByIdForUpdate(key.cardId()).orElse(null);
        if (!key.current(card)) return false;
        card.markInitialMatch(State.RUNNING);
        return true;
    }

    @Transactional
    public void finishInitial(long taskId, CardMatching.Requested key) {
        cards.findByIdForUpdate(key.cardId()).filter(key::current)
                .ifPresent(card -> card.markInitialMatch(State.COMPLETED));
        tasks.deleteById(taskId);
    }

    @Transactional
    public void failInitial(CardMatching.Requested key) {
        cards.findByIdForUpdate(key.cardId()).filter(key::current)
                .ifPresent(card -> card.markInitialMatch(State.FAILED));
    }

    @Transactional
    public boolean markRefresh(CardMatching.Requested key, State state) {
        var card = cards.findByIdForUpdate(key.cardId()).orElse(null);
        if (!key.current(card)) return false;
        card.markRefreshMatch(state);
        return true;
    }

    record Batch(CardMatching.Requested key, String preprocessing, Map<Long, Long> versions,
                 RankingClient.Request request) {}

    @Transactional(readOnly = true)
    public Batch prepare(CardMatching.Requested key) {
        var card = cards.findById(key.cardId()).orElse(null);
        if (!key.current(card)) return null;
        var found = shortlist.select(card);
        if (found.isEmpty()) return null;
        // An import may already have covered part of this card's initial shortlist.
        var current = candidates.findCurrentItemIds(card.getId(), found.stream().map(PoliceItem::getId).toList());
        return prepare(key, card, found.stream().filter(item -> !current.contains(item.getId())).toList());
    }

    @Transactional(readOnly = true)
    public Batch prepareUpdates(long cardId, long afterItemId, LocalDateTime scanSince) {
        var card = cards.findById(cardId).orElse(null);
        if (card == null || !card.isActiveAt(LocalDateTime.now())) return null;
        var key = new CardMatching.Requested(cardId, card.getAnalysisId());
        return prepare(key, card, shortlist.select(card, new PoliceShortlist.Updates(afterItemId, scanSince)));
    }

    private Batch prepare(CardMatching.Requested key, SearchCard card, List<PoliceItem> found) {
        if (found.isEmpty()) return null;
        var analysis = analyses.findById(key.analysisId()).orElse(null);
        if (analysis == null) return null;
        var request = new RankingClient.Request(MatchingInputs.search(card),
                found.stream().map(MatchingInputs::found).toList(), TOP, Math.max(TOP, found.size()),
                photos.snapshot(card, found));
        var versions = found.stream().collect(Collectors.toUnmodifiableMap(PoliceItem::getId, PoliceItem::getVersion));
        return new Batch(key, analysis.getModelVersion(), versions, request);
    }

    @Transactional
    public void apply(Batch batch, RankingClient.Response response) {
        // Never consume an unfinished import's notices in a competing initial request.
        var key = batch.key();
        boolean defer = hasPending(key.cardId(), key.analysisId());
        applyUpdates(batch, response);
        if (!defer) {
            cards.findByIdForUpdate(key.cardId()).filter(key::current).ifPresent(this::finishNotices);
        }
    }

    @Transactional
    public void finishUpdates(long cardId) {
        cards.findByIdForUpdate(cardId).ifPresent(card -> {
            card.finishRefreshMatch();
            finishNotices(card);
        });
    }

    private void finishNotices(SearchCard card) {
        if (!hasPending(card.getId(), card.getAnalysisId())) return;
        if (card.isActiveAt(LocalDateTime.now())) alerts.create(card);
        candidates.clearPendingNotices(card.getId());
    }

    private boolean hasPending(long cardId, long analysisId) {
        return candidates.existsBySearchCardIdAndAssessedAnalysisIdAndMatchNoticePendingTrue(cardId, analysisId);
    }

    @Transactional
    public void applyUpdates(Batch batch, RankingClient.Response response) {
        var request = batch.request();
        if (response == null || !request.search().searchId().equals(response.searchId())
                || response.modelVersion() == null || response.modelVersion().isBlank()
                || response.modelVersion().length() > 100 || response.topCandidates() == null
                || response.topCandidates().size() != batch.versions().size()) {
            throw new IllegalArgumentException("Invalid ranking response");
        }
        var results = new HashMap<Long, Assessment>();
        for (var ranked : response.topCandidates()) {
            long id = Long.parseLong(ranked.itemId());
            if (!Long.toString(id).equals(ranked.itemId()) || !batch.versions().containsKey(id)
                    || results.put(id, Assessment.of(ranked)) != null) {
                throw new IllegalArgumentException("Unexpected or duplicate item");
            }
        }

        var card = cards.findByIdForUpdate(batch.key().cardId()).orElse(null);
        if (!batch.key().current(card)) return;
        var ids = batch.versions().keySet();
        var locked = items.findAllByIdInOrderByIdAsc(ids);
        Map<Long, Candidate> previous = candidates.findBySearchCardIdAndPoliceItemIdInOrderByIdAsc(card.getId(), ids)
                .stream().collect(Collectors.toMap(c -> c.getPoliceItem().getId(), Function.identity()));
        var now = LocalDateTime.now();
        if (!card.isActiveAt(now)) return;
        // Page and exclude at read time so feedback can be undone and the next candidate can move up.
        for (var item : locked) {
            if (item.isCustodyEnded() || item.getVersion() != batch.versions().get(item.getId())) continue;
            var score = results.get(item.getId());
            if (score.total() == null) continue;
            var evidence = score.evidence(card, item);
            var existing = previous.get(item.getId());
            if (existing == null) {
                existing = candidates.save(Candidate.create(card, item, score.scores(), score.total(), score.coverage(),
                        response.modelVersion(), batch.preprocessing(), score.policy(), evidence, now));
            } else {
                existing.replaceAssessment(score.scores(), score.total(), score.coverage(),
                        response.modelVersion(), batch.preprocessing(), score.policy(), evidence, now);
            }
            existing.deferNotice();
        }
    }
}
