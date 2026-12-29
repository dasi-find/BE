package com.dasifind.backend.domain.searchcard.service;

import com.dasifind.backend.domain.user.repository.UserRepository;
import com.dasifind.backend.global.error.BusinessException;
import com.dasifind.backend.global.error.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

/** Serialize the final database write with withdrawal after external work has finished. */
@Service
public class SearchCardWriteGuard {
    private final UserRepository users;

    public SearchCardWriteGuard(UserRepository users) {
        this.users = users;
    }

    @Transactional
    public <T> T saveForCurrentUser(Long userId, Supplier<T> write) {
        users.findByIdForUpdate(userId).orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TOKEN));
        return write.get();
    }
}
