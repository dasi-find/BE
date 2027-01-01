package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.model.CandidateFeedback;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.candidate.service.CandidateInteractionService;
import com.dasifind.backend.domain.candidate.service.CandidateQueryService;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.model.PoliceItemDetails;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.dto.request.SearchCardCreateReqDTO;
import com.dasifind.backend.domain.searchcard.dto.request.SearchCardLostLocationReqDTO;
import com.dasifind.backend.domain.searchcard.dto.request.SearchCardUpdateReqDTO;
import com.dasifind.backend.domain.searchcard.model.SearchCardCloseReason;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.searchcard.service.SearchCardCreateService;
import com.dasifind.backend.domain.searchcard.service.SearchCardUpdateService;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.dasifind.backend.domain.searchcard.model.MatchingStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "app.ai.analysis.base-url=http://127.0.0.1:18091",
        "spring.datasource.url=jdbc:h2:mem:card_matching;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE"
})
@ActiveProfiles("test")
class CardMatchingIntegrationTest {
    private static final LocalDate DATE = LocalDate.of(2025, 7, 1);
    private static final SearchCardLostLocationReqDTO LOCATION = new SearchCardLostLocationReqDTO(
            "판교역", "경기도 성남시", new BigDecimal("37.3947"), new BigDecimal("127.1112"), null);
    @Autowired SearchCardCreateService create;
    @Autowired SearchCardUpdateService update;
    @Autowired UserRepository users;
    @Autowired SearchCardRepository cards;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired PoliceItemRepository items;
    @Autowired CandidateRepository candidates;
    @Autowired CandidateQueryService query;
    @Autowired CandidateInteractionService feedback;
    @Autowired NotificationRepository notifications;
    @Autowired MatchingStore store;
    @Autowired CardMatching matching;
    @Autowired MatchingTaskRepository tasks;
    @MockitoBean RankingClient client;
    private Long owner;

    @BeforeEach
    void setUp() {
        owner = users.saveAndFlush(User.create(java.util.UUID.randomUUID() + "@example.org",
                "encoded", "테스트", false)).getId();
    }

