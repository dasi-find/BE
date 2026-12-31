package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.model.CandidateFeedback;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.candidate.service.CandidateInteractionService;
import com.dasifind.backend.domain.notification.entity.Notification;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.importer.PoliceItemImporter;
import com.dasifind.backend.domain.policeitem.model.PoliceItemDetails;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.model.SearchCardCloseReason;
import com.dasifind.backend.domain.searchcard.model.MatchingStatus;
import com.dasifind.backend.domain.searchcard.model.MatchingStatus.State;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "app.ai.analysis.base-url=http://127.0.0.1:18091",
        "spring.mail.username=test@example.org", "spring.mail.password=test-only",
        "app.mail.from=test@example.org", "app.cors.allowed-origins=https://refind.example.org",
        "spring.datasource.url=jdbc:h2:mem:police_rematching;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE"
})
@ActiveProfiles("test")
class PoliceRematchingIntegrationTest {
    @Autowired PoliceItemImporter importer;
    @Autowired NotificationRepository notifications;
    @Autowired MatchingStore store;
    @Autowired MatchingTaskRepository tasks;
    @Autowired PoliceRematching rematching;
    @Autowired CardMatching matching;
    @Autowired PoliceItemRepository items;
    @Autowired UserRepository users;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired SearchCardRepository cards;
    @Autowired CandidateRepository candidates;
    @Autowired CandidateInteractionService interaction;
    @Autowired TransactionTemplate tx;
    @MockitoBean RankingClient client;
    @MockitoBean JavaMailSender mail;
    @TempDir Path folder;
    private long userId;

    @BeforeEach
    void setup() {
        userId = users.saveAndFlush(User.create(java.util.UUID.randomUUID() + "@example.org",
                "encoded", "테스트", false)).getId();
        when(client.rank(any())).thenAnswer(call -> reply(call.getArgument(0)));
    }

    @Test
    void requeuesInterruptedWorkWithoutChangingFailedOrFinishedComparisons() {
        var initial = card("재시작등록", 1);
        var refresh = card("재시작재비교", 1);
        var failed = card("다시시도대기", 1);
        var done = card("이미완료", 1);
        assertThat(status(initial)).isEqualTo(MatchingStatus.UNKNOWN);
        initial.markInitialMatch(State.RUNNING);
        refresh.markRefreshMatch(State.RUNNING);
        failed.markInitialMatch(State.FAILED);
        done.markInitialMatch(State.COMPLETED);
        cards.saveAllAndFlush(List.of(initial, refresh, failed, done));
        store.requeueInterrupted();
        assertThat(status(initial)).isEqualTo(MatchingStatus.QUEUED);
        assertThat(status(refresh)).isEqualTo(MatchingStatus.QUEUED);
        assertThat(status(failed)).isEqualTo(MatchingStatus.FAILED);
        assertThat(status(done)).isEqualTo(MatchingStatus.NO_CANDIDATES);
    }

    private MatchingStatus status(SearchCard card) {
        var latest = cards.findById(card.getId()).orElseThrow();
        return latest.matchingStatus(count(card) > 0, LocalDateTime.now());
    }

