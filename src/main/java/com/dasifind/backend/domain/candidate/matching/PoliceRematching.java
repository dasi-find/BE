package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.policeitem.importer.PoliceItemImporter.SnapshotImported;
import com.dasifind.backend.domain.searchcard.analysis.config.AiAnalysisProperties;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.RejectedExecutionException;

/** Coalesce imports. At most one scan task competes with interactive requests for the AI worker. */
@Service
@RequiredArgsConstructor
class PoliceRematching {
    private static final Logger log = LoggerFactory.getLogger(PoliceRematching.class);
    private final AiAnalysisProperties ai;
    private final SearchCardRepository cards;
    private final CardMatching matching;
    private final MatchingStore store;

    private final ArrayDeque<Long> page = new ArrayDeque<>();
    // Keep only unfinished cards between imports. Completed assessments are skipped on replay.
    private record Pending(CardMatching.Requested key, Set<Long> changed) {}
    private final TreeMap<Long, Pending> pendingAlerts = new TreeMap<>();
    private long afterCard;
    private long afterItem;
    // Keep overlapping imports until their own complete scan, even if a queue submission fails.
    private LocalDateTime pendingSince;
    private LocalDateTime scanSince;
    private boolean running;
    private boolean retried;

    @TransactionalEventListener
    public synchronized void imported(SnapshotImported snapshot) {
        if (!ai.isConfigured()) return;
        if (pendingSince == null || snapshot.startedAt().isBefore(pendingSince)) {
            pendingSince = snapshot.startedAt();
        }
        schedule();
    }

    // Also restart a scan if an interactive burst filled the bounded queue.
    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public synchronized void schedule() {
        if (running || pendingSince == null) return;
        scanSince = pendingSince;
        pendingSince = null;
        running = true;
        enqueue();
    }

    private synchronized void enqueue() {
        try {
            matching.enqueue(this::step);
        } catch (RejectedExecutionException busy) {
            if (pendingSince == null || scanSince.isBefore(pendingSince)) pendingSince = scanSince;
            reset();
            log.warn("Police rematching deferred until the ranking worker is available");
        }
    }

    private void step() {
        try {
            if (page.isEmpty()) {
                page.addAll(cards.findActiveIdsAfter(afterCard, LocalDateTime.now(), PageRequest.of(0, 64)));
                if (page.isEmpty()) {
                    pendingAlerts.tailMap(afterCard, false).clear();
                    finished();
                    return;
                }
            }
            long cardId = page.getFirst();
            // Cards skipped by the active-card query have closed, expired or been deleted.
            pendingAlerts.subMap(afterCard, false, cardId, false).clear();
            var pending = pendingAlerts.get(cardId);
            var batch = store.prepareUpdates(cardId, afterItem, scanSince);
            if (batch != null) {
                if (pending == null || !pending.key().equals(batch.key())) {
                    pending = new Pending(batch.key(), new HashSet<>());
                    pendingAlerts.put(cardId, pending);
                }
                pending.changed().addAll(store.applyUpdates(batch, matching.rank(batch)));
                afterItem = batch.versions().keySet().stream().mapToLong(Long::longValue).max().orElseThrow();
            }
            if (batch == null || batch.versions().size() < PoliceShortlist.LIMIT) {
                // A full final batch is followed by an empty page. Notify once for the entire card.
                if (pending != null) {
                    store.finishUpdates(pending.key(), pending.changed());
                    pendingAlerts.remove(cardId);
                }
                nextCard();
            }
            retried = false;
        } catch (RuntimeException failure) {
            boolean retry = !retried && CardMatching.isTemporary(failure);
            log.warn("Police rematching failed for card {} ({}), retry={}", page.peekFirst(),
                    failure.getClass().getSimpleName(), retry);
            retried = retry;
            if (!retry) {
                if (page.isEmpty()) {
                    finished();
                    return;
                }
                nextCard();
            }
        }
        // Yield between batches so card registrations do not wait for a full snapshot.
        enqueue();
    }

    private void nextCard() {
        afterCard = page.removeFirst();
        afterItem = 0;
    }

    private synchronized void finished() {
        reset();
        schedule();
    }

    private void reset() {
        page.clear();
        afterCard = 0;
        afterItem = 0;
        retried = false;
        running = false;
    }
}
