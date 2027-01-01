package com.dasifind.backend.domain.searchcard.service;

import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.dto.request.SearchCardLostLocationReqDTO;
import com.dasifind.backend.domain.searchcard.dto.request.SearchCardUpdateReqDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardUpdateResDTO;
import com.dasifind.backend.domain.searchcard.entity.LostLocation;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import com.dasifind.backend.domain.searchcard.image.model.SearchCardImageType;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageDeletionTaskRepository;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.repository.LostLocationRepository;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import com.dasifind.backend.global.error.BusinessException;
import com.dasifind.backend.global.error.ErrorCode;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "app.ai.analysis.base-url=")
@ActiveProfiles("test")
@Transactional
class SearchCardUpdateIntegrationTest {

    @Autowired
    private SearchCardUpdateService service;

    @Autowired
    private SearchCardRepository searchCardRepository;

    @Autowired
    private LostLocationRepository lostLocationRepository;

    @Autowired
    private SearchCardAnalysisRepository searchCardAnalysisRepository;

    @Autowired
    private SearchCardImageRepository searchCardImageRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private SearchCardImageDeletionTaskRepository deletions;

    @Autowired
    private EntityManager entityManager;

    @Test
    void 새_분석_결과로_카드와_분실위치를_교체하고_기존_이미지를_유지한다() {
        User user = userRepository.saveAndFlush(User.create(
                "update-owner@example.com",
                "encoded-password",
                "민준",
                true
        ));
        SearchCardAnalysis oldAnalysis = saveAnalysis(user.getId(), "BLACK");
        SearchCardAnalysis newAnalysis = saveAnalysis(user.getId(), "NAVY");
        LocalDateTime now = LocalDateTime.now();
        SearchCard searchCard = searchCardRepository.saveAndFlush(SearchCard.create(
                user.getId(),
                oldAnalysis.getId(),
                "WALLET",
                "기존 카드지갑",
                List.of("BLACK"),
                null,
                null,
                "기존 특징",
                LocalDate.of(2026, 8, 16),
                null,
                null,
                now
        ));
        lostLocationRepository.saveAndFlush(LostLocation.create(
                searchCard.getId(),
                "기존 위치",
                "기존 주소",
                new BigDecimal("37.3900000"),
                new BigDecimal("127.1100000"),
                null,
                now
        ));
        SearchCardImage image = SearchCardImage.create(
                user.getId(),
                "search-card-images/update/reference.jpg",
                SearchCardImageType.REFERENCE,
                "image/jpeg",
                1024
        );
        image.attachTo(searchCard.getId());
        searchCardImageRepository.saveAndFlush(image);

        SearchCardUpdateResDTO response = service.update(
                user.getId(),
                searchCard.getId(),
                request(newAnalysis.getId(), null)
        );
        entityManager.flush();
        entityManager.clear();

        SearchCard updatedCard = searchCardRepository.findById(searchCard.getId()).orElseThrow();
        LostLocation updatedLocation = lostLocationRepository
                .findBySearchCardId(searchCard.getId())
                .orElseThrow();
        SearchCardImage maintainedImage = searchCardImageRepository.findById(image.getId())
                .orElseThrow();

        assertThat(response.rematchScheduled()).isFalse();
        assertThat(updatedCard.getAnalysisId()).isEqualTo(newAnalysis.getId());
        assertThat(updatedCard.getItemName()).isEqualTo("남색 카드지갑");
        assertThat(updatedCard.getColors()).containsExactly("NAVY", "BLACK");
        assertThat(updatedCard.getLostEndTime()).isEqualTo(LocalTime.of(21, 0));
        assertThat(updatedLocation.getPlaceName()).isEqualTo("판교역 스타벅스");
        assertThat(updatedLocation.getDescription()).isEqualTo("카페에서 마지막으로 사용했습니다.");
        assertThat(maintainedImage.getSearchCardId()).isEqualTo(searchCard.getId());
        assertThat(searchCardAnalysisRepository.findById(oldAnalysis.getId())).isEmpty();
        assertThat(searchCardAnalysisRepository.findById(newAnalysis.getId())).isPresent();
    }

