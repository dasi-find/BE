package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Translations for comparison only. Keep original police labels intact for display. */
final class MatchingInputs {
    private MatchingInputs() {}

    static String category(String raw) {
        if (raw == null) return null;
        String family = raw.split(">", 2)[0].strip();
        return switch (family.toUpperCase(Locale.ROOT)) {
            case "WALLET", "지갑" -> "지갑";
            case "BAG", "가방" -> "가방";
            case "ELECTRONICS", "전자기기", "전자제품", "컴퓨터", "휴대폰", "휴대전화" -> "전자기기";
            case "", "ETC", "기타", "기타물품", "미상", "불명" -> null;
            default -> family;
        };
    }

    static String color(String raw) {
        if (raw == null) return null;
        String name = raw.split("[(]", 2)[0].strip().toLowerCase(Locale.ROOT);
        return switch (name) {
            case "", "기타", "미상", "불명", "혼합색", "색상불명" -> null;
            case "black", "블랙", "검은색", "검정색", "검정" -> "검정";
            case "navy", "네이비", "남색", "곤색" -> "남색";
            case "blue", "블루", "파란색", "파랑" -> "파랑";
            case "white", "화이트", "흰색", "하양", "하얀색" -> "흰색";
            case "red", "레드", "빨강", "빨간색" -> "빨강";
            case "brown", "브라운", "갈색" -> "갈색";
            default -> name;
        };
    }

    static RankingClient.Search search(SearchCard card) {
        var attributes = new LinkedHashMap<String, Object>();
        List<String> colors = card.getColors().stream().map(MatchingInputs::color)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (!colors.isEmpty()) attributes.put("color", colors);
        if (card.getBrand() != null) attributes.put("brand", card.getBrand());
        if (card.getMaterial() != null) attributes.put("material", card.getMaterial());
        return new RankingClient.Search(card.getId() + "-" + card.getAnalysisId(), card.getItemName(),
                card.getFeatureDescription(), category(card.getCategory()), attributes, card.getLostDate().atStartOfDay());
    }

    static RankingClient.Found found(PoliceItem item) {
        var color = color(item.getColor());
        return new RankingClient.Found(item.getId().toString(), item.getItemName(), item.getDescription(),
                category(item.getCategory()), color == null ? Map.of() : Map.of("color", color),
                item.getFoundDate() == null ? null : item.getFoundDate().atStartOfDay());
    }
}
