package com.dasifind.backend.domain.policeitem.importer;

import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.policeitem.importer.FoundItemRow.Key;
import com.dasifind.backend.domain.searchcard.analysis.config.AiAnalysisProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

@Service
class PhotoSelection {
    private static final int PER_CARD = 5;
    private final CandidateRepository candidates;
    private final ObjectMapper mapper;
    private final boolean configured;

    PhotoSelection(CandidateRepository candidates, ObjectMapper mapper, AiAnalysisProperties ai,
                   @Value("${app.matching.photo-directory:}") String directory) {
        this.candidates = candidates;
        this.mapper = mapper;
        this.configured = ai.isConfigured() && !directory.isBlank();
    }

    Path destination(Path input, List<String> paths) throws IOException {
        if (!configured || paths.size() != 1 || paths.getFirst().isBlank()) {
            throw new IllegalArgumentException("Photo selection requires AI, a photo directory and one output path");
        }
        var target = Path.of(paths.getFirst()).toAbsolutePath().normalize();
        if (!target.toString().endsWith(".json") || target.equals(input.toAbsolutePath().normalize())
                || Files.isSymbolicLink(target)
                || (Files.exists(input) && Files.exists(target) && Files.isSameFile(input, target))) {
            throw new IllegalArgumentException("Supply a separate photo selection JSON file");
        }
        Files.createDirectories(target.getParent());
        validateOutput(target);
        return target;
    }

    // Protect other DATA files when the CLI was given a snapshot or cache path by mistake.
    void validateOutput(Path target) {
        if (!Files.exists(target)) return;
        if (Files.isRegularFile(target) && !Files.isSymbolicLink(target)) {
            var existing = mapper.readTree(target);
            if (existing != null && existing.isArray() && existing.valueStream().allMatch(row -> row.size() == 3
                    && row.has("source") && row.has("atc_id") && row.has("found_sequence"))) return;
        }
        throw new IllegalArgumentException("Expected a dedicated photo selection file");
    }

    @Transactional(readOnly = true)
    byte[] select(Set<Key> available) {
        // Within each rank preserve the DB order. Give every card a first pick before any second pick.
        var ranks = IntStream.range(0, PER_CARD).mapToObj(i -> new LinkedHashSet<Key>()).toList();
        var counts = new HashMap<Long, Integer>();
        if (!available.isEmpty()) {
            try (var rows = candidates.streamPhotoCandidates(LocalDateTime.now())) {
                rows.forEach(row -> {
                    int rank = counts.getOrDefault(row.getCardId(), 0);
                    if (rank >= PER_CARD) return;
                    var key = new Key(row.getSource(), row.getManagementNo(), row.getItemSequence());
                    if (available.contains(key)) {
                        ranks.get(rank).add(key);
                        counts.put(row.getCardId(), rank + 1);
                    }
                });
            }
        }
        // DATA only needs the public identity. Cached photos still occupy a slot.
        return mapper.writeValueAsBytes(ranks.stream().flatMap(Set::stream).distinct()
                .map(key -> Map.of("source", switch (key.source()) {
                    case POLICE -> "POLICE";
                    case PORTAL -> "PORTAL_INSTITUTION";
                }, "atc_id", key.number(), "found_sequence", Integer.toString(key.sequence())))
                .toList());
    }
}
