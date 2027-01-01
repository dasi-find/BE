package com.dasifind.backend.domain.searchcard.analysis;

import com.dasifind.backend.domain.candidate.dto.response.CandidateDetailResDTO;
import com.dasifind.backend.domain.candidate.dto.response.CandidateListResDTO;
import com.dasifind.backend.domain.notification.dto.response.NotificationListResDTO;
import com.dasifind.backend.domain.notification.model.NotificationType;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.importer.PoliceItemImporter;
import com.dasifind.backend.domain.policeitem.model.PoliceItemDetails;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.dto.response.SearchCardAnalysisResDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardCreateResDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardDetailResDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardListResDTO;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.image.dto.response.SearchCardImageUploadResDTO;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorage;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.annotation.DirtiesContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Opt-in HTTP contract check against a loopback FastAPI server. See docs/integration/local-ai.md. */
@EnabledIfEnvironmentVariable(named = "AI_ANALYSIS_BASE_URL", matches = "http://127\\.0\\.0\\.1:18091")
@SpringBootTest(properties = {
        "app.ai.analysis.base-url=http://127.0.0.1:18091",
        "spring.datasource.url=jdbc:h2:mem:refind_local_ai;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LocalAiIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired PoliceItemImporter importer;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired SearchCardRepository cards;
    @Autowired PoliceItemRepository items;
    @MockitoBean ImageStorage storage;
    @TempDir static Path photoDir;

    @DynamicPropertySource
    static void configurePhotos(DynamicPropertyRegistry properties) {
        properties.add("app.matching.photo-directory", () -> photoDir.toString());
    }

    private Long ownerId;

    @BeforeEach
    void createOwner() {
        ownerId = users.saveAndFlush(User.create("local-ai@example.com", "encoded", "테스트", false)).getId();
    }

    @Test
    @Transactional
    void registerWithoutPhoto() throws Exception {
        var card = createReviewedCard();
        var list = result(get("/api/v1/search-cards"), SearchCardListResDTO.class);
        assertThat(list.content()).singleElement().satisfies(row -> {
            assertThat(row.id()).isEqualTo(card.getId());
            assertThat(row.itemName()).isEqualTo("남색 카드지갑");
            assertThat(row.lostPlaceName()).isEqualTo("판교역");
        });
        var detail = result(get("/api/v1/search-cards/{id}", card.getId()), SearchCardDetailResDTO.class);
        assertThat(detail.images()).isEmpty();
        assertThat(detail.colors()).containsExactly("남색");
        assertThat(detail.material()).isEqualTo("인조가죽");
        assertThat(detail.featureDescription()).isEqualTo("앞면에 은색 로고와 오른쪽 흠집");
        assertThat(detail.analysis().features()).containsExactly("가죽 지갑 앞면에 은색 로고");
    }

    private SearchCard createReviewedCard(Long... photoIds) throws Exception {
        var draft = mapper.createObjectNode();
        draft.put("category", "WALLET").put("itemName", "카드지갑")
                .put("featureDescription", "가죽 지갑 앞면에 은색 로고").put("lostDate", "2025-08-17");
        draft.putArray("color").add("파랑");
        draft.put("photoAnalysisConsent", photoIds.length > 0);
        var images = draft.putArray("imageIds");
        for (Long photoId : photoIds) images.add(photoId);
        draft.putObject("lostLocation").put("placeName", "판교역").put("address", "경기도 성남시 분당구")
                .put("latitude", 37.3947).put("longitude", 127.1112);
        var analysis = result(post("/api/v1/search-card-analyses").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(draft)), SearchCardAnalysisResDTO.class);
        assertThat(analysis.modelVersion()).isEqualTo("text-rules-v1");
        assertThat(analysis.colors()).containsExactly("파랑");
        assertThat(analysis.materials()).contains("가죽");
        assertThat(result(get("/api/v1/search-card-analyses/{id}", analysis.analysisId()),
                SearchCardAnalysisResDTO.class)).isEqualTo(analysis);

        draft.put("analysisId", analysis.analysisId()).put("itemName", "남색 카드지갑")
                .put("material", "인조가죽").put("featureDescription", "앞면에 은색 로고와 오른쪽 흠집");
        draft.putArray("color").add("남색");
        var created = result(post("/api/v1/search-cards").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(draft)), SearchCardCreateResDTO.class);
        var detail = result(get("/api/v1/search-cards/{id}", created.searchCardId()), SearchCardDetailResDTO.class);
        assertThat(detail.photoAnalysisConsent()).isEqualTo(photoIds.length > 0);
        return cards.findById(created.searchCardId()).orElseThrow();
    }

    @Test
    void photoUploadThroughLocalModelPersistsScoresAndReassessesOnPhotoRemoval() throws Exception {
        var image = new java.awt.image.BufferedImage(160, 120, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(java.awt.Color.WHITE);
        graphics.fillRect(0, 0, 160, 120);
        graphics.setColor(new java.awt.Color(22, 40, 75));
        graphics.fillRoundRect(28, 28, 105, 64, 8, 8);
        graphics.dispose();
        var stream = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpg", stream);
        byte[] jpeg = stream.toByteArray();
        when(storage.createDownloadUrl(anyString())).thenReturn("https://example.org/test.jpg");
        when(storage.read(anyString(), anyInt())).thenReturn(jpeg);
        var file = new MockMultipartFile("file", "sample.jpg", "image/jpeg", jpeg);
        var upload = result(multipart("/api/v1/search-card-images").file(file).param("imageType", "ACTUAL"),
                SearchCardImageUploadResDTO.class);
        var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jpeg));
        Files.write(photoDir.resolve(hash + ".jpg"), jpeg);
        var path = photoDir.resolve("police_items.json");
        var row = """
                [{"source":"POLICE","atc_id":"TEST-PHOTO","found_sequence":"1","item_name":"남색 카드지갑",
                  "color":"남색","category":"지갑","found_date":"2025-08-18","image_sha256":"%s"}]
                """.formatted(hash);
        importer.importFile(Files.writeString(path, row));
        var card = createReviewedCard(upload.imageId());
        var id = await().atMost(java.time.Duration.ofSeconds(65)).until(
                () -> result(get("/api/v1/search-cards/{id}/candidates", card.getId()), CandidateListResDTO.class),
                list -> list.totalElements() == 1).content().getFirst().candidateId();
        var detail = result(get("/api/v1/candidates/{id}", id), CandidateDetailResDTO.class);
        assertThat(detail.scores().imageScore()).isGreaterThan(new java.math.BigDecimal("0.99"));
        assertThat(detail.scores().imageTextScore()).isNotNull();
        assertThat(detail.scores().textScore()).isPositive();
        assertThat(detail.scorePolicyVersion()).isEqualTo("ranking-photo-v1");
        assertThat(detail.policeItem().imageUrl()).isNull();
        assertThat(detail.reasons()).contains("두 사진에서 물건의 전체적인 모습이 비슷해요.");
        await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> assertSingleNotice(id));
        importer.importFile(Files.writeString(path, row.replace("\"" + hash + "\"", "null")));
        await().atMost(java.time.Duration.ofSeconds(65)).untilAsserted(() -> {
            var list = result(get("/api/v1/search-cards/{id}/candidates", card.getId()), CandidateListResDTO.class);
            assertThat(list.content()).hasSize(1);
            var updated = result(get("/api/v1/candidates/{id}", id), CandidateDetailResDTO.class);
            assertThat(updated.scores().imageScore()).isNull();
            assertThat(updated.scores().imageTextScore()).isNotNull();
            assertThat(updated.scores().textScore()).isPositive();
            assertSingleNotice(id);
        });
    }

    @Test
    void rankAndReadCandidates() throws Exception {
        item("TEST-1", "분홍 우산", "우산", "분홍", "긴 손잡이");
        var wallet = item("TEST-2", "카드 지갑", "지갑 > 카드지갑", "남색", "앞쪽의 은빛 로고와 모서리 흠집");
        item("TEST-3", "갈색 반지갑", "지갑 > 남성용 지갑", "갈색", "가죽 장식");
        var card = createReviewedCard();

        // No direct AI or candidate writes here: the real post-commit worker must do both.
        await().atMost(java.time.Duration.ofSeconds(65)).untilAsserted(() -> {
            var detail = result(get("/api/v1/search-cards/{id}", card.getId()), SearchCardDetailResDTO.class);
            assertThat(detail.candidateCount()).isEqualTo(2);
        });
        var list = result(get("/api/v1/search-cards/{id}/candidates", card.getId()), CandidateListResDTO.class);
        assertThat(list.totalElements()).isEqualTo(2);
        var first = list.content().getFirst();
        assertThat(first.rank()).isEqualTo(1L);
        assertThat(first.itemName()).isEqualTo(wallet.getItemName());
        assertThat(first.totalScore()).isPositive().isLessThanOrEqualTo(java.math.BigDecimal.valueOf(100));
        var detail = result(get("/api/v1/candidates/{id}", first.candidateId()), CandidateDetailResDTO.class);
        assertThat(detail.policeItem().policeManagementNo()).isEqualTo(wallet.getManagementNo());
        assertThat(detail.scores().imageScore()).isNull();
        assertThat(detail.scores().locationScore()).isNull();
        assertThat(detail.scores().textScore()).isPositive();
        assertThat(detail.reasons()).contains("대표 색상이 일치해요.");
        assertSingleNotice(first.candidateId());
    }

    @Test
    void receivesLaterPoliceItemAndItsCorrectionWithoutEditingTheCard(@TempDir Path dir) throws Exception {
        var card = createReviewedCard();
        var path = dir.resolve("police_items.json");
        String snapshot = """
                [{"source":"POLICE","atc_id":"TEST-LATE","found_sequence":"1",
                  "item_name":"남색 지갑","color":"남색","category":"지갑","found_date":"2025-08-18"}]
                """;
        importer.importFile(Files.writeString(path, snapshot));
        var candidate = await().atMost(java.time.Duration.ofSeconds(65)).until(
                () -> result(get("/api/v1/search-cards/{id}/candidates", card.getId()), CandidateListResDTO.class),
                list -> list.totalElements() == 1).content().getFirst();
        assertThat(candidate.itemName()).isEqualTo("남색 지갑");
        await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> assertSingleNotice(candidate.candidateId()));
        importer.importFile(Files.writeString(path, snapshot.replace("남색 지갑", "남색 카드지갑")));
        await().atMost(java.time.Duration.ofSeconds(65)).untilAsserted(() -> {
            var list = result(get("/api/v1/search-cards/{id}/candidates", card.getId()), CandidateListResDTO.class);
            assertThat(list.content()).singleElement().satisfies(row -> {
                assertThat(row.candidateId()).isEqualTo(candidate.candidateId());
                assertThat(row.itemName()).isEqualTo("남색 카드지갑");
                assertThat(row.totalScore()).isPositive();
            });
        });
        var detail = result(get("/api/v1/candidates/{id}", candidate.candidateId()), CandidateDetailResDTO.class);
        assertThat(detail.policeItem().policeManagementNo()).isEqualTo("TEST-LATE");
        assertThat(detail.scores().textScore()).isPositive();
        assertThat(detail.reasons()).contains("물품명이 같아요.");
        assertSingleNotice(candidate.candidateId());
    }

    private void assertSingleNotice(Long id) throws Exception {
        var list = result(get("/api/v1/notifications"), NotificationListResDTO.class);
        assertThat(list.content()).singleElement().satisfies(row -> {
            assertThat(row.type()).isEqualTo(NotificationType.NEW_CANDIDATE);
            assertThat(row.referenceId()).isEqualTo(id);
            assertThat(row.isRead()).isFalse();
        });
    }

    private PoliceItem item(String number, String name, String category, String color, String description) {
        var details = new PoliceItemDetails(name, category, color, description, LocalDate.of(2025, 8, 18),
                null, "테스트 보관소", null, null);
        return items.saveAndFlush(PoliceItem.create(PoliceItemSource.POLICE, number, 1, details, LocalDateTime.now()));
    }

    private <T> T result(AbstractMockHttpServletRequestBuilder<?> request, Class<T> type) throws Exception {
        var response = mvc.perform(request.with(jwt().jwt(j -> j.subject(ownerId.toString()).claim("tokenType", "access"))))
                .andExpect(status().isOk()).andReturn().getResponse();
        return mapper.treeToValue(mapper.readTree(response.getContentAsByteArray()).required("result"), type);
    }

}
