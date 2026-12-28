package com.dasifind.backend.domain.notification.mail;

import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static com.dasifind.backend.domain.notification.mail.CandidateMailTask.Status.*;

@Service
@RequiredArgsConstructor
class CandidateMailOutbox {
    static final int BATCH_SIZE = 32;
    record Dispatch(CandidateMailRequested request, CandidateMailReader.Digest digest) {}

    private final CandidateMailReader reader;
    private final EntityManager em;
    private final CandidateMailTaskRepository tasks;

    @Transactional(propagation = Propagation.MANDATORY)
    public Long enqueue(CandidateMailRequested request) {
        var card = em.getReference(SearchCard.class, request.cardId());
        return tasks.save(new CandidateMailTask(card, request)).getId();
    }

    @Transactional(readOnly = true)
    public List<Long> pending() {
        return tasks.findIds(PENDING, PageRequest.ofSize(BATCH_SIZE));
    }

    @Transactional
    public Dispatch claim(Long id, String origin) {
        var task = tasks.findForUpdateById(id).orElse(null);
        if (task == null || task.getStatus() != PENDING) return null;
        // Failures while loading the recipient or evidence roll back to PENDING.
        var request = task.request();
        var digest = reader.read(request, origin);
        if (digest == null) {
            task.mark(SKIPPED);
            return null;
        }
        task.mark(SENDING);
        return new Dispatch(request, digest);
    }

    @Transactional
    public void complete(Long id, CandidateMailTask.Status status) {
        tasks.findForUpdateById(id).filter(t -> t.getStatus() == SENDING)
                .ifPresent(task -> task.mark(status));
    }

    @Transactional
    public void flagInterruptedSends() {
        var now = LocalDateTime.now();
        // SMTP may have accepted the message before the worker stopped.
        tasks.markStale(SENDING, UNCERTAIN, now, now.minusMinutes(15));
    }
}
