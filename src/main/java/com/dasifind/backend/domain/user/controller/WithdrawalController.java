package com.dasifind.backend.domain.user.controller;

import com.dasifind.backend.domain.auth.cookie.RefreshTokenCookieFactory;
import com.dasifind.backend.domain.user.dto.request.WithdrawalReqDTO;
import com.dasifind.backend.domain.user.service.WithdrawalService;
import com.dasifind.backend.global.api.ApiResDTO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class WithdrawalController {
    private final WithdrawalService withdrawal;
    private final RefreshTokenCookieFactory cookies;

    @PostMapping("/api/v1/users/me/withdrawal")
    public ResponseEntity<ApiResDTO<Void>> withdraw(@AuthenticationPrincipal Jwt jwt,
                                                      @Valid @RequestBody WithdrawalReqDTO request) {
        withdrawal.withdraw(Long.valueOf(jwt.getSubject()), request);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookies.expire().toString())
                .body(ApiResDTO.success());
    }
}
