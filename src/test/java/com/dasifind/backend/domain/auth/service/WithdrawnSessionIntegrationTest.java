package com.dasifind.backend.domain.auth.service;

import com.dasifind.backend.domain.auth.repository.RefreshTokenRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import com.dasifind.backend.global.error.BusinessException;
import com.dasifind.backend.global.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:withdrawn_session;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class WithdrawnSessionIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired AuthTokenService tokens;
    @Autowired JwtDecoder decoder;
    @MockitoBean RefreshTokenRepository refresh;

    @Test
    void oldSignedAccessTokenIsInvalidEvenAfterSignupWithTheSameEmail() throws Exception {
        var email = "previous-owner@example.org";
        var owner = users.saveAndFlush(User.create(email, "encoded", "테스트", false));
        String access = tokens.issue(owner.getId()).accessToken();
        String bearer = "Bearer " + access;
        mvc.perform(get("/api/v1/users/me").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk());
        users.deleteById(owner.getId());
        users.saveAndFlush(User.create(email, "encoded", "재가입", false));

        assertThatThrownBy(() -> decoder.decode(access)).isInstanceOf(BadJwtException.class);
        mvc.perform(get("/api/v1/users/me").header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH4012"));
    }

    @Test
    void cannotRotateAStaleRedisSessionOfADeletedUser() {
        var user = users.saveAndFlush(User.create("stale@example.org", "encoded", "테스트", false));
        users.deleteById(user.getId());
        when(refresh.findUserId(anyString())).thenReturn(Optional.of(user.getId()));
        when(refresh.rotate(anyString(), anyString(), any())).thenReturn(true);

        assertThatThrownBy(() -> tokens.refresh("old-refresh"))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        org.assertj.core.api.Assertions.assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.INVALID_TOKEN));
        verify(refresh, never()).rotate(anyString(), anyString(), any());
    }

    @Test
    void cannotFinishLoginIfWithdrawalWonTheWriteLock() {
        var user = users.saveAndFlush(User.create("race@example.org", "encoded", "테스트", false));
        users.deleteById(user.getId());
        assertThatThrownBy(() -> tokens.issue(user.getId())).isInstanceOf(BusinessException.class);
        verify(refresh, never()).save(anyString(), any(), any());
    }
}
