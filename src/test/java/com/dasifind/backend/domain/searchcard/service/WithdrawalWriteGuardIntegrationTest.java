package com.dasifind.backend.domain.searchcard.service;

import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClient;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.dto.request.LostLocationReqDTO;
import com.dasifind.backend.domain.searchcard.analysis.dto.request.SearchCardAnalysisReqDTO;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.analysis.service.SearchCardAnalysisService;
import com.dasifind.backend.domain.searchcard.image.model.SearchCardImageType;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageDeletionTaskRepository;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.image.service.SearchCardImageService;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorage;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorageException;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import com.dasifind.backend.global.error.BusinessException;
import com.dasifind.backend.global.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:withdrawal_writes;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
        "app.search-card-image.deletion-cleanup-initial-delay=1h"
})
@ActiveProfiles("test")
class WithdrawalWriteGuardIntegrationTest {
    @Autowired UserRepository users;
    @Autowired SearchCardImageService uploads;
    @Autowired SearchCardAnalysisService analysis;
    @Autowired SearchCardImageRepository images;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired SearchCardImageDeletionTaskRepository queue;
    @MockitoBean ImageStorage storage;
    @MockitoBean AiAnalysisClient ai;

    @Test
    void dropsLateAnalysisWhenItsOwnerWasDeletedDuringInference() {
        var user = users.saveAndFlush(User.create("ai@example.org", "encoded", "테스트", false));
        var request = new SearchCardAnalysisReqDTO("WALLET", "지갑", List.of(), null, "남색 가죽 지갑",
                List.of(), LocalDate.now(), null, null,
                new LostLocationReqDTO("역", "주소", BigDecimal.ONE, BigDecimal.ONE, null), false);
        when(ai.analyze(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            users.deleteById(user.getId());
            return new AiAnalysisClientResDTO("WALLET", "지갑", List.of(), null, List.of(),
                    null, List.of(), "test");
        });

        assertThatThrownBy(() -> analysis.analyze(user.getId(), request))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVALID_TOKEN));
        assertThat(analyses.count()).isZero();
    }

    @Test
    void retriesObjectDeletionIfWithdrawalCompletedDuringUploadAndCompensationFails() {
        var user = users.saveAndFlush(User.create("upload@example.org", "encoded", "테스트", false));
        var file = new MockMultipartFile("file", new byte[]{(byte) 255, (byte) 216, (byte) 255, 0});
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            users.deleteById(user.getId());
            return null;
        }).when(storage).upload(anyString(), anyString(), any());
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            throw new ImageStorageException("temporary error", null);
        }).when(storage).delete(anyString());

        assertThatThrownBy(() -> uploads.upload(user.getId(), file, SearchCardImageType.ACTUAL))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVALID_TOKEN));
        assertThat(images.count()).isZero();
        assertThat(queue.findAll()).singleElement().satisfies(task -> {
            verify(storage).upload(eq(task.getStorageKey()), anyString(), any());
            verify(storage).delete(task.getStorageKey());
        });
    }
}
