package com.dasifind.backend.domain.searchcard.analysis;

import com.dasifind.backend.domain.searchcard.analysis.dto.response.SearchCardAnalysisResDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardCreateResDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardDetailResDTO;
import com.dasifind.backend.domain.searchcard.dto.response.SearchCardUpdateResDTO;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.dasifind.backend.domain.searchcard.model.MatchingStatus.QUEUED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "app.ai.analysis.base-url=",
        "spring.datasource.url=jdbc:h2:mem:refind_manual;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class ManualAnalysisIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void AI_서비스가_중단되어도_직접_입력한_내용으로_등록하고_수정한다() throws Exception {
        var owner = users.saveAndFlush(User.create("manual@example.com", "encoded", "테스트", false));
        var auth = jwt().jwt(token -> token.subject(owner.getId().toString()).claim("tokenType", "access"));
        var draft = mapper.createObjectNode();
        draft.put("category", "WALLET").put("itemName", "카드지갑").put("brand", " ")
                .put("featureDescription", "가죽 지갑 앞면에 은색 로고").put("lostDate", "2025-08-17");
        draft.putArray("color").add("남색");
        draft.putArray("imageIds");
        draft.putObject("lostLocation").put("placeName", "판교역").put("address", "경기도 성남시 분당구")
                .put("latitude", 37.3947).put("longitude", 127.1112);

        mvc.perform(post("/api/v1/search-card-analyses").with(auth).contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(draft)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AI5031"));

        var first = result(post("/api/v1/search-card-analyses/manual").with(auth).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(draft)), SearchCardAnalysisResDTO.class);
        assertThat(first.photoAnalysisConsentSupported()).isTrue();
        assertThat(first.modelVersion()).isEqualTo("manual-v1");
        assertThat(first.materials()).isEmpty();
        assertThat(first.ocrText()).isNull();
        assertThat(first.brand()).isNull();
        assertThat(first.features()).containsExactly("가죽 지갑 앞면에 은색 로고");
        assertThat(result(get("/api/v1/search-card-analyses/{id}", first.analysisId()).with(auth),
                SearchCardAnalysisResDTO.class)).isEqualTo(first);

        var registration = draft.deepCopy().put("analysisId", first.analysisId()).put("material", "가죽");
        var created = result(post("/api/v1/search-cards").with(auth).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(registration)), SearchCardCreateResDTO.class);

        String description = "가".repeat(499) + "🔵" + "나".repeat(1499);
        draft.put("featureDescription", description);
        var edited = result(post("/api/v1/search-card-analyses/manual").with(auth).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(draft)), SearchCardAnalysisResDTO.class);
        assertThat(edited.analysisId()).isNotEqualTo(first.analysisId());
        assertThat(edited.features()).allSatisfy(feature -> assertThat(feature).hasSizeLessThanOrEqualTo(500));
        assertThat(String.join("", edited.features())).isEqualTo(description);

        draft.put("expectedAnalysisId", first.analysisId()).put("analysisId", edited.analysisId())
                .put("itemName", "남색 카드지갑");
        var updated = result(patch("/api/v1/search-cards/{id}", created.searchCardId()).with(auth)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(draft)), SearchCardUpdateResDTO.class);
        var detail = result(get("/api/v1/search-cards/{id}", created.searchCardId()).with(auth), SearchCardDetailResDTO.class);
        assertThat(created.matchingStatus()).isEqualTo(QUEUED);
        assertThat(updated.matchingStatus()).isEqualTo(QUEUED);
        assertThat(updated.rematchScheduled()).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from matching_task where search_card_id=? and analysis_id=?",
                Integer.class, created.searchCardId(), edited.analysisId())).isOne();
        mvc.perform(get("/api/v1/search-cards/{id}/candidates", created.searchCardId()).with(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.matchingStatus").value("QUEUED"));
        assertThat(detail.photoAnalysisConsent()).isFalse();
        assertThat(detail.analysis().analysisId()).isEqualTo(edited.analysisId());
        // The stale write must fail before even looking up the already discarded first analysis.
        draft.put("analysisId", first.analysisId());
        mvc.perform(patch("/api/v1/search-cards/{id}", created.searchCardId()).with(auth)
                        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(draft)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COMMON4091"));
        assertThat(detail.matchingStatus()).isEqualTo(QUEUED);
        mvc.perform(get("/api/v1/home").with(auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.activeSearchCards[0].matchingStatus").value("QUEUED"));
        mvc.perform(get("/api/v1/search-cards").with(auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.content[0].matchingStatus").value("QUEUED"));
        assertThat(detail.itemName()).isEqualTo("남색 카드지갑");
        assertThat(detail.analysis().modelVersion()).isEqualTo("manual-v1");
        assertThat(String.join("", detail.analysis().features())).isEqualTo(description);
    }

    private <T> T result(AbstractMockHttpServletRequestBuilder<?> request, Class<T> type) throws Exception {
        var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
        return mapper.treeToValue(mapper.readTree(response.getContentAsByteArray()).required("result"), type);
    }
}
