package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.searchcard.analysis.config.AiAnalysisProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** The AI receives only comparison fields. Storage keys, URLs and local paths stay in BE. */
@Component
class RankingClient {
    record Search(String searchId, String title, String description, String category,
                  Map<String, Object> attributes, LocalDateTime lostAt) {}
    record Found(String itemId, String title, String description, String category,
                 Map<String, Object> attributes, LocalDateTime foundAt) {}
    record Request(Search search, List<Found> candidates, int topK, int responseLimit,
                   @JsonIgnore RankingPhotos.Sources sources) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PhotoItem<T>(@JsonUnwrapped T fields, String visualText, byte[] imageBase64) {}
    record PhotoRequest(PhotoItem<Search> search, List<PhotoItem<Found>> candidates, int topK, int responseLimit) {
        void validate(Response response) {
            if (response == null || response.topCandidates() == null) return;
            for (var ranked : response.topCandidates()) {
                var item = candidates.stream().filter(c -> c.fields().itemId().equals(ranked.itemId()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("Unexpected candidate"));
                var scores = ranked.scores();
                boolean queryPhoto = search.imageBase64() != null;
                boolean foundPhoto = item.imageBase64() != null;
                if (scores != null && ((scores.image() != null && !(queryPhoto && foundPhoto))
                        || (scores.imageText() != null && !(queryPhoto && item.visualText() != null
                        || foundPhoto && search.visualText() != null)))) {
                    throw new IllegalArgumentException("Photo score without matching input");
                }
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Response(String searchId, String modelVersion, List<Ranked> topCandidates) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Ranked(String itemId, BigDecimal finalScore, Scores scores) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Scores(BigDecimal image, BigDecimal text, BigDecimal imageText, BigDecimal attribute,
                  BigDecimal date, BigDecimal location) {}

    private final RestClient http;
    private final AiAnalysisProperties properties;
    private final RankingPhotos photos;

    RankingClient(RestClient aiAnalysisRestClient, AiAnalysisProperties properties, RankingPhotos photos) {
        this.http = aiAnalysisRestClient;
        this.properties = properties;
        this.photos = photos;
    }

    Response rank(Request request) {
        var payload = photos.load(request);
        var response = http.post().uri(properties.rankingEndpoint()).body(payload).retrieve().body(Response.class);
        payload.validate(response);
        return response;
    }
}
