package com.dasifind.backend.domain.searchcard.service;

import com.dasifind.backend.domain.notification.entity.Notification;
import com.dasifind.backend.domain.notification.model.NotificationReferenceType;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.model.SearchCardCloseReason;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.dasifind.backend.domain.notification.model.NotificationType.SEARCH_EXPIRED;
import static com.dasifind.backend.domain.notification.model.NotificationType.SEARCH_EXPIRING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "app.search-card.expiration-initial-delay=1h",
        "spring.datasource.url=jdbc:h2:mem:card_expiration;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE"
})
@ActiveProfiles("test")
@Transactional
class SearchCardExpirationIntegrationTest {
    private static final LocalDateTime CREATED = LocalDateTime.of(2030, 12, 16, 12, 0);
    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    @Autowired SearchCardExpirationService service;
    @Autowired SearchCardRepository cards;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired UserRepository users;
    @Autowired NotificationRepository notices;
    @Autowired TransactionTemplate tx;
    @MockitoBean Clock clock;
    private User owner;

    @BeforeEach
    void setup() {
        owner = users.save(User.create("expiration@example.org", "encoded", "테스트", false));
        when(clock.getZone()).thenReturn(ZONE);
    }

    @Test
    void warnsOnceOnTheThirdCalendarDayAndExpiresOnlyAfterTheDeadline() {
        var active = card();
        var end = active.getSearchExpiresAt();
        var warning = end.toLocalDate().minusDays(3).atStartOfDay();
        run(warning.minusSeconds(1));
        assertThat(notices.count()).isZero();
        run(warning);
        var notice = notices.findAll().getFirst();
        assertThat(notice.getType()).isEqualTo(SEARCH_EXPIRING);
        assertThat(notice.getCreatedAt()).isEqualTo(warning);
        assertThat(notice.getUser().getId()).isEqualTo(owner.getId());
        assertThat(notice.getReferenceType()).isEqualTo(NotificationReferenceType.SEARCH_CARD);
        assertThat(notice.getReferenceId()).isEqualTo(active.getId());
        assertThat(notice.getMessage()).contains(active.getItemName(), "1월 15일");
        notices.markRead(owner.getId(), notice.getId(), warning.plusMinutes(1));
        run(end);
        assertThat(notices.count()).isOne();
        assertThat(cards.findById(active.getId()).orElseThrow().getStatus()).isEqualTo(SearchCardStatus.ACTIVE);

        run(end.plusSeconds(1));
        run(end.plusDays(1));
        var expired = cards.findById(active.getId()).orElseThrow();
        assertThat(expired.getStatus()).isEqualTo(SearchCardStatus.EXPIRED);
        assertThat(expired.getClosedAt()).isEqualTo(end);
        assertThat(expired.getUpdatedAt()).isEqualTo(end.plusSeconds(1));
        assertThat(notices.findAll()).extracting(Notification::getType)
                .containsExactlyInAnyOrder(SEARCH_EXPIRING, SEARCH_EXPIRED);
        assertThat(notices.countByUserIdAndReadAtIsNull(owner.getId())).isOne();
    }

    @Test
    void catchesUpWithoutSendingLateWarningsOrNotifyingManuallyClosedCards() {
        var overdue = card();
        var stillOpen = card(CREATED.plusDays(2));
        var closed = card();
        closed.close(SearchCardStatus.CLOSED, SearchCardCloseReason.SEARCH_STOPPED, CREATED.plusDays(2));
        var found = card();
        found.close(SearchCardStatus.FOUND, SearchCardCloseReason.FOUND_OTHER_WAY, CREATED.plusDays(3));
        cards.flush();
        run(overdue.getSearchExpiresAt().plusDays(1));
        assertThat(notices.findAll()).hasSize(2).allSatisfy(notice -> {
            if (notice.getReferenceId().equals(overdue.getId())) {
                assertThat(notice.getType()).isEqualTo(SEARCH_EXPIRED);
            } else {
                assertThat(notice.getReferenceId()).isEqualTo(stillOpen.getId());
                assertThat(notice.getType()).isEqualTo(SEARCH_EXPIRING);
                assertThat(notice.getMessage()).doesNotContain("3일 후");
            }
        });
    }

    @Test
    void processesEveryBatchEvenWhenManyCardsExpireTogether() {
        for (int i = 0; i < 103; i++) card();
        run(CREATED.plusDays(31));
        assertThat(notices.count()).isEqualTo(103);
        assertThat(cards.findAll()).extracting(SearchCard::getStatus).containsOnly(SearchCardStatus.EXPIRED);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void rollbackAndOverlappingWorkersDoNotLoseOrDuplicateNotifications() throws Exception {
        try {
            var active = card();
            var end = active.getSearchExpiresAt();
            simultaneously(end.minusDays(1));
            assertThat(notices.count()).isOne();
            tx.executeWithoutResult(status -> {
                run(end.plusSeconds(1));
                assertThat(notices.count()).isEqualTo(2);
                status.setRollbackOnly();
            });
            assertThat(notices.count()).isOne();
            assertThat(cards.findById(active.getId()).orElseThrow().getStatus()).isEqualTo(SearchCardStatus.ACTIVE);
            simultaneously(end.plusSeconds(2));
            assertThat(notices.findAll()).extracting(Notification::getType)
                    .containsExactlyInAnyOrder(SEARCH_EXPIRING, SEARCH_EXPIRED);
        } finally {
            notices.deleteAll();
            cards.deleteAll();
            analyses.deleteAll();
            users.delete(owner);
        }
    }

    private void simultaneously(LocalDateTime now) throws Exception {
        when(clock.instant()).thenReturn(now.atZone(ZONE).toInstant());
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var runs = List.of(1, 2).stream().map(i -> pool.submit(() -> {
                start.await();
                service.expireDueCards();
                return null;
            })).toList();
            start.countDown();
            for (var result : runs) result.get(10, TimeUnit.SECONDS);
        }
    }

    private void run(LocalDateTime now) {
        when(clock.instant()).thenReturn(now.atZone(ZONE).toInstant());
        service.expireDueCards();
    }

    private SearchCard card() {
        return card(CREATED);
    }

    private SearchCard card(LocalDateTime created) {
        var analysis = analyses.save(SearchCardAnalysis.create(owner.getId(), new AiAnalysisClientResDTO(
                "WALLET", "카드지갑", List.of("BLACK"), null, List.of(), null, List.of(), "preprocess-v1")));
        return cards.save(SearchCard.create(owner.getId(), analysis.getId(), "WALLET", "검정 카드지갑",
                List.of("BLACK"), null, null, "은색 로고", created.toLocalDate(), null, null, created));
    }
}
