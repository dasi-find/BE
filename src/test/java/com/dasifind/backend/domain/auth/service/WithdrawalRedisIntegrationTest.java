package com.dasifind.backend.domain.auth.service;

import com.dasifind.backend.domain.auth.model.EmailVerificationState;
import com.dasifind.backend.domain.auth.mail.VerificationEmailSender;
import com.dasifind.backend.domain.auth.repository.EmailVerificationRepository;
import com.dasifind.backend.domain.auth.repository.RefreshTokenRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Opt in with a fresh disposable local Redis. No external credentials or SMTP required. */
@EnabledIfEnvironmentVariable(named = "DASI_REDIS_TEST_PORT", matches = "[1-9][0-9]{3,4}")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:withdrawal_redis;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
        "spring.data.redis.host=127.0.0.1",
        "spring.data.redis.port=${DASI_REDIS_TEST_PORT}"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class WithdrawalRedisIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired AuthTokenService tokens;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired StringRedisTemplate redis;
    @Autowired EmailVerificationRepository verification;
    @Autowired EmailVerificationService verificationService;
    @MockitoBean VerificationEmailSender mail;
    @Autowired RefreshTokenRepository refresh;
    @Autowired LoginAttemptService attempts;

    @Test
    void erasesAllDevicesAndOutstandingSignupSecretsForOnlyTheWithdrawingOwner() throws Exception {
        String email = UUID.randomUUID() + "@example.org";
        String otherEmail = UUID.randomUUID() + "@example.org";
        var owner = users.saveAndFlush(User.create(email, passwords.encode("Example123!"), "탈퇴", false));
        var other = users.saveAndFlush(User.create(otherEmail, "encoded", "유지", false));
        var first = tokens.issue(owner.getId());
        var second = tokens.refresh(tokens.issue(owner.getId()).refreshToken());
        var kept = tokens.issue(other.getId());
        var ttl = Duration.ofMinutes(5);
        for (int i = 0; i < 280; i++) {
            refresh.save("legacy-" + i, owner.getId(), ttl);
        }
        for (String address : new String[]{email, otherEmail}) {
            String tag = address.equals(email) ? "deleted" : "preserved";
            verification.saveRequest("ev_" + tag, new EmailVerificationState(address, "hash", 2), ttl);
            redis.opsForValue().set("auth:email-verification:token:evt_" + tag, address, ttl);
            redis.opsForValue().set("auth:email-verification:confirmed:ev_old_" + tag, hash(address), ttl);
            verification.acquireSendCooldown(hash(address), ttl);
            attempts.recordFailure(address);
        }
        mvc.perform(post("/api/v1/users/me/withdrawal")
                        .header("Authorization", "Bearer " + first.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"password":"Example123!","confirmed":true}
                                """))
                .andExpect(status().isOk());

        assertThat(users.existsById(owner.getId())).isFalse();
        for (var old : new String[]{first.refreshToken(), second.refreshToken()}) {
            assertThat(refresh.findUserId(hash(old))).isEmpty();
            mvc.perform(post("/api/v1/auth/token/refresh").cookie(new Cookie("__Host-refresh_token", old)))
                    .andExpect(status().isUnauthorized());
        }
        for (int i = 0; i < 280; i++) {
            assertThat(refresh.findUserId("legacy-" + i)).isEmpty();
        }
        assertThat(verification.findRequest("ev_deleted")).isEmpty();
        assertThat(verification.matchesToken("evt_deleted", email)).isFalse();
        assertThat(verification.isConfirmed("ev_old_deleted")).isFalse();
        assertThat(redis.hasKey("auth:email-verification:cooldown:" + hash(email))).isFalse();
        assertThat(redis.hasKey("auth:login-attempt:" + hash(email))).isFalse();

        assertThat(verification.findRequest("ev_preserved")).isPresent();
        assertThat(verification.matchesToken("evt_preserved", otherEmail)).isTrue();
        assertThat(verification.isConfirmed("ev_old_preserved")).isTrue();
        assertThat(redis.hasKey("auth:email-verification:cooldown:" + hash(otherEmail))).isTrue();
        assertThat(redis.hasKey("auth:login-attempt:" + hash(otherEmail))).isTrue();
        mvc.perform(post("/api/v1/auth/token/refresh")
                        .cookie(new Cookie("__Host-refresh_token", kept.refreshToken())))
                .andExpect(status().isOk());
    }

    @Test
    void lateIncorrectCodeCannotRecreateADeletedRequestWithoutAnExpiry() {
        String verificationId = "ev_" + UUID.randomUUID();
        verification.incrementAttempts(verificationId);
        assertThat(redis.hasKey("auth:email-verification:request:" + verificationId)).isFalse();
    }

    @Test
    void confirmationCreatesAnEmailScopedMarkerAndOnlyOneUsableToken() throws Exception {
        String email = UUID.randomUUID() + "@example.org";
        var request = verificationService.send(email);
        var code = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mail).sendVerificationCode(eq(email), code.capture(), anyLong());
        var result = verificationService.confirm(request.verificationId(), code.getValue());
        assertThat(verification.findRequest(request.verificationId())).isEmpty();
        assertThat(verification.matchesToken(result.verificationToken(), email)).isTrue();
        assertThat(redis.opsForValue().get("auth:email-verification:confirmed:" + request.verificationId()))
                .isEqualTo(hash(email));
        assertThat(verification.consumeToken(result.verificationToken(), email)).isTrue();
        assertThat(verification.consumeToken(result.verificationToken(), email)).isFalse();
    }

    private String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
