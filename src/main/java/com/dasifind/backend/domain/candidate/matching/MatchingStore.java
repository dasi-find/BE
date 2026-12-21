package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
class MatchingStore {
    private static final int TOP = 5;
    private final SearchCardRepository cards;
    private final SearchCardAnalysisRepository analyses;
    private final PoliceShortlist shortlist;
    private final PoliceItemRepository items;
    private final CandidateRepository candidates;

    record Batch(CardMatching.Requested key, String preprocessing, Map<Long, Long> versions,
                 RankingClient.Request request) {}

    @Transactional(readOnly = true)
    public Batch prepare(CardMatching.Requested key) {
        var card = cards.findById(key.cardId()).orElse(null);
        if (!key.current(card)) return null;
        var found = shortlist.select(card);
        if (found.isEmpty()) return null;
        var analysis = analyses.findById(key.analysisId()).orElse(null);
        if (analysis == null) return null;
        var request = new RankingClient.Request(MatchingInputs.search(card),
                found.stream().map(MatchingInputs::found).toList(), TOP, Math.max(TOP, found.size()));
        var versions = found.stream().collect(Collectors.toUnmodifiableMap(PoliceItem::getId, PoliceItem::getVersion));
        return new Batch(key, analysis.getModelVersion(), versions, request);
    }

    @Transactional
    public void apply(Batch batch, RankingClient.Response response) {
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
            if (item.getVersion() != batch.versions().get(item.getId())) continue;
            var score = results.get(item.getId());
            if (score.total() == null) continue;
            var evidence = score.evidence(card, item);
            var existing = previous.get(item.getId());
            if (existing == null) {
                candidates.save(Candidate.create(card, item, score.scores(), score.total(), score.coverage(),
                        response.modelVersion(), batch.preprocessing(), Assessment.POLICY, evidence, now));
            } else {
                existing.replaceAssessment(score.scores(), score.total(), score.coverage(),
                        response.modelVersion(), batch.preprocessing(), Assessment.POLICY, evidence, now);
            }
        }
    }
}