    @Test
    void tracksFailureAndRecoverySeparatelyFromEmptyResultsAndUserFilters() throws InterruptedException {
        seed("PROGRESS", "검증용텀블러", "기타");
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(client.rank(any())).thenAnswer(call -> {
            running.countDown();
            release.await(8, TimeUnit.SECONDS);
            throw new IllegalArgumentException("invalid reply");
        });
        var key = register("ETC", "검증용텀블러");
        long id = key.cardId();
        try {
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(query.list(owner, id, null, false, 0, 5).matchingStatus()).isEqualTo(RUNNING);
        } finally {
            release.countDown();
        }
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(query.list(owner, id, null, false, 0, 5).matchingStatus()).isEqualTo(FAILED));
        assertThat(tasks.count()).isPositive();
        doAnswer(call -> reply(call.getArgument(0))).when(client).rank(any());
        matching.recover();
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(query.list(owner, id, null, false, 0, 5).matchingStatus()).isEqualTo(COMPLETED));
        var filtered = query.list(owner, id, BigDecimal.valueOf(99), false, 0, 5);
        assertThat(filtered.content()).isEmpty();
        assertThat(filtered.matchingStatus()).isEqualTo(COMPLETED);
        var top = query.list(owner, id, null, false, 0, 5).content().getFirst();
        feedback.feedback(owner, top.candidateId(), CandidateFeedback.NOT_MINE);
        assertThat(query.list(owner, id, null, true, 0, 5).matchingStatus()).isEqualTo(NO_CANDIDATES);
        feedback.clearFeedback(owner, top.candidateId());
        assertThat(query.list(owner, id, null, false, 0, 5).matchingStatus()).isEqualTo(COMPLETED);
    }

    @Test
    void finishesWithNoCandidatesWhenNoRelatedItemsExist() {
        var key = register("ETC", "해당없음플루트");
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(query.list(owner, key.cardId(), null, false, 0, 5).matchingStatus()).isEqualTo(NO_CANDIDATES));
        verifyNoInteractions(client);
    }

    @Test
    void committedCardTriggersRankingAndRetriesOneTransientFailure() {
        var item = seed("RETRY", "테스트헤드셋", "전자기기");
        when(client.rank(any())).thenThrow(new ResourceAccessException("temporary")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return reply(call.getArgument(0));
        });
        var key = register("ETC", "테스트헤드셋");
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(candidates.findBySearchCardIdAndPoliceItemId(key.cardId(), item.getId())).isPresent());
        var notice = notifications.findByUserId(owner, Pageable.unpaged())
                .getContent().getFirst();
        assertThat(notice.getReferenceId()).isEqualTo(
                candidates.findBySearchCardIdAndPoliceItemId(key.cardId(), item.getId()).orElseThrow().getId());
        assertThat(notice.getMessage()).contains("테스트헤드셋", "적합도", "근거 충족도", "50%", "타지역 보관소",
                "대표 색상이 일치해요.", "물품명이 같아요.").doesNotContain("확률");
        assertThat(notifications.countByUserIdAndReadAtIsNull(owner)).isOne();
        verify(client, times(2)).rank(any());
        var changed = update.update(owner, key.cardId(), edit(analysis(), "테스트헤드셋"));
        assertThat(changed.rematchScheduled()).isTrue();
        assertThat(changed.matchingStatus()).isEqualTo(QUEUED);
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(query.list(owner, key.cardId(), null, false, 0, 5).totalElements()).isOne());
        verify(client, times(3)).rank(any());
        assertThat(notifications.countByUserIdAndReadAtIsNull(owner)).isOne();
    }

    @Test
    @Transactional
    void usesConfirmedValuesCrossesCategoriesAndPreservesFeedbackWhenReassessed() {
        for (int i = 0; i < 6; i++) seed("W" + i, "카드 지갑", i == 0 ? "기타" : "지갑 > 남성용 지갑");
        seed("OTHER", "남색 우산", "우산");
        var key = register("WALLET", "남색 카드지갑");
        var batch = store.prepare(key);
        assertThat(batch.request().candidates()).hasSize(6);
        assertThat(batch.request().search().title()).isEqualTo("남색 카드지갑");
        assertThat(batch.request().search().attributes()).containsEntry("material", "인조가죽");
        assertThat(batch.request().search().category()).isEqualTo("지갑");
        store.apply(batch, reply(batch.request()));
        var firstPage = query.list(owner, key.cardId(), null, false, 0, 5);
        assertThat(firstPage.totalElements()).isEqualTo(6);
        assertThat(firstPage.content()).hasSize(5);
        assertThat(notifications.countByUserIdAndReadAtIsNull(owner)).isEqualTo(4);
        var top = firstPage.content().getFirst();
        assertThat(top.totalScore()).isEqualByComparingTo("82.1234");
        assertThat(top.evidenceCoverage()).isEqualByComparingTo("0.5");
        assertThat(top.reasons()).contains("대표 색상이 일치해요.");
        feedback.view(owner, top.candidateId());
        feedback.feedback(owner, top.candidateId(), CandidateFeedback.NOT_MINE);

        Long next = analysis();
        update.update(owner, key.cardId(), edit(next, "남색 카드지갑"));
        store.apply(batch, reply(batch.request()));
        assertThat(query.list(owner, key.cardId(), null, false, 0, 5).content()).isEmpty();
        store.failInitial(key);
        assertThat(query.list(owner, key.cardId(), null, false, 0, 5).matchingStatus()).isEqualTo(QUEUED);
        var updated = store.prepare(new CardMatching.Requested(key.cardId(), next));
        store.apply(updated, reply(updated.request()));
        assertThat(notifications.countByUserIdAndReadAtIsNull(owner)).isEqualTo(5);
        var shown = query.list(owner, key.cardId(), null, false, 0, 5);
        assertThat(shown.content()).hasSize(5).noneMatch(row -> row.candidateId().equals(top.candidateId()));
        assertThat(shown.content().getFirst().rank()).isOne();
        var saved = candidates.findById(top.candidateId()).orElseThrow();
        assertThat(saved.getViewedAt()).isNotNull();
        assertThat(saved.isNotificationSuppressed()).isTrue();
        assertThat(saved.getAssessedAnalysisId()).isEqualTo(next);
        feedback.clearFeedback(owner, top.candidateId());
        assertThat(query.list(owner, key.cardId(), null, false, 0, 5).totalElements()).isEqualTo(6);
        assertThat(saved.isNotificationSuppressed()).isTrue();
        verifyNoInteractions(client);
    }

    @Test
    @Transactional
    void rejectsStalePoliceDetailsAndClosedCards() {
        var item = seed("OLD", "카드지갑", "지갑");
        var key = register("WALLET", "반지갑");
        var batch = store.prepare(key);
        item.updateDetails(details("가죽지갑", "지갑"), LocalDateTime.now());
        items.flush();
        store.apply(batch, reply(batch.request()));
        assertThat(candidates.findBySearchCardIdAndPoliceItemId(key.cardId(), item.getId())).isEmpty();
        var fresh = store.prepare(key);
        var card = cards.findById(key.cardId()).orElseThrow();
        card.close(SearchCardStatus.CLOSED, SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        store.apply(fresh, reply(fresh.request()));
        assertThat(store.prepare(key)).isNull();
        assertThat(query.list(owner, key.cardId(), null, false, 0, 5).matchingStatus()).isEqualTo(INACTIVE);
        assertThat(notifications.countByUserIdAndReadAtIsNull(owner)).isZero();
        assertThat(candidates.findBySearchCardIdAndPoliceItemId(key.cardId(), item.getId())).isEmpty();
    }

    @Test
    @Transactional
    void rejectsPartialDuplicateForeignAndOutOfRangeResultsWithoutWriting() {
        seed("A", "지갑", "지갑");
        seed("B", "카드지갑", "지갑");
        var key = register("WALLET", "지갑");
        var batch = store.prepare(key);
        var good = reply(batch.request());
        var first = good.topCandidates().getFirst();
        var invalid = new RankingClient.Ranked(first.itemId(), new BigDecimal("1.001"), first.scores());
        var foreign = new RankingClient.Ranked("999999", first.finalScore(), first.scores());
        for (var rows : List.of(List.of(first), Collections.nCopies(2, first),
                List.of(foreign, first), List.of(invalid, good.topCandidates().getLast()))) {
            var bad = new RankingClient.Response(good.searchId(), "test", rows);
            assertThatThrownBy(() -> store.apply(batch, bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> store.apply(batch, new RankingClient.Response("other", "test", good.topCandidates())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(query.list(owner, key.cardId(), null, true, 0, 5).totalElements()).isZero();
    }

    @Test
    @Transactional
    void skipsUnrelatedItemsAndEscapesLikePatterns() {
        seed("NO", "남색 우산", "우산");
        assertThat(store.prepare(register("ETC", "남색 %%"))).isNull();
    }

    @Test
    void distinguishesMissingEvidenceFromGenuineZero() {
        var missing = new RankingClient.Scores(null, null, null, null, null, null);
        assertThat(Assessment.of(new RankingClient.Ranked("1", BigDecimal.ZERO, missing)).total()).isNull();
        var zero = new RankingClient.Scores(null, BigDecimal.ZERO, null, null, null, null);
        var score = Assessment.of(new RankingClient.Ranked("1", BigDecimal.ZERO, zero));
        assertThat(score.total()).isEqualByComparingTo("0");
        assertThat(score.coverage()).isEqualByComparingTo("0.166667");
    }

    private CardMatching.Requested register(String category, String name) {
        var id = analysis();
        var card = create.create(owner, new SearchCardCreateReqDTO(id, category, name, List.of("남색"),
                null, "인조가죽", "은색 로고", List.of(), DATE, null, null, LOCATION, false));
        assertThat(card.matchingStatus()).isEqualTo(QUEUED);
        return new CardMatching.Requested(card.searchCardId(), id);
    }

    private Long analysis() {
        var input = new AiAnalysisClientResDTO("ETC", "원본", List.of(), null, List.of(), null,
                List.of("원본 특징"), "test");
        return analyses.saveAndFlush(SearchCardAnalysis.create(owner, input)).getId();
    }

    private SearchCardUpdateReqDTO edit(Long analysis, String name) {
        return new SearchCardUpdateReqDTO(analysis, "WALLET", name, List.of("남색"), null,
                "인조가죽", "은색 로고 수정", DATE, null, null, LOCATION, null, false, null);
    }

    private PoliceItem seed(String id, String name, String category) {
        return items.saveAndFlush(PoliceItem.create(PoliceItemSource.POLICE, id, 1,
                details(name, category), LocalDateTime.now()));
    }

    private PoliceItemDetails details(String name, String category) {
        return new PoliceItemDetails(name, category, "네이비", null, DATE,
                null, "타지역 보관소", "https://example.org/photo", null);
    }

    private RankingClient.Response reply(RankingClient.Request request) {
        var scores = new RankingClient.Scores(null, new BigDecimal("0.84"), null, BigDecimal.ONE, BigDecimal.ONE, null);
        var rows = request.candidates().stream().map(found -> new RankingClient.Ranked(
                found.itemId(), new BigDecimal("0.821234"), scores)).toList();
        return new RankingClient.Response(request.search().searchId(), "test", rows);
    }
}
