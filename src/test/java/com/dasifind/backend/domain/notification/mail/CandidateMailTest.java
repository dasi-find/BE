package com.dasifind.backend.domain.notification.mail;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.entity.CandidateScores;
import com.dasifind.backend.domain.candidate.model.CandidateFeedback;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.notification.entity.Notification;
import com.dasifind.backend.domain.notification.mail.CandidateMailRequested.Entry;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.model.PoliceItemDetails;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.model.SearchCardCloseReason;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import com.dasifind.backend.domain.searchcard.model.SearchCardCloseReason;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:candidate_mail;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
        "spring.mail.host=smtp.invalid", "spring.mail.username=mock", "spring.mail.password=mock",
        "app.mail.from=refind@example.org", "app.cors.allowed-origins=http://localhost:5173,https://app.example.org"
})
class CandidateMailTest {
    @MockitoBean JavaMailSender smtp;
    @Autowired ApplicationEventPublisher events;
    @Autowired CandidateMailer mailer;
    @Autowired TransactionTemplate tx;
    @Autowired UserRepository users;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired SearchCardRepository cards;
    @Autowired PoliceItemRepository items;
    @Autowired CandidateRepository candidates;
    @Autowired NotificationRepository notifications;
    User owner;
    SearchCard card;
    LocalDateTime now;

    @BeforeEach
    void setup() {
        now = LocalDateTime.now();
        owner = users.saveAndFlush(User.create(UUID.randomUUID() + "@example.org", "encoded", "테스터", true));
        var analysis = analyses.saveAndFlush(SearchCardAnalysis.create(owner.getId(),
                new AiAnalysisClientResDTO("WALLET", "CARD_WALLET", List.of("BLACK"), null, List.of(),
                        null, List.of("로고"), "test")));
        card = cards.saveAndFlush(SearchCard.create(owner.getId(), analysis.getId(), "WALLET", "지갑",
                List.of("BLACK"), null, null, "로고", now.toLocalDate(), null, null, now));
    }

    @Test
    void 커밋_후_현재_상위_다섯_개중_허용된_알림만_한_통에_담는다() {
        var first = candidate(99);
        var second = candidate(98);
        var suppressed = candidate(97);
        var stale = candidate(96);
        var fifth = candidate(95);
        var sixth = candidate(94);
        var excluded = candidate(100);
        tx.executeWithoutResult(status -> {
            var rejected = candidates.findById(suppressed.candidateId()).orElseThrow();
            rejected.updateFeedback(CandidateFeedback.NOT_MINE);
            rejected.clearFeedback();
            candidates.findById(excluded.candidateId()).orElseThrow().updateFeedback(CandidateFeedback.NOT_MINE);
        });

        var inTransaction = new AtomicBoolean(true);
        doAnswer(call -> {
            inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(smtp).send(any(SimpleMailMessage.class));
        tx.executeWithoutResult(status -> {
            events.publishEvent(request(fifth));
            status.setRollbackOnly();
        });
        tx.executeWithoutResult(status -> {
            events.publishEvent(request(sixth, excluded, suppressed, second, first, first,
                    new Entry(stale.notificationId(), stale.candidateId(), stale.policeItemVersion() + 1)));
            verifyNoInteractions(smtp);
        });
        var sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(smtp, timeout(4000)).send(sent.capture());
        assertThat(inTransaction).isFalse();
        var mail = sent.getValue();
        assertThat(mail.getTo()).containsExactly(owner.getEmail());
        assertThat(mail.getFrom()).isEqualTo("refind@example.org");
        assertThat(mail.getSubject()).contains("Refind", "후보");
        assertThat(mail.getText()).containsSubsequence("99점", "https://app.example.org/candidates/" + first.candidateId(),
                        "98점", "https://app.example.org/candidates/" + second.candidateId())
                .containsOnlyOnce("99점").contains("참고", "경찰관서")
                .doesNotContain("100점", "97점", "96점", "95점", "94점", "localhost");
    }

    @Test
    void 연결_거부만_한번_재시도하고_응답_시간초과는_중복_발송하지_않는다() {
        var first = request(candidate(90));
        var second = request(candidate(91));
        doThrow(new MailSendException("refused", new ConnectException()))
                .doNothing()
                .doThrow(new MailSendException("unknown", new SocketTimeoutException()))
                .when(smtp).send(any(SimpleMailMessage.class));
        mailer.deliver(first, true);
        verify(smtp, times(2)).send(any(SimpleMailMessage.class));
        mailer.deliver(second, true);
        verify(smtp, times(3)).send(any(SimpleMailMessage.class));
    }

    @Test
    void 재시도_직전_수신_거부와_수색_종료를_확인한다() {
        var request = request(candidate(91));
        doAnswer(call -> {
            tx.executeWithoutResult(status -> users.findById(owner.getId()).orElseThrow().updateProfile(null, false));
            throw new MailSendException("refused", new ConnectException());
        }).when(smtp).send(any(SimpleMailMessage.class));
        mailer.deliver(request, true);
        tx.executeWithoutResult(status -> {
            users.findById(owner.getId()).orElseThrow().updateProfile(null, true);
            cards.findById(card.getId()).orElseThrow().close(SearchCardStatus.CLOSED,
                    SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        });
        mailer.deliver(request, true);
        verify(smtp).send(any(SimpleMailMessage.class));
    }

    @Test
    void 링크는_설정된_웹_주소의_출처만_허용한다() {
        assertThat(CandidateMailer.frontend(List.of("http://example.org", "https://app.example.org/*",
                "https://user@example.org", "https://app.example.org?target=other", "*"))).isNull();
        assertThat(CandidateMailer.frontend(List.of("http://localhost:5173/"))).isEqualTo("http://localhost:5173");
    }

    private CandidateMailRequested request(Entry... entries) {
        return new CandidateMailRequested(card.getId(), card.getAnalysisId(), List.of(entries));
    }

    private Entry candidate(int score) {
        var item = items.saveAndFlush(PoliceItem.create(PoliceItemSource.POLICE, UUID.randomUUID().toString(), 1,
                new PoliceItemDetails("지갑", null, null, null, null, null, null, null, null), now));
        var candidate = candidates.saveAndFlush(Candidate.create(card, item,
                CandidateScores.of(null, BigDecimal.ONE, null, null, null, null), BigDecimal.valueOf(score), BigDecimal.ONE,
                "m", "p", "s", List.of(), now));
        var notification = notifications.saveAndFlush(Notification.forCandidate(owner, candidate, "후보", score + "점", now));
        return new Entry(notification.getId(), candidate.getId(), item.getVersion());
    }
}
