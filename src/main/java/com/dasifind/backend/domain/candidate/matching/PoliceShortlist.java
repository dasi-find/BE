package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Predicate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** Reduce the model workload without requiring an exact category or region. */
@Repository
class PoliceShortlist {
    static final int LIMIT = 30;
    private final EntityManager em;

    PoliceShortlist(EntityManager em) {
        this.em = em;
    }

    record Updates(long afterItemId, LocalDateTime scanSince) {}

    List<PoliceItem> select(SearchCard card) {
        return select(card, null);
    }

    List<PoliceItem> select(SearchCard card, Updates updates) {
        var cb = em.getCriteriaBuilder();
        var query = cb.createQuery(PoliceItem.class);
        var item = query.from(PoliceItem.class);
        var name = cb.lower(cb.replace(item.get("itemName"), " ", ""));
        var category = cb.lower(cb.coalesce(item.<String>get("category"), ""));
        var description = cb.lower(cb.coalesce(item.<String>get("description"), ""));
        var colors = card.getColors().stream().map(MatchingInputs::color)
                .filter(java.util.Objects::nonNull).distinct().toList();
        var terms = Stream.of(card.getItemName(), card.getBrand())
                .filter(java.util.Objects::nonNull)
                .flatMap(value -> Stream.concat(Stream.of(value.replace(" ", "")),
                        Arrays.stream(value.split("[^\\p{L}\\p{N}]+"))))
                .map(value -> value.toLowerCase(Locale.ROOT))
                .filter(value -> value.length() >= 2 || value.matches("[가-힣]"))
                .filter(value -> !colors.contains(MatchingInputs.color(value)))
                .distinct().limit(8).toList();
        Predicate nameHit = cb.or(terms.stream().map(term -> cb.or(contains(name, term),
                        contains(category, term), contains(description, term))).toArray(Predicate[]::new));
        String family = MatchingInputs.category(card.getCategory());
        var families = family == null ? List.<String>of()
                : switch (family) {
                    case "전자기기" -> List.of("휴대폰", "휴대전화", "컴퓨터", "전자기기", "전자제품", "electronics");
                    case "지갑" -> List.of("지갑", "wallet");
                    case "가방" -> List.of("가방", "bag");
                    default -> List.of(family.toLowerCase(Locale.ROOT));
                };
        Predicate familyHit = cb.or(families.stream().map(term -> cb.or(contains(category, term),
                contains(name, term))).toArray(Predicate[]::new));
        // Exclude ended records before either query applies its batch limit.
        Predicate related = cb.and(cb.isFalse(item.get("custodyEnded")), cb.or(nameHit, familyHit));
        if (updates != null) {
            // Keyset pagination keeps later records reachable even if a result has no usable score.
            var current = query.subquery(Long.class);
            var candidate = current.from(Candidate.class);
            current.select(candidate.get("id")).where(
                    cb.equal(candidate.get("searchCard"), card),
                    cb.equal(candidate.get("policeItem"), item),
                    cb.equal(candidate.get("assessedAnalysisId"), card.getAnalysisId()),
                    cb.equal(candidate.get("assessedPoliceItemVersion"), item.get("version")));
            // A card saved during import could not see any of the uncommitted batches.
            var since = updates.scanSince().isBefore(card.getUpdatedAt())
                    ? updates.scanSince() : card.getUpdatedAt();
            query.select(item).where(cb.greaterThan(item.get("id"), updates.afterItemId()),
                    cb.greaterThanOrEqualTo(item.get("updatedAt"), since),
                    related, cb.not(cb.exists(current))).orderBy(cb.asc(item.get("id")));
            return em.createQuery(query).setMaxResults(LIMIT).getResultList();
        }
        var color = cb.lower(cb.coalesce(item.<String>get("color"), ""));
        Predicate colorHit = cb.or(colors.stream().map(value -> contains(color, value)).toArray(Predicate[]::new));
        var date = item.<java.time.LocalDate>get("foundDate");
        // Date and color only prioritize records already related by name, brand or kind.
        query.select(item).where(related).orderBy(
                cb.desc(cb.<Integer>selectCase().when(cb.and(nameHit, familyHit), 2).when(nameHit, 1).otherwise(0)),
                cb.desc(cb.<Integer>selectCase().when(cb.greaterThanOrEqualTo(date, card.getLostDate()), 1).otherwise(0)),
                cb.desc(cb.<Integer>selectCase().when(colorHit, 1).otherwise(0)),
                cb.desc(date), cb.asc(item.get("id")));
        return em.createQuery(query).setMaxResults(LIMIT).getResultList();
    }

    private Predicate contains(Expression<String> field, String term) {
        String literal = term.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return em.getCriteriaBuilder().like(field, "%" + literal + "%", '!');
    }
}
