package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.entity.CandidateEvidence;
import com.dasifind.backend.domain.candidate.entity.CandidateScores;
import com.dasifind.backend.domain.candidate.model.EvidenceType;
import com.dasifind.backend.domain.candidate.model.ScoreElement;
import com.dasifind.backend.domain.candidate.model.ScoreValues;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

record Assessment(CandidateScores scores, BigDecimal total, BigDecimal coverage) {
    static final String POLICY = "ranking-text-v1";
    static final String PHOTO_POLICY = "ranking-photo-v1";

    String policy() {
        return scores.getImageScore() != null || scores.getImageTextScore() != null ? PHOTO_POLICY : POLICY;
    }

    static Assessment of(RankingClient.Ranked ranked) {
        var raw = ranked.scores();
        if (raw == null || raw.location() != null) {
            throw new IllegalArgumentException("Scores without corresponding inputs");
        }
        var scores = CandidateScores.of(raw.image(), raw.text(), raw.imageText(), raw.attribute(), raw.date(), null);
        var elements = ScoreElement.values();
        long count = Arrays.stream(elements).filter(element -> scores.valueOf(element) != null).count();
        if (count == 0) return new Assessment(scores, null, BigDecimal.ZERO);
        if (ranked.finalScore() == null) throw new IllegalArgumentException("Missing final score");
        var total = ScoreValues.unit(ranked.finalScore()).movePointRight(2);
        var coverage = BigDecimal.valueOf(count).divide(BigDecimal.valueOf(elements.length), 6, RoundingMode.HALF_UP);
        return new Assessment(scores, total, coverage);
    }

    List<CandidateEvidence> evidence(SearchCard card, PoliceItem item) {
        var reasons = new ArrayList<CandidateEvidence>();
        if (scores.getImageScore() != null && scores.getImageScore().compareTo(new BigDecimal("0.75")) >= 0) {
            reasons.add(CandidateEvidence.of(EvidenceType.MATCH, ScoreElement.IMAGE,
                    "두 사진에서 물건의 전체적인 모습이 비슷해요."));
        }
        if (scores.getAttributeScore() != null) {
            var color = MatchingInputs.color(item.getColor());
            if (color != null && card.getColors().stream().map(MatchingInputs::color).anyMatch(color::equals)) {
                reasons.add(CandidateEvidence.of(EvidenceType.MATCH, ScoreElement.ATTRIBUTE, "대표 색상이 일치해요."));
            }
            var family = MatchingInputs.category(card.getCategory());
            if (family != null && family.equals(MatchingInputs.category(item.getCategory()))) {
                reasons.add(CandidateEvidence.of(EvidenceType.MATCH, ScoreElement.ATTRIBUTE, "물품 분류가 같아요."));
            }
        }
        if (scores.getTextScore() != null && card.getItemName().replace(" ", "")
                .equalsIgnoreCase(item.getItemName().replace(" ", ""))) {
            reasons.add(CandidateEvidence.of(EvidenceType.MATCH, ScoreElement.TEXT, "물품명이 같아요."));
        }
        if (scores.getDateScore() != null && item.getFoundDate() != null) {
            if (item.getFoundDate().equals(card.getLostDate())) {
                reasons.add(CandidateEvidence.of(EvidenceType.MATCH, ScoreElement.DATE, "분실일과 습득일이 같아요."));
            } else if (item.getFoundDate().isBefore(card.getLostDate())) {
                reasons.add(CandidateEvidence.of(EvidenceType.CONFLICT, ScoreElement.DATE, "습득일이 분실일보다 앞서요."));
            }
        }
        return reasons;
    }
}