    @Test
    void keepsFailedRefreshAndCompletesOnNextScan() throws IOException {
        var active = card("오류복구기타물품", 1);
        doThrow(new IllegalArgumentException("bad response")).when(client).rank(any());
        importer.importFile(snapshot(row("RETRYREFRESH", active.getItemName())));
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(status(active)).isEqualTo(MatchingStatus.FAILED));
        doAnswer(call -> reply(call.getArgument(0))).when(client).rank(any());
        rematching.schedule();
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(status(active)).isEqualTo(MatchingStatus.COMPLETED);
            assertThat(count(active)).isOne();
        });
    }

    @Test
    void resumesAfterTheLastRankingCommitWithoutReimportOrAnotherAiCall() {
        var active = card("복구검증휴대용조명", 1);
        // Simulate a lost after-commit wake-up by preparing the committed DB state directly.
        var since = LocalDateTime.now().minusMinutes(1);
        seed(active, "RECOVEREDNOTICE");
        var task = tasks.saveAndFlush(new MatchingTask(since));
        var batch = store.prepareUpdates(active.getId(), 0, since);
        store.applyUpdates(batch, scored(batch.request(), "0.91"));
        assertThat(visible(active).getFirst().isMatchNoticePending()).isTrue();
        assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isZero();
        tx.executeWithoutResult(status -> {
            store.finishUpdates(active.getId());
            status.setRollbackOnly();
        });
        assertThat(visible(active).getFirst().isMatchNoticePending()).isTrue();
        assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isZero();
        rematching.schedule();
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(tasks.existsById(task.getId())).isFalse();
            assertThat(visible(active).getFirst().isMatchNoticePending()).isFalse();
            assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isOne();
        });
        store.finishUpdates(active.getId());
        assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isOne();
        verifyNoInteractions(client);
    }

    @Test
    void recoversACommittedInitialRequestOnlyOnceAndDiscardsInactiveTasks() {
        var active = card("복구검증알람시계", 1);
        var closed = card(active.getItemName(), 1);
        closed.close(SearchCardStatus.CLOSED, SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        cards.saveAndFlush(closed);
        var expired = card(active.getItemName(), 32);
        tx.executeWithoutResult(status -> {
            matching.request(active);
            assertThat(tasks.pendingCards(0, PageRequest.ofSize(64))).hasSize(1);
            status.setRollbackOnly();
        });
        assertThat(tasks.pendingCards(0, PageRequest.ofSize(64))).isEmpty();
        seed(active, "RECOVEREDCARD");
        doAnswer(call -> scored(call.getArgument(0), "0.92")).when(client).rank(any());
        tasks.saveAllAndFlush(List.of(new MatchingTask(active), new MatchingTask(closed),
                new MatchingTask(expired), new MatchingTask(active)));
        matching.recover();
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(tasks.pendingCards(0, PageRequest.ofSize(64))).isEmpty();
            assertThat(count(active)).isOne();
            assertThat(count(closed)).isZero();
            assertThat(count(expired)).isZero();
            assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isOne();
        });
        verify(client).rank(any());
    }

    private PoliceItem seed(SearchCard card, String number) {
        var details = new PoliceItemDetails(card.getItemName(), "기타", "검정", null, null, null, null, null, null);
        return items.saveAndFlush(PoliceItem.create(PoliceItemSource.POLICE, number, 1, details, LocalDateTime.now()));
    }

    @Test
    @Transactional
    void excludesEndedItemsBeforeTheInitialAndIncrementalRankingLimits() {
        var active = card("보관종료검증이어폰", 1);
        var since = LocalDateTime.now().minusMinutes(1);
        var details = new PoliceItemDetails(active.getItemName(), "기타", "검정", null, null, null, null, null, null);
        var ended = IntStream.range(0, PoliceShortlist.LIMIT).mapToObj(i -> {
            var item = PoliceItem.create(PoliceItemSource.POLICE, "ENDED" + i, 1, details, LocalDateTime.now());
            item.endCustody();
            return item;
        }).toList();
        items.saveAllAndFlush(ended);
        var available = seed(active, "AVAILABLE");
        var key = new CardMatching.Requested(active.getId(), active.getAnalysisId());
        assertThat(store.prepare(key).versions()).containsOnlyKeys(available.getId());
        assertThat(store.prepareUpdates(active.getId(), 0, since).versions()).containsOnlyKeys(available.getId());
    }

    @Test
    @Transactional
    void discardsLateRankingForEndedItemAndKeepsOtherResultsInTheBatch() {
        var active = card("보관변경검증수첩", 1);
        var since = LocalDateTime.now().minusMinutes(1);
        var returned = seed(active, "RETURNED");
        var available = seed(active, "REMAINING");
        var key = new CardMatching.Requested(active.getId(), active.getAnalysisId());
        var batch = store.prepare(key);
        assertThat(batch.versions()).containsOnlyKeys(returned.getId(), available.getId());
        returned.endCustody();
        items.saveAndFlush(returned);

        store.apply(batch, scored(batch.request(), "0.94"));
        assertThat(candidates.findBySearchCardIdAndPoliceItemId(active.getId(), returned.getId())).isEmpty();
        assertThat(visible(active)).singleElement()
                .satisfies(c -> assertThat(c.getPoliceItem().getId()).isEqualTo(available.getId()));
        assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isOne();
        assertThat(store.prepare(key)).isNull();
        assertThat(store.prepareUpdates(active.getId(), 0, since)).isNull();
    }

    @Test
    void sendsOneDigestForTheFinalFiveEvenIfTheLastBatchIsFull() throws IOException {
        var active = card("알림용만년필", 1);
        var user = users.findById(userId).orElseThrow();
        user.updateProfile(null, true);
        users.saveAndFlush(user);
        var rows = IntStream.rangeClosed(1, 60).mapToObj(i -> colored("AL" + i, active.getItemName(), "검정"))
                .collect(Collectors.joining(","));
        doAnswer(call -> {
            RankingClient.Request request = call.getArgument(0);
            assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isZero();
            return scored(request, count(active) == 0 ? "0.60" : "0.72");
        }).when(client).rank(any());
        importer.importFile(snapshot(rows));
        await().atMost(8, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isEqualTo(5);
            verify(mail).send(any(SimpleMailMessage.class));
        });
        var top = visible(active).stream().limit(5).toList();
        assertThat(top).allSatisfy(c -> assertThat(c.getTotalScore()).isEqualByComparingTo("72"));
        var notices = notifications.findByUserId(userId, PageRequest.of(0, 10));
        assertThat(notices.getContent()).extracting(Notification::getReferenceId)
                .containsExactlyInAnyOrderElementsOf(top.stream().map(Candidate::getId).toList());
        var sent = org.mockito.ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mail).send(sent.capture());
        assertThat(sent.getValue().getTo()).containsExactly(user.getEmail());
        for (var c : top) {
            assertThat(sent.getValue().getText()).contains("https://refind.example.org/candidates/" + c.getId());
        }
        verify(client, times(2)).rank(any());
    }

    @Test
    void recoversAnEarlierHighRankingBatchAfterTheNextBatchFailsTwice() throws IOException {
        var active = card("재시도열쇠고리", 1);
        var file = snapshot(IntStream.rangeClosed(1, 31)
                .mapToObj(i -> colored("LATE" + i, active.getItemName(), "검정"))
                .collect(Collectors.joining(",")));
        doAnswer(call -> scored(call.getArgument(0), "0.92"))
                .doThrow(new ResourceAccessException("timeout"))
                .doThrow(new ResourceAccessException("timeout"))
                .doAnswer(call -> scored(call.getArgument(0), "0.64"))
                .when(client).rank(any());
        importer.importFile(file);
        verify(client, timeout(5000).times(3)).rank(any());
        assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isZero();
        assertThat(importer.importFile(file).unchanged()).isEqualTo(31);
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(count(active)).isEqualTo(31);
            assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isEqualTo(5);
        });
        verify(client, times(4)).rank(any());
    }

    @Test
    void blocksWeakOrConflictingEvidenceAndNeverRealertsAfterFeedbackIsCleared() throws IOException {
        var active = card("알림검증우산", 1);
        var name = active.getItemName();
        doAnswer(call -> scored(call.getArgument(0), "0.98")).when(client).rank(any());
        var old = colored("OLD1", name, "검정").replace("}", ",\"found_date\":\"2000-01-01\"}");
        importer.importFile(snapshot(colored("LOW1", name, "미상") + "," + old));
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> assertThat(count(active)).isEqualTo(2));
        var weak = visible(active).stream().filter(c -> c.getPoliceItem().getFoundDate() == null)
                .findFirst().orElseThrow();
        interaction.feedback(userId, weak.getId(), CandidateFeedback.NOT_MINE);
        interaction.clearFeedback(userId, weak.getId());
        importer.importFile(snapshot(colored("LOW1", name, "검정") + "," + colored("GOOD1", name, "검정")));
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(count(active)).isEqualTo(3);
            assertThat(notifications.countByUserIdAndReadAtIsNull(userId)).isOne();
        });
        var good = visible(active).stream().filter(c -> c.getPoliceItem().getManagementNo().equals("GOOD1"))
                .findFirst().orElseThrow();
        assertThat(notifications.findByUserId(userId, PageRequest.of(0, 10)).getContent())
                .extracting(Notification::getReferenceId).containsExactly(good.getId());
        verifyNoInteractions(mail);
    }

    private String colored(String number, String title, String color) {
        return row(number, title).replace("}", ",\"color\":\"" + color + "\"}");
    }

    private RankingClient.Response scored(RankingClient.Request request, String decimal) {
        var score = new BigDecimal(decimal);
        var scores = new RankingClient.Scores(null, score, null, score, null, null);
        var rows = request.candidates().stream().map(item -> new RankingClient.Ranked(item.itemId(), score, scores))
                .toList();
        return new RankingClient.Response(request.search().searchId(), "test", rows);
    }

    @Test
    void importsInBatchesSkipsInactiveCardsAndKeepsFeedbackAcrossCorrections() throws IOException {
        var active = card("테스트만년필", 1);
        var closed = card("테스트만년필", 1);
        closed.close(SearchCardStatus.CLOSED, SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        cards.saveAndFlush(closed);
        var found = card("테스트만년필", 1);
        found.close(SearchCardStatus.FOUND, SearchCardCloseReason.FOUND_OTHER_WAY, LocalDateTime.now());
        cards.saveAndFlush(found);
        card("테스트만년필", 32);
        card("테스트노트", 1);
        String rows = IntStream.rangeClosed(1, 31).mapToObj(i -> row("P" + i, "테스트만년필"))
                .collect(Collectors.joining(","));
        Path file = snapshot(rows + "," + row("U", "무관한 우산"));
        importer.importFile(file);
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> assertThat(count(active)).isEqualTo(31));
        verify(client, times(2)).rank(argThat(r -> r.candidates().size() <= 30 &&
                r.candidates().stream().allMatch(x -> x.title().equals("테스트만년필"))));
        var first = visible(active).getFirst();
        interaction.feedback(userId, first.getId(), CandidateFeedback.NOT_MINE);
        String number = items.findById(first.getPoliceItem().getId()).orElseThrow().getManagementNo();
        importer.importFile(file);
        importer.importFile(snapshot(row(number, "테스트만년필 수정") + "," + row("P32", "테스트만년필")));
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(count(active)).isEqualTo(31);
            var changed = candidates.findById(first.getId()).orElseThrow();
            assertThat(changed.getAssessedPoliceItemVersion()).isOne();
            assertThat(changed.isExcluded()).isTrue();
            assertThat(changed.isNotificationSuppressed()).isTrue();
        });
        verify(client, times(3)).rank(any());
        verify(client).rank(argThat(r -> r.candidates().size() == 2));
    }

    @Test
    void includesCardsCreatedWhileTheFirstPartOfALargeImportWasUncommitted() throws IOException {
        var file = snapshot(row("DURING", "동시등록수첩"));
        // The card's first ranking job could not see this uncommitted item.
        var active = tx.execute(status -> {
            importer.importFile(file);
            return card("동시등록수첩", 0);
        });
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(count(active)).isOne());
        // The initial job may still be queued behind the import. It should not rescore this pair.
        assertThat(store.prepare(new CardMatching.Requested(active.getId(), active.getAnalysisId()))).isNull();
        verify(client).rank(any());
    }

    @Test
    void rollsBackWithoutRankingAndRecoversAfterTemporaryFailure() throws IOException {
        var active = card("복구용헤드셋", 1);
        var file = snapshot(row("R", "복구용헤드셋"));
        tx.executeWithoutResult(status -> {
            importer.importFile(file);
            status.setRollbackOnly();
        });
        verifyNoInteractions(client);
        doThrow(new ResourceAccessException("timeout"))
                .doAnswer(call -> reply(call.getArgument(0))).when(client).rank(any());
        assertThat(importer.importFile(file).inserted()).isOne();
        await().atMost(8, TimeUnit.SECONDS).untilAsserted(() -> assertThat(count(active)).isOne());
        verify(client, times(2)).rank(any());
    }

    private SearchCard card(String title, int ageDays) {
        var input = new AiAnalysisClientResDTO("ETC", title, List.of(), null, List.of(), null,
                List.of("검정"), "test");
        var id = analyses.saveAndFlush(SearchCardAnalysis.create(userId, input)).getId();
        return cards.saveAndFlush(SearchCard.create(userId, id, "ETC", title, List.of("검정"), null,
                null, "작은 흠집", LocalDate.now().minusDays(ageDays), null, null, LocalDateTime.now().minusDays(ageDays)));
    }

    private String row(String number, String title) {
        return """
                {"source":"POLICE","atc_id":"%s","found_sequence":"1","item_name":"%s","category":"기타"}
                """.formatted(number, title);
    }

    private Path snapshot(String rows) throws IOException {
        return Files.writeString(folder.resolve("police_items.json"), "[" + rows + "]");
    }

    private List<Candidate> visible(SearchCard card) {
        return candidates.findVisiblePage(card.getId(), null, false, PageRequest.of(0, 50))
                .getContent();
    }

    private int count(SearchCard card) {
        return visible(card).size();
    }

    private RankingClient.Response reply(RankingClient.Request request) {
        var score = new BigDecimal("0.84");
        var scores = new RankingClient.Scores(null, score, null, null, null, null);
        var rows = request.candidates().stream().map(item -> new RankingClient.Ranked(item.itemId(), score, scores))
                .toList();
        return new RankingClient.Response(request.search().searchId(), "test", rows);
    }
}
