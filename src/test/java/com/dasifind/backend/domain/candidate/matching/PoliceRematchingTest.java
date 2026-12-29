package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.policeitem.importer.PoliceItemImporter.SnapshotImported;
import com.dasifind.backend.domain.searchcard.analysis.config.AiAnalysisProperties;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import static org.mockito.Mockito.*;

class PoliceRematchingTest {
    @Test
    void restartsFromTheFirstCardAfterQueueSaturationAndAnotherImport() {
        var ai = mock(AiAnalysisProperties.class);
        when(ai.isConfigured()).thenReturn(true);
        var cards = mock(SearchCardRepository.class);
        when(cards.findActiveIdsAfter(eq(0L), any(), any())).thenReturn(List.of(1L, 2L));
        var worker = mock(CardMatching.class);
        var tasks = new ArrayDeque<Runnable>();
        doAnswer(call -> tasks.add(call.getArgument(0)))
                .doThrow(new RejectedExecutionException())
                .doAnswer(call -> tasks.add(call.getArgument(0))).when(worker).enqueue(any());
        var store = mock(MatchingStore.class);
        var jobs = mock(MatchingTaskRepository.class);
        var job = new PoliceRematching(ai, cards, worker, store, jobs);
        var startedAt = LocalDateTime.now();
        var first = new MatchingTask(startedAt);
        var second = new MatchingTask(startedAt.plusMinutes(1));
        when(jobs.findByScanSinceIsNotNullOrderByIdAsc(any())).thenReturn(List.of(first))
                .thenReturn(List.of(first, second));
        job.imported(new SnapshotImported(startedAt));
        tasks.removeFirst().run();
        verify(jobs, never()).deleteByIdIn(any());
        job.imported(new SnapshotImported(startedAt.plusMinutes(1)));
        tasks.removeFirst().run();
        verify(store, times(2)).prepareUpdates(1L, 0L, startedAt);
    }
}
