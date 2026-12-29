package com.dasifind.backend.domain.user.service;

import com.dasifind.backend.domain.auth.service.AccountAuthCleanup;
import com.dasifind.backend.domain.auth.service.LoginAttemptService;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImageDeletionTask;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageDeletionTaskRepository;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.repository.LostLocationRepository;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.dto.request.WithdrawalReqDTO;
import com.dasifind.backend.domain.user.repository.UserRepository;
import com.dasifind.backend.global.error.BusinessException;
import com.dasifind.backend.global.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
@RequiredArgsConstructor
public class WithdrawalService {
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final LoginAttemptService attempts;
    private final AccountAuthCleanup auth;
    private final SearchCardRepository cards;
    private final LostLocationRepository locations;
    private final SearchCardImageRepository images;
    private final SearchCardImageDeletionTaskRepository deletions;
    private final SearchCardAnalysisRepository analyses;

    @Transactional
    public void withdraw(Long userId, WithdrawalReqDTO request) {
        if (!Boolean.TRUE.equals(request.confirmed())) throw new BusinessException(ErrorCode.INVALID_REQUEST);
        var owner = users.findByIdForUpdate(userId).orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TOKEN));
        String email = owner.getEmail().trim().toLowerCase(Locale.ROOT);
        attempts.ensureAllowed(email);
        if (!passwords.matches(request.password(), owner.getPassword())) {
            attempts.recordFailure(email);
            throw new BusinessException(ErrorCode.CURRENT_PASSWORD_MISMATCH);
        }

        // Card writers take the same locks. Keep the object keys until the worker confirms deletion.
        var ownedCards = cards.findAllByUserIdOrderByIdAsc(userId);
        var uploads = images.findAllByUserIdOrderByIdAsc(userId);
        deletions.saveAll(uploads.stream()
                .map(image -> SearchCardImageDeletionTask.create(image.getStorageKey())).toList());
        images.deleteAll(uploads);
        if (!ownedCards.isEmpty()) {
            var ids = ownedCards.stream().map(SearchCard::getId).toList();
            locations.deleteAll(locations.findAllBySearchCardIdIn(ids));
            // Removing a card cascades to its assessments, evidence, mail and matching tasks.
            cards.deleteAll(ownedCards);
        }
        cards.flush();
        analyses.deleteAllByUserId(userId);
        analyses.flush();
        users.delete(owner);
        users.flush();

        // Redis failure rolls back SQL and the object deletion queue. Revoke before releasing the lock.
        auth.clear(userId, email);
    }
}
