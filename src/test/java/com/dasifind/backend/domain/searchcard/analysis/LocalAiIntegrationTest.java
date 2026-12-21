package com.dasifind.backend.domain.searchcard.analysis;

import com.dasifind.backend.domain.candidate.dto.response.CandidateDetailResDTO;
import com.dasifind.backend.domain.candidate.dto.response.CandidateListResDTO;
import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.entity.CandidateScores;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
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
@Transactional
class LocalAiIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired SearchCardRepository cards;
    @Autowired PoliceItemRepository items;
    @Autowired CandidateRepository candidates;
    @Autowired RestClient aiAnalysisRestClient;
    @Autowired EntityManager em;

    private Long ownerId;

    @BeforeEach
    void createOwner() {
        ownerId = users.saveAndFlush(User.create("local-ai@example.com", "encoded", "테스트", false)).getId();
    }

    @Test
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
        em.clear();
        assertThat(result(get("/api/v1/search-card-analyses/{id}", analysis.analysisId()),
                SearchCardAnalysisResDTO.class)).isEqualTo(analysis);

        draft.put("analysisId", analysis.analysisId()).put("itemName", "남색 카드지갑")
                .put("material", "인조가죽").put("featureDescription", "앞면에 은색 로고와 오른쪽 흠집");
        draft.putArray("color").add("남색");
        var created = result(post("/api/v1/search-cards").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(draft)), SearchCardCreateResDTO.class);
        em.flush();
        em.clear();
        return cards.findById(created.searchCardId()).orElseThrow();
    }

    @Test
    void rankAndReadCandidates() throws Exception {
        var card = createReviewedCard();
        var umbrella = item("TEST-1", "분홍 우산", "UMBRELLA", "분홍", "긴 손잡이");
        var wallet = item("TEST-2", "카드 지갑", "WALLET", "남색", "앞쪽의 은빛 로고와 모서리 흠집");
        var byId = Map.of(umbrella.getId().toString(), umbrella, wallet.getId().toString(), wallet);
        var request = new RankingRequest(
                new Search(card.getId().toString(), card.getStatus().name(), card.getCategory(),
                        card.getItemName(), card.getFeatureDescription(), Map.of("color", card.getColors())),
                List.of(Found.from(umbrella), Found.from(wallet)));
        var ranking = aiAnalysisRestClient.post().uri("http://127.0.0.1:18091/v1/rankings")
                .body(request).retrieve().body(RankingResponse.class);
        assertThat(ranking).isNotNull();
        assertThat(ranking.searchId()).isEqualTo(request.search().searchId());
        assertThat(ranking.topCandidates()).extracting(RankedItem::itemId)
                .containsExactly(wallet.getId().toString(), umbrella.getId().toString());

        // Test fixture only. Both supplied elements must be comparable. No production weights or policy.
        for (var ranked : ranking.topCandidates()) {
            var scores = ranked.scores();
            assertThat(scores.text()).isNotNull();
            assertThat(scores.attribute()).isNotNull();
            candidates.save(Candidate.create(card, byId.get(ranked.itemId()),
                    CandidateScores.of(null, scores.text(), null, scores.attribute(), null, null),
                    ranked.finalScore().movePointRight(2), BigDecimal.ONE, ranking.modelVersion(),
                    "text-rules-v1", "local-test-only", List.of(), LocalDateTime.now()));
        }
        em.flush();
        em.clear();
        var list = result(get("/api/v1/search-cards/{id}/candidates", card.getId()), CandidateListResDTO.class);
        assertThat(list.totalElements()).isEqualTo(2);
        var first = list.content().getFirst();
        assertThat(first.rank()).isEqualTo(1L);
        assertThat(first.itemName()).isEqualTo(wallet.getItemName());
        assertThat(first.totalScore()).isEqualByComparingTo(ranking.topCandidates().getFirst().finalScore()
                .movePointRight(2));
        var detail = result(get("/api/v1/candidates/{id}", first.candidateId()), CandidateDetailResDTO.class);
        assertThat(detail.policeItem().policeManagementNo()).isEqualTo(wallet.getManagementNo());
        assertThat(detail.scores().imageScore()).isNull();
        assertThat(detail.scores().textScore()).isEqualByComparingTo(ranking.topCandidates().getFirst().scores().text());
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

    private record RankingRequest(Search search, List<Found> candidates) {}
    private record Search(String searchId, String status, String category, String title, String description,
                          Map<String, List<String>> attributes) {}
    private record Found(String itemId, String category, String title, String description, Map<String, String> attributes) {
        static Found from(PoliceItem item) {
            return new Found(item.getId().toString(), item.getCategory(), item.getItemName(), item.getDescription(),
                    Map.of("color", item.getColor()));
        }
    }
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RankingResponse(String searchId, String modelVersion, List<RankedItem> topCandidates) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RankedItem(String itemId, BigDecimal finalScore, Scores scores) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Scores(BigDecimal text, BigDecimal attribute) {}
}