    @Test
    void 이전_화면의_저장은_다른_기기에서_해제한_동의와_사진을_덮어쓰지_못한다() {
        Long owner = user("two-tabs");
        Long cardId = card(owner);
        var card = searchCardRepository.findById(cardId).orElseThrow();
        var photo = image(owner, cardId, "kept");
        var extra = image(owner, null, "not-attached");
        var oldAnalysis = saveAnalysis(owner, "NAVY").getId();
        service.update(owner, cardId, request(oldAnalysis, List.of(photo.getId()), true, card.getAnalysisId()));
        assertThat(card.isPhotoAnalysisConsent()).isTrue();

        var current = saveAnalysis(owner, "NAVY").getId();
        service.update(owner, cardId, request(current, null, false, oldAnalysis));
        var stale = request(saveAnalysis(owner, "NAVY").getId(), List.of(extra.getId()), true, oldAnalysis);
        assertThatThrownBy(() -> service.update(owner, cardId, stale))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.DUPLICATE_REQUEST));
        assertThat(card.getAnalysisId()).isEqualTo(current);
        assertThat(card.isPhotoAnalysisConsent()).isFalse();
        assertThat(photo.getSearchCardId()).isEqualTo(cardId);
        assertThat(extra.getSearchCardId()).isNull();
        assertThat(deletions.findAll()).isEmpty();
    }

    @Test
    void 사진을_유지하면서_동의를_변경하고_사진을_비우면_동의를_해제한다() {
        Long owner = user("photo-consent");
        Long cardId = card(owner);
        var photo = image(owner, cardId, "consent");
        var card = searchCardRepository.findById(cardId).orElseThrow();
        assertThat(card.isPhotoAnalysisConsent()).isFalse();
        service.update(owner, cardId, request(saveAnalysis(owner, "NAVY").getId(), null, true));
        assertThat(card.isPhotoAnalysisConsent()).isFalse();
        service.update(owner, cardId, request(saveAnalysis(owner, "NAVY").getId(), List.of(photo.getId()), true));
        assertThat(card.isPhotoAnalysisConsent()).isTrue();
        service.update(owner, cardId, request(saveAnalysis(owner, "NAVY").getId(), null, true));
        assertThat(card.isPhotoAnalysisConsent()).isTrue();
        var previous = card.getAnalysisId();
        assertThat(searchCardImageRepository.canComparePhoto(photo.getId(), previous, LocalDateTime.now())).isTrue();
        service.update(owner, cardId, request(saveAnalysis(owner, "NAVY").getId(), null, false));
        assertThat(searchCardImageRepository.canComparePhoto(photo.getId(), card.getAnalysisId(), LocalDateTime.now())).isFalse();
        assertThat(card.isPhotoAnalysisConsent()).isFalse();
        assertThat(searchCardImageRepository.findById(photo.getId())).isPresent();
        service.update(owner, cardId, request(saveAnalysis(owner, "NAVY").getId(), List.of(photo.getId()), true));
        assertThat(card.isPhotoAnalysisConsent()).isTrue();
        assertThat(searchCardImageRepository.canComparePhoto(photo.getId(), previous, LocalDateTime.now())).isFalse();
        service.update(owner, cardId, request(saveAnalysis(owner, "NAVY").getId(), List.of(), true));
        assertThat(card.isPhotoAnalysisConsent()).isFalse();
    }

    @Test
    void 선택한_기존_사진과_새_사진만_연결하고_나머지는_삭제_예약한다() {
        Long owner = user("owner");
        Long card = card(owner);
        SearchCardImage keep = image(owner, card, "keep");
        SearchCardImage remove = image(owner, card, "remove");
        SearchCardImage add = image(owner, null, "add");

        service.update(owner, card, request(saveAnalysis(owner, "NAVY").getId(),
                List.of(keep.getId(), add.getId())));
        entityManager.flush();
        entityManager.clear();

        assertThat(searchCardImageRepository.findAllBySearchCardIdOrderByIdAsc(card))
                .extracting(SearchCardImage::getId).containsExactly(keep.getId(), add.getId());
        assertThat(searchCardImageRepository.findById(remove.getId())).isEmpty();
        assertThat(deletions.findAll()).extracting(task -> task.getStorageKey())
                .containsExactly(remove.getStorageKey());

        service.update(owner, card, request(saveAnalysis(owner, "BLACK").getId(), List.of()));
        entityManager.flush();
        entityManager.clear();

        assertThat(searchCardImageRepository.findAllBySearchCardIdOrderByIdAsc(card)).isEmpty();
        assertThat(deletions.findAll()).extracting(task -> task.getStorageKey()).containsExactlyInAnyOrder(
                remove.getStorageKey(), keep.getStorageKey(), add.getStorageKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "unknown", "otherUser", "otherCard"})
    void 사용할_수_없는_사진이_섞이면_기존_사진과_신규_사진을_변경하지_않는다(String reason) {
        Long owner = user("owner");
        Long cardId = card(owner);
        SearchCardImage original = image(owner, cardId, "original");
        SearchCardImage pending = image(owner, null, "pending");
        Long invalidId = switch (reason) {
            case "duplicate" -> pending.getId();
            case "otherUser" -> image(user("other"), null, "other-user").getId();
            case "otherCard" -> image(owner, card(owner), "other-card").getId();
            default -> Long.MAX_VALUE;
        };
        ErrorCode expected = switch (reason) {
            case "duplicate" -> ErrorCode.INVALID_REQUEST;
            case "otherUser" -> ErrorCode.FORBIDDEN;
            case "otherCard" -> ErrorCode.DUPLICATE_REQUEST;
            default -> ErrorCode.RESOURCE_NOT_FOUND;
        };
        var update = request(saveAnalysis(owner, "NAVY").getId(), List.of(pending.getId(), invalidId));

        assertThatThrownBy(() -> service.update(owner, cardId, update))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(expected));
        assertThat(pending.getSearchCardId()).isNull();
        assertThat(searchCardImageRepository.findById(original.getId())).isPresent();
        assertThat(deletions.findAll()).isEmpty();
    }

    private Long user(String name) {
        return userRepository.saveAndFlush(User.create(name + "@example.com", "encoded", name, true)).getId();
    }

    private Long card(Long owner) {
        var now = LocalDateTime.now();
        Long cardId = searchCardRepository.saveAndFlush(SearchCard.create(
                owner, saveAnalysis(owner, "BLACK").getId(), "WALLET", "기존 지갑", List.of("BLACK"),
                null, null, "기존 특징", LocalDate.now().minusDays(1), null, null, now)).getId();
        lostLocationRepository.saveAndFlush(LostLocation.create(cardId, "기존 위치", "기존 주소",
                BigDecimal.valueOf(37), BigDecimal.valueOf(127), null, now));
        return cardId;
    }

    private SearchCardImage image(Long user, Long searchCardId, String key) {
        var image = SearchCardImage.create(user, "search-card-images/" + key + ".jpg",
                SearchCardImageType.ACTUAL, "image/jpeg", 1024);
        if (searchCardId != null) {
            image.attachTo(searchCardId);
        }
        return searchCardImageRepository.saveAndFlush(image);
    }

    private SearchCardAnalysis saveAnalysis(Long userId, String color) {
        return searchCardAnalysisRepository.saveAndFlush(SearchCardAnalysis.create(
                userId,
                new AiAnalysisClientResDTO(
                        "WALLET",
                        "CARD_WALLET",
                        List.of(color),
                        null,
                        List.of("LEATHER"),
                        null,
                        List.of("오른쪽 아래 큰 긁힘"),
                        "preprocess-v1"
                )
        ));
    }

    private SearchCardUpdateReqDTO request(Long analysisId, List<Long> imageIds) {
        return request(analysisId, imageIds, null);
    }

    private SearchCardUpdateReqDTO request(Long analysisId, List<Long> imageIds, Boolean consent) {
        return request(analysisId, imageIds, consent, null);
    }

    private SearchCardUpdateReqDTO request(Long analysisId, List<Long> imageIds, Boolean consent, Long expectedAnalysisId) {
        return new SearchCardUpdateReqDTO(
                analysisId,
                "WALLET",
                "남색 카드지갑",
                List.of("NAVY", "BLACK"),
                null,
                "LEATHER",
                "오른쪽 아래에 큰 긁힘이 있어요.",
                LocalDate.of(2026, 8, 17),
                LocalTime.of(18, 0),
                LocalTime.of(21, 0),
                new SearchCardLostLocationReqDTO(
                        "판교역 스타벅스",
                        "경기도 성남시 분당구 판교역로 166",
                        new BigDecimal("37.3947000"),
                        new BigDecimal("127.1112000"),
                        "카페에서 마지막으로 사용했습니다."
                ),
                imageIds,
                consent,
                expectedAnalysisId
        );
    }
}
