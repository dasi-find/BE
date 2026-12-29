package com.dasifind.backend.domain.auth.repository;

import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

@Repository
public class RedisAccountCredentials {
    private static final int BATCH = 128;
    private static final DefaultRedisScript<Long> DELETE_OWNED = new DefaultRedisScript<>("""
            local deleted = 0
            for _, key in ipairs(KEYS) do
                local value
                if ARGV[2] == 'hash' then
                    value = redis.call('HGET', key, 'email')
                else
                    value = redis.call('GET', key)
                end
                if value == ARGV[1] then
                    deleted = deleted + redis.call('DEL', key)
                end
            end
            return deleted
            """, Long.class);

    private final StringRedisTemplate redis;

    public RedisAccountCredentials(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void clear(Long userId, String email, String emailKey) {
        // Confirmation exchanges a live request for a token in a single operation.
        // Remove requests first so a concurrent confirmation cannot leave a new token.
        removeOwned(RedisEmailVerificationRepository.REQUEST_PREFIX, email, "hash");
        removeOwned(RedisEmailVerificationRepository.TOKEN_PREFIX, email, "string");
        removeOwned(RedisEmailVerificationRepository.CONFIRMED_PREFIX, emailKey, "string");
        removeOwned(RedisRefreshTokenRepository.KEY_PREFIX, userId.toString(), "string");
        redis.delete(RedisEmailVerificationRepository.COOLDOWN_PREFIX + emailKey);
    }

    // Legacy tokens are keyed by random IDs or hashes, with ownership stored only in their values.
    // SCAN keeps memory bounded and permits other clients to run between checks.
    private void removeOwned(String prefix, String owner, String kind) {
        var options = ScanOptions.scanOptions().match(prefix + "*").count(BATCH).build();
        try (var cursor = redis.scan(options)) {
            List<String> batch = new ArrayList<>(BATCH);
            while (cursor.hasNext()) {
                batch.add(cursor.next());
                if (batch.size() == BATCH || !cursor.hasNext()) {
                    redis.execute(DELETE_OWNED, batch, owner, kind);
                    batch.clear();
                }
            }
        }
    }
}
