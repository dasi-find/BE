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

import com.dasifind.backend.global.config.CorsProperties;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    @Autowired CandidateMailReader reader;
    @Autowired CandidateMailOutbox outbox;
    @Autowired CandidateMailTaskRepository tasks;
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
        var refused = new ConnectException();
        doThrow(new MailSendException("refused", refused, java.util.Map.of(new SimpleMailMessage(), refused)))
                .doNothing()
                .doThrow(new MailSendException("unknown", new SocketTimeoutException()))
                .when(smtp).send(any(SimpleMailMessage.class));
        sendPending(first);
        verify(smtp, times(2)).send(any(SimpleMailMessage.class));
        sendPending(second);
        verify(smtp, times(3)).send(any(SimpleMailMessage.class));
    }

    @Test
    void 재시도_직전_수신_거부와_수색_종료를_확인한다() {
        var request = request(candidate(91));
        doAnswer(call -> {
            tx.executeWithoutResult(status -> users.findById(owner.getId()).orElseThrow().updateProfile(null, false));
            throw new MailSendException("refused", new ConnectException());
        }).when(smtp).send(any(SimpleMailMessage.class));
        sendPending(request);
        tx.executeWithoutResult(status -> {
            users.findById(owner.getId()).orElseThrow().updateProfile(null, true);
            cards.findById(card.getId()).orElseThrow().close(SearchCardStatus.CLOSED,
                    SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        });
        sendPending(request(candidate(90)));
        verify(smtp).send(any(SimpleMailMessage.class));
    }

    @Test
    void 재시작_전_남긴_대기메일은_한번만_복구하고_롤백한_작업은_버린다() {
        var pending = request(candidate(92));
        var rolledBack = request(candidate(93));
        tx.executeWithoutResult(status -> {
            events.publishEvent(rolledBack);
            status.setRollbackOnly();
        });
        // No after-commit signal, as when a process stopped with only its database intact.
        Long id = tx.execute(status -> outbox.enqueue(pending));
        assertThat(tasks.findById(id).orElseThrow().getStatus()).isEqualTo(CandidateMailTask.Status.PENDING);
        mailer.drain();
        mailer.drain();
        var sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(smtp).send(sent.capture());
        assertThat(sent.getValue().getText()).contains("92점").doesNotContain("93점");
        assertThat(tasks.findById(id).orElseThrow().getStatus()).isEqualTo(CandidateMailTask.Status.SENT);
    }

    @Test
    void 대기중_보관이_끝난_후보는_메일에서_빼고_남은_후보가_없으면_건너뛴다() {
        var ended = candidate(99);
        var anotherEnded = candidate(98);
        var kept = candidate(91);
        Long skipped = tx.execute(status -> outbox.enqueue(request(ended)));
        Long sent = tx.execute(status -> outbox.enqueue(request(anotherEnded, kept)));
        tx.executeWithoutResult(status -> {
            for (var entry : List.of(ended, anotherEnded)) {
                candidates.findById(entry.candidateId()).orElseThrow().getPoliceItem().endCustody();
            }
        });
        mailer.drain();
        var message = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(smtp).send(message.capture());
        assertThat(message.getValue().getText()).contains("91점").doesNotContain("99점", "98점");
        assertThat(tasks.findById(skipped).orElseThrow().getStatus()).isEqualTo(CandidateMailTask.Status.SKIPPED);
        assertThat(tasks.findById(sent).orElseThrow().getStatus()).isEqualTo(CandidateMailTask.Status.SENT);
    }

    @Test
    void 대기중_수신을_취소하면_복구할_때_발송하지_않는다() {
        var pending = request(candidate(92));
        Long id = tx.execute(status -> outbox.enqueue(pending));
        tx.executeWithoutResult(status -> users.findById(owner.getId()).orElseThrow().updateProfile(null, false));
        mailer.drain();
        verifyNoInteractions(smtp);
        assertThat(tasks.findById(id).orElseThrow().getStatus()).isEqualTo(CandidateMailTask.Status.SKIPPED);
    }

    @Test
    void 발송_중_프로세스가_중단되거나_수신이_불분명한_경우에는_다시_보내지_않는다() {
        var pending = request(candidate(92));
        Long sending = tx.execute(status -> outbox.enqueue(pending));
        assertThat(outbox.claim(sending, "https://app.example.org")).isNotNull();
        assertThat(outbox.claim(sending, "https://app.example.org")).isNull();
        var timeout = request(candidate(91));
        Long id = tx.execute(status -> outbox.enqueue(timeout));
        doThrow(new MailSendException("unknown", new SocketTimeoutException()))
                .when(smtp).send(any(SimpleMailMessage.class));
        mailer.drain();
        mailer.drain();
        verify(smtp).send(any(SimpleMailMessage.class));
        assertThat(tasks.findById(id).orElseThrow().getStatus()).isEqualTo(CandidateMailTask.Status.UNCERTAIN);
    }

    @Test
    void 대기_작업이_로컬_SMTP까지_한_번만_전달된다() throws Exception {
        var first = candidate(92);
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var executor = Executors.newSingleThreadExecutor()) {
            server.setSoTimeout(4000);
            var captured = executor.submit(() -> receiveMail(server));
            var transport = new JavaMailSenderImpl();
            transport.setHost("127.0.0.1");
            transport.setPort(server.getLocalPort());
            transport.setDefaultEncoding("UTF-8");
            transport.getJavaMailProperties().setProperty("mail.smtp.timeout", "4000");
            var restarted = new CandidateMailer(outbox, reader, transport,
                    new CorsProperties(List.of("https://app.example.org")), "refind@example.org", "local", "local");
            try {
                Long id = tx.execute(status -> outbox.enqueue(request(first)));
                restarted.drain();
                restarted.drain();
                var received = captured.get(5, TimeUnit.SECONDS);
                assertThat(received.getSubject()).contains("Refind", "유사한 후보");
                assertThat(received.getAllRecipients()[0].toString()).isEqualTo(owner.getEmail());
                assertThat(received.getContent().toString()).contains("92점", "소유권",
                        "https://app.example.org/candidates/" + first.candidateId());
                assertThat(tasks.findById(id).orElseThrow().getStatus()).isEqualTo(CandidateMailTask.Status.SENT);
            } finally {
                restarted.close();
            }
        }
    }

    // Accept exactly one message on an ephemeral loopback port. No upstream or real recipients.
    private static MimeMessage receiveMail(ServerSocket server) throws Exception {
        try (var socket = server.accept()) {
            socket.setSoTimeout(4000);
            var input = new java.io.BufferedReader(new java.io.InputStreamReader(
                    socket.getInputStream(), StandardCharsets.ISO_8859_1));
            var output = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.US_ASCII);
            output.print("220 local ready\r\n");
            output.flush();
            var body = new StringBuilder();
            for (String command; (command = input.readLine()) != null;) {
                if ("QUIT".equals(command)) {
                    output.print("221 bye\r\n");
                    output.flush();
                    break;
                }
                if ("DATA".equals(command)) {
                    output.print("354 send message\r\n");
                    output.flush();
                    for (String line; (line = input.readLine()) != null && !line.equals(".");) {
                        body.append(line).append("\r\n");
                    }
                }
                output.print("250 OK\r\n");
                output.flush();
            }
            return new MimeMessage(Session.getInstance(new Properties()),
                    new ByteArrayInputStream(body.toString().getBytes(StandardCharsets.ISO_8859_1)));
        }
    }

    @Test
    void 링크는_설정된_웹_주소의_출처만_허용한다() {
        assertThat(CandidateMailer.frontend(List.of("http://example.org", "https://app.example.org/*",
                "https://user@example.org", "https://app.example.org?target=other", "*"))).isNull();
        assertThat(CandidateMailer.frontend(List.of("http://localhost:5173/"))).isEqualTo("http://localhost:5173");
    }

    private void sendPending(CandidateMailRequested request) {
        tx.executeWithoutResult(status -> outbox.enqueue(request));
        mailer.drain();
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
