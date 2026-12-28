package com.dasifind.backend.domain.searchcard.service;

import com.dasifind.backend.domain.notification.entity.Notification;
import com.dasifind.backend.domain.notification.model.NotificationType;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class SearchCardExpirationService {

    private static final Logger log = LoggerFactory.getLogger(SearchCardExpirationService.class);

    private final SearchCardRepository repository;

    private final NotificationRepository notifications;
    private final UserRepository users;
    private final TransactionOperations transactions;
    private final Clock clock;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("M월 d일");

    @Scheduled(
            fixedDelayString = "${app.search-card.expiration-interval:1m}",
            initialDelayString = "${app.search-card.expiration-initial-delay:10s}"
    )
    public void expireDueCards() {
        var now = LocalDateTime.now(clock);
        var until = now.toLocalDate().plusDays(4).atStartOfDay();
        long cursor = 0;
        while (true) {
            var ids = repository.findExpirationTargets(cursor, now, until, PageRequest.ofSize(100));
            if (ids.isEmpty()) return;
            transactions.executeWithoutResult(status -> process(ids, now, until));
            cursor = ids.getLast();
        }
    }

    private void process(List<Long> ids, LocalDateTime now, LocalDateTime until) {
        // Recheck status and notification history only after acquiring the same locks as close/edit.
        var cards = repository.lockActiveCards(ids);
        if (cards.isEmpty()) return;
        var warned = notifications.findNotifiedCardIds(ids, NotificationType.SEARCH_EXPIRING);
        var ended = notifications.findNotifiedCardIds(ids, NotificationType.SEARCH_EXPIRED);
        var expired = new ArrayList<Long>();
        for (var card : cards) {
            var deadline = card.getSearchExpiresAt();
            if (!deadline.isBefore(until)) continue;
            boolean due = deadline.isBefore(now);
            if (due) expired.add(card.getId());
            if ((due ? ended : warned).contains(card.getId())) continue;
            var type = due ? NotificationType.SEARCH_EXPIRED : NotificationType.SEARCH_EXPIRING;
            String title = due ? "수색 기간이 끝났어요" : "수색 기간이 곧 끝나요";
            String message = "‘%s’ 자동 수색이 %s에 %s".formatted(card.getItemName(),
                    deadline.format(DATE), due ? "끝났어요." : "끝날 예정이에요.");
            notifications.save(Notification.forSearchCard(users.getReferenceById(card.getUserId()),
                    card, type, title, message, now));
        }
        if (!expired.isEmpty()) {
            int count = repository.expireDueCards(now, expired);
            if (count != expired.size()) throw new IllegalStateException("Card expiration count changed");
            log.info("Expired {} search cards", count);
        }
    }
}
