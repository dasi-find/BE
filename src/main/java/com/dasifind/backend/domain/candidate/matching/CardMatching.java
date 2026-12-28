package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.searchcard.analysis.config.AiAnalysisProperties;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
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

    record Requested(Long cardId, Long analysisId) {
        boolean current(SearchCard card) {
            return card != null && analysisId.equals(card.getAnalysisId())
                    && card.isActiveAt(java.time.LocalDateTime.now());
        }
    }

    CardMatching(ApplicationEventPublisher events, AiAnalysisProperties ai, MatchingStore store, RankingClient client) {
        this.events = events;
        this.ai = ai;
        this.store = store;
        this.client = client;
    }

    public boolean request(SearchCard card) {
        if (!ai.isConfigured()) return false;
        events.publishEvent(new Requested(card.getId(), card.getAnalysisId()));
        return true;
    }

    @TransactionalEventListener
    public void afterCommit(Requested request) {
        submit(request, true);
    }

    void enqueue(Runnable task) {
        worker.execute(task);
    }

    void rank(MatchingStore.Batch batch) {
        var ranking = client.rank(batch.request());
        store.apply(batch, ranking);
    }

    static boolean isTemporary(RuntimeException failure) {
        return failure instanceof ResourceAccessException
                || failure instanceof TransientDataAccessException
                || (failure instanceof RestClientResponseException http && http.getStatusCode().is5xxServerError());
    }

    private void submit(Requested request, boolean retry) {
        try {
            worker.execute(() -> {
                try {
                    var batch = store.prepare(request);
                    if (batch == null) return;
                    rank(batch);
                } catch (RuntimeException failure) {
                    // Never log upstream bodies, the user's text, or credentials.
                    boolean temporary = isTemporary(failure);
                    log.warn("Candidate ranking failed for card {} ({}), retry={}", request.cardId(),
                            failure.getClass().getSimpleName(), retry && temporary);
                    if (retry && temporary) submit(request, false);
                }
            });
        } catch (RejectedExecutionException saturated) {
            log.warn("Candidate ranking queue unavailable for card {}", request.cardId());
        }
    }

    @PreDestroy
    void close() {
        worker.shutdownNow();
    }
}
