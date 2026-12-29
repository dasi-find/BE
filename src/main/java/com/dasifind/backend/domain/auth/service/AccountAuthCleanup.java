package com.dasifind.backend.domain.auth.service;

import com.dasifind.backend.domain.auth.repository.RedisAccountCredentials;
import org.springframework.stereotype.Service;

import java.util.Locale;

@Service
public class AccountAuthCleanup {
    private final LoginAttemptService attempts;
    private final RedisAccountCredentials credentials;

    public AccountAuthCleanup(LoginAttemptService attempts, RedisAccountCredentials credentials) {
        this.attempts = attempts;
        this.credentials = credentials;
    }

    /** The caller holds the same user row lock as token issuance and rotation. */
    public void clear(Long userId, String email) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        credentials.clear(userId, normalized, LoginAttemptService.emailKey(normalized));
        attempts.clear(normalized);
    }
}
