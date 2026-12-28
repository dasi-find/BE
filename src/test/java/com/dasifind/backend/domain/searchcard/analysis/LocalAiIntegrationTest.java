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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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

    private SearchCard createReviewedCard() throws Exception {
        var draft = mapper.createObjectNode();
        draft.put("category", "WALLET").put("itemName", "카드지갑")
                .put("featureDescription", "가죽 지갑 앞면에 은색 로고").put("lostDate", "2025-08-17");
        draft.putArray("color").add("파랑");
        draft.putArray("imageIds");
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
        return cards.findById(created.searchCardId()).orElseThrow();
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

    private <T> T result(MockHttpServletRequestBuilder request, Class<T> type) throws Exception {
        var response = mvc.perform(request.with(jwt().jwt(j -> j.subject(ownerId.toString()).claim("tokenType", "access"))))
                .andExpect(status().isOk()).andReturn().getResponse();
        return mapper.treeToValue(mapper.readTree(response.getContentAsByteArray()).required("result"), type);
    }

}
