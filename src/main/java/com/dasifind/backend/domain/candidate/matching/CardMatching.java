package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.searchcard.analysis.config.AiAnalysisProperties;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Only IDs cross the commit boundary. A slow ranking request must not hold the card transaction. */
@Service
public class CardMatching {
    private static final Logger log = LoggerFactory.getLogger(CardMatching.class);
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), Thread.ofPlatform().name("candidate-ranking-", 1).factory());
    private final ApplicationEventPublisher events;
    private final AiAnalysisProperties ai;
    private final MatchingStore store;
    private final RankingClient client;
    private final MatchingTaskRepository tasks;
    private long recoveryCursor;

    record Queued(long id) {}

    record Requested(Long cardId, Long analysisId) {
        boolean current(SearchCard card) {
            return card != null && analysisId.equals(card.getAnalysisId())
                    && card.isActiveAt(java.time.LocalDateTime.now());
        }
    }

    CardMatching(ApplicationEventPublisher events, AiAnalysisProperties ai, MatchingStore store, RankingClient client,
                 MatchingTaskRepository tasks) {
        this.events = events;
        this.ai = ai;
        this.store = store;
        this.client = client;
        this.tasks = tasks;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean request(SearchCard card) {
        card.queueMatching();
        var task = tasks.save(new MatchingTask(card));
        // Keep the task even when no ranking endpoint is configured yet.
        if (!ai.isConfigured()) return false;
        events.publishEvent(new Queued(task.getId()));
        return true;
    }

    @TransactionalEventListener
    public void afterCommit(Queued task) {
        submit(task.id(), true);
    }

    @Scheduled(initialDelay = 10000, fixedDelay = 60000)
    public synchronized void recover() {
        if (!ai.isConfigured()) return;
        // Bound the number of signals and avoid starving later cards after persistent failures.
        var ids = tasks.pendingCards(recoveryCursor, PageRequest.ofSize(64));
        for (long id : ids) {
            if (!submit(id, true)) return;
            recoveryCursor = id;
        }
        if (ids.size() < 64) recoveryCursor = 0;
    }

    void enqueue(Runnable task) {
        worker.execute(task);
    }

    RankingClient.Response rank(MatchingStore.Batch batch) {
        return client.rank(batch.request());
    }

    static boolean isTemporary(RuntimeException failure) {
        return failure instanceof ResourceAccessException
                || failure instanceof TransientDataAccessException
                || (failure instanceof RestClientResponseException http && http.getStatusCode().is5xxServerError());
    }

    private boolean submit(long id, boolean retry) {
        try {
            enqueue(() -> {
                Requested key = null;
                try {
                    var task = tasks.findById(id).orElse(null);
                    if (task == null) return;
                    key = task.request();
                    if (store.startInitial(key)) {
                        var batch = store.prepare(key);
                        if (batch != null) store.apply(batch, rank(batch));
                    }
                    // A crash before completion is safe. prepare skips committed scores on replay.
                    store.finishInitial(id, key);
                } catch (RuntimeException failure) {
                    // Never log upstream bodies, the user's text, or credentials.
                    boolean temporary = isTemporary(failure);
                    log.warn("Candidate ranking failed for task {} ({}), retry={}", id,
                            failure.getClass().getSimpleName(), retry && temporary);
                    if (retry && temporary && submit(id, false)) return;
                    if (key != null) {
                        try {
                            store.failInitial(key);
                        } catch (RuntimeException unavailable) {
                            log.warn("Could not record ranking failure, retaining task {}", id);
                        }
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException saturated) {
            log.warn("Candidate ranking queue unavailable, retaining task {}", id);
            return false;
        }
    }

    @PreDestroy
    void close() {
        worker.shutdownNow();
    }
}
