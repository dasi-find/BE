package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.searchcard.analysis.config.AiAnalysisProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Minimal text-only subset of the AI ranking contract. No addresses, image URLs or file paths. */
@Component
class RankingClient {
    record Search(String searchId, String title, String description, String category,
                  Map<String, Object> attributes, LocalDateTime lostAt) {}
    record Found(String itemId, String title, String description, String category,
                 Map<String, Object> attributes, LocalDateTime foundAt) {}
    record Request(Search search, List<Found> candidates, int topK, int responseLimit) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Response(String searchId, String modelVersion, List<Ranked> topCandidates) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Ranked(String itemId, BigDecimal finalScore, Scores scores) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Scores(BigDecimal image, BigDecimal text, BigDecimal imageText, BigDecimal attribute,
                  BigDecimal date, BigDecimal location) {}

    private final RestClient http;
    private final AiAnalysisProperties properties;

    RankingClient(RestClient aiAnalysisRestClient, AiAnalysisProperties properties) {
        this.http = aiAnalysisRestClient;
        this.properties = properties;
    }

    Response rank(Request request) {
        return http.post().uri(properties.rankingEndpoint()).body(request).retrieve().body(Response.class);
    }
}
