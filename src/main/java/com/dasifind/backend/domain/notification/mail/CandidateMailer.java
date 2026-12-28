package com.dasifind.backend.domain.notification.mail;

import com.dasifind.backend.global.config.CorsProperties;
import jakarta.annotation.PreDestroy;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.net.ConnectException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static com.dasifind.backend.domain.notification.mail.CandidateMailTask.Status.*;

@Component
class CandidateMailer {
    private static final Logger log = LoggerFactory.getLogger(CandidateMailer.class);
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), Thread.ofPlatform().name("candidate-mail-", 1).factory());
    private final CandidateMailOutbox outbox;
    private final CandidateMailReader reader;
    private final JavaMailSender sender;
    private final String from;
    private final String origin;

    CandidateMailer(CandidateMailOutbox outbox, CandidateMailReader reader, JavaMailSender sender, CorsProperties cors,
                    @Value("${app.mail.from}") String from,
                    @Value("${spring.mail.username:}") String username,
                    @Value("${spring.mail.password:}") String password) {
        this.outbox = outbox;
        this.reader = reader;
        this.sender = sender;
        this.from = from;
        this.origin = username.isBlank() || password.isBlank() || !validAddress(from)
                ? null : frontend(cors.allowedOrigins());
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void persist(CandidateMailRequested request) {
        if (origin != null && !request.entries().isEmpty()) outbox.enqueue(request);
    }

    @TransactionalEventListener
    public void afterCommit(CandidateMailRequested request) {
        if (origin != null && !request.entries().isEmpty()) wake();
    }

    @Scheduled(initialDelay = 10000, fixedDelay = 60000)
    public void recover() {
        if (origin == null) return;
        outbox.flagInterruptedSends();
        wake();
    }

    private void wake() {
        try {
            // Signals can be coalesced. Only the database holds the work.
            worker.execute(this::drain);
        } catch (RejectedExecutionException busy) {
            if (worker.isShutdown()) log.info("Pending candidate mail retained for next startup");
        }
    }

    void drain() {
        if (origin == null) return;
        try {
            var pending = outbox.pending();
            boolean failed = false;
            for (Long id : pending) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    var dispatch = outbox.claim(id, origin);
                    if (dispatch == null) continue;
                    outbox.complete(id, deliver(dispatch, true));
                } catch (RuntimeException failure) {
                    failed = true;
                    log.warn("Candidate mail task {} interrupted ({})", id, failure.getClass().getSimpleName());
                }
            }
            if (!failed && pending.size() == CandidateMailOutbox.BATCH_SIZE) wake();
        } catch (RuntimeException failure) {
            log.warn("Candidate mail worker interrupted ({})", failure.getClass().getSimpleName());
        }
    }

    private CandidateMailTask.Status deliver(CandidateMailOutbox.Dispatch dispatch, boolean retry) {
        try {
            var digest = dispatch.digest();
            if (digest == null || !validAddress(digest.email())) return SKIPPED;
            var message = new SimpleMailMessage();
            message.setFrom(from);
            message.setTo(digest.email());
            message.setSubject("[Refind] 수색 중인 물품과 유사한 후보가 있어요");
            message.setText(String.join("\n\n", digest.sections()) + "\n\n"
                    + "적합도는 유사성을 나타내는 참고 점수입니다. 근거 충족도는 비교할 수 있었던 항목의 비율입니다.\n"
                    + "같은 물건인지와 소유권은 보관 경찰관서 등 보관기관에서 최종 확인해 주세요.");
            sender.send(message);
            return SENT;
        } catch (RuntimeException failure) {
            // An ambiguous timeout may mean SMTP already accepted the message.
            if (failure instanceof MailSendException mail && mail.contains(ConnectException.class)
                    && mail.getFailedMessages().values().stream().allMatch(error -> error == mail.getCause())) {
                if (!retry) return FAILED;
                var current = reader.read(dispatch.request(), origin);
                return deliver(new CandidateMailOutbox.Dispatch(dispatch.request(), current), false);
            }
            log.warn("Candidate email unavailable ({})", failure.getClass().getSimpleName());
            return UNCERTAIN;
        }
    }

    private static boolean validAddress(String address) {
        if (address == null || address.chars().anyMatch(Character::isISOControl)) return false;
        try {
            return address.equals(new InternetAddress(address, true).getAddress());
        } catch (AddressException invalid) {
            return false;
        }
    }

    static String frontend(List<String> origins) {
        String local = null;
        for (String entry : origins) {
            try {
                var uri = URI.create(entry);
                if (uri.getScheme() == null || uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                        || uri.getRawFragment() != null || uri.getPort() > 65535
                        || !List.of("", "/").contains(uri.getRawPath())) continue;
                var origin = uri.getScheme() + "://" + uri.getRawAuthority();
                if ("https".equals(uri.getScheme())) return origin;
                if ("http".equals(uri.getScheme()) && List.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost())) {
                    local = origin;
                }
            } catch (IllegalArgumentException invalid) {
                // A wildcard or malformed CORS entry cannot be used for a sign-in link.
            }
        }
        return local;
    }

    @PreDestroy
    void close() {
        worker.shutdownNow();
    }
}
