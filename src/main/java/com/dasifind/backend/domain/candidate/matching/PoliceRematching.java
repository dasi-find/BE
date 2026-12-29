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
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

/** The DB holds the work. A scanner can restart at card zero because current assessments are skipped. */
@Service
@RequiredArgsConstructor
class PoliceRematching {
    private static final Logger log = LoggerFactory.getLogger(PoliceRematching.class);
    private static final int PAGE = 64;
    private final AiAnalysisProperties ai;
    private final SearchCardRepository cards;
    private final CardMatching matching;
    private final MatchingStore store;
    private final MatchingTaskRepository tasks;

    private final ArrayDeque<Long> page = new ArrayDeque<>();
    private List<Long> scanIds;
    private LocalDateTime scanSince;
    private long afterCard;
    private long afterItem;
    private boolean running;
    private boolean requested;
    private boolean retried;
    private boolean failed;

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void persist(SnapshotImported snapshot) {
        if (ai.isConfigured()) tasks.save(new MatchingTask(snapshot.startedAt()));
    }

    @TransactionalEventListener
    public void imported(SnapshotImported ignored) {
        schedule();
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 10000)
    public synchronized void schedule() {
        if (!ai.isConfigured()) return;
        if (running) {
            requested = true;
            return;
        }
        running = true;
        enqueue();
    }

    private synchronized void enqueue() {
        try {
            matching.enqueue(this::step);
        } catch (RejectedExecutionException busy) {
            reset();
            log.warn("Police rematching retained for the next scheduled recovery");
        }
    }

    private void step() {
        try {
            if (scanIds == null) {
                var pending = tasks.findByScanSinceIsNotNullOrderByIdAsc(PageRequest.ofSize(PAGE));
                if (pending.isEmpty()) {
                    finished(false);
                    return;
                }
                scanIds = pending.stream().map(MatchingTask::getId).toList();
                scanSince = pending.stream().map(MatchingTask::getScanSince)
                        .min(LocalDateTime::compareTo).orElseThrow();
            }
            if (page.isEmpty()) {
                page.addAll(cards.findActiveIdsAfter(afterCard, LocalDateTime.now(), PageRequest.ofSize(PAGE)));
                if (page.isEmpty()) {
                    // Delete exactly what this worker observed, never a concurrently committed snapshot.
                    if (!failed) tasks.deleteByIdIn(scanIds);
                    finished(!failed && scanIds.size() == PAGE);
                    return;
                }
            }
            long cardId = page.getFirst();
            var batch = store.prepareUpdates(cardId, afterItem, scanSince);
            if (batch != null) {
                store.applyUpdates(batch, matching.rank(batch));
                afterItem = batch.versions().keySet().stream().mapToLong(Long::longValue).max().orElseThrow();
            }
            if (batch == null || batch.versions().size() < PoliceShortlist.LIMIT) {
                // Even an empty page can have a committed, unannounced batch after a restart.
                store.finishUpdates(cardId);
                nextCard();
            }
            retried = false;
        } catch (RuntimeException failure) {
            boolean retry = !retried && CardMatching.isTemporary(failure);
            log.warn("Police rematching failed for card {} ({}), retry={}", page.peekFirst(),
                    failure.getClass().getSimpleName(), retry);
            retried = retry;
            if (!retry) {
                failed = true;
                if (page.isEmpty()) {
                    finished(false);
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

    private synchronized void finished(boolean more) {
        boolean wake = requested || more;
        reset();
        if (wake) schedule();
    }

    private void reset() {
        page.clear();
        scanIds = null;
        afterCard = 0;
        afterItem = 0;
        retried = false;
        failed = false;
        requested = false;
        running = false;
    }
}
