package com.dasifind.backend.domain.policeitem.importer;

import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.importer.FoundItemRow.Key;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import jakarta.persistence.EntityManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class PoliceItemImporter {
    private static final int BATCH_SIZE = 250;
    private final PoliceItemRepository items;
    private final EntityManager em;
    private final ObjectReader reader;
    private final ApplicationEventPublisher events;

    public PoliceItemImporter(PoliceItemRepository items, EntityManager em, ObjectMapper mapper,
                              ApplicationEventPublisher events) {
        this.events = events;
        this.items = items;
        this.em = em;
        this.reader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public record ImportResult(int inserted, int updated, int unchanged) {}

    record ImportedSnapshot(ImportResult counts, Set<Key> photoKeys) {}

    public record SnapshotImported(LocalDateTime startedAt) {}

    @Transactional
    public ImportResult importFile(Path path) {
        return importSnapshot(path, false, Set.of()).counts();
    }

    // The cumulative file is independent of the rolling list. Validate every key before changing any row.
    @Transactional
    Set<Key> importCustodyEnds(Path path) {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
            throw new IllegalArgumentException("Expected a local custody file");
        }
        JsonNode root;
        try (JsonParser parser = reader.createParser(path)) {
            root = reader.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(parser);
        }
        if (root == null || !root.isObject() || root.size() != 1 || !root.path("custody_ended").isArray()) {
            throw new IllegalArgumentException("Expected confirmed custody ends");
        }
        var ended = new HashSet<Key>();
        for (var row : root.get("custody_ended")) {
            var key = FoundItemRow.parseKey(row);
            if (row.size() != 3 || !key.number().equals(row.get("atc_id").stringValue())
                    || !key.dataSource().equals(row.get("source").stringValue())
                    || !row.get("found_sequence").stringValue().matches("[0-9]{1,10}") || !ended.add(key)) {
                throw new IllegalArgumentException("Invalid or duplicate custody key");
            }
        }
        var sources = ended.stream().map(Key::source).distinct().toList();
        var numbers = ended.stream().map(Key::number).distinct().toList();
        for (int i = 0; i < numbers.size(); i += BATCH_SIZE) {
            var batch = items.findBySourceInAndManagementNoInAndCustodyEndedFalse(sources,
                    numbers.subList(i, Math.min(numbers.size(), i + BATCH_SIZE)));
            for (var item : batch) {
                if (ended.contains(FoundItemRow.from(item).key())) item.endCustody();
            }
            items.flush();
        }
        return ended;
    }

    @Transactional
    ImportedSnapshot importSnapshot(Path path, boolean collectPhotoKeys, Set<Key> ended) {
        if (!Files.isRegularFile(path)) throw new IllegalArgumentException("Expected a local police item file");
        var startedAt = LocalDateTime.now();
        var seen = new HashSet<Key>();
        Set<Key> photoKeys = collectPhotoKeys ? new HashSet<>() : Set.of();
        var batch = new ArrayList<FoundItemRow>(BATCH_SIZE);
        var result = new ImportResult(0, 0, 0);
        int rowNumber = 0;
        try (JsonParser parser = reader.createParser(path)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) throw new IllegalArgumentException("Expected a JSON array");
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                rowNumber++;
                if (parser.currentToken() != JsonToken.START_OBJECT) throw invalidRow(rowNumber);
                try {
                    var json = reader.readTree(parser);
                    var row = FoundItemRow.parse(json);
                    batch.add(row);
                    if (collectPhotoKeys && json.path("has_real_image").isBoolean()
                            && json.get("has_real_image").booleanValue() && json.path("image_url").isString()
                            && !json.get("image_url").stringValue().isBlank()) {
                        photoKeys.add(row.key());
                    }
                } catch (JacksonException | IllegalArgumentException | DateTimeException invalid) {
                    throw invalidRow(rowNumber);
                }
                if (batch.size() == BATCH_SIZE) {
                    result = apply(batch, seen, result, ended);
                    batch.clear();
                }
            }
            if (parser.nextToken() != null) throw new IllegalArgumentException("Unexpected trailing JSON");
        } catch (JacksonException invalid) {
            // Jackson diagnostics may include the original record or a local file path.
            throw new IllegalArgumentException("Cannot read police item JSON near row " + (rowNumber + 1));
        }
        if (!batch.isEmpty()) result = apply(batch, seen, result, ended);
        // Replaying the same file can also recover a comparison interrupted by a restart.
        events.publishEvent(new SnapshotImported(startedAt));
        return new ImportedSnapshot(result, photoKeys);
    }

    private ImportResult apply(List<FoundItemRow> batch, Set<Key> seen, ImportResult previous, Set<Key> ended) {
        var numbers = batch.stream().map(row -> row.key().number()).distinct().toList();
        var sources = batch.stream().map(row -> row.key().source()).distinct().toList();
        var existing = new HashMap<Key, PoliceItem>();
        em.createQuery("select i from PoliceItem i where i.source in :sources and i.managementNo in :numbers", PoliceItem.class)
                .setParameter("sources", sources)
                .setParameter("numbers", numbers).getResultList()
                .forEach(item -> existing.put(FoundItemRow.from(item).key(), item));

        int inserted = previous.inserted(), updated = previous.updated(), unchanged = previous.unchanged();
        var now = LocalDateTime.now();
        for (FoundItemRow row : batch) {
            Key key = row.key();
            PoliceItem current = existing.get(key);
            row = row.resolvePhoto(current);
            boolean first = seen.add(key);
            if (current == null) {
                var item = PoliceItem.create(key.source(), key.number(), key.sequence(), row.details(null), now);
                item.linkPhoto(row.digest());
                existing.put(key, items.save(item));
                inserted++;
            } else if (row.equals(FoundItemRow.from(current))) {
                if (!current.isCustodyEnded() && ended.contains(key)) updated++;
                else unchanged++;
            } else if (!first) {
                throw new IllegalArgumentException("Conflicting duplicate police item at row "
                        + (inserted + updated + unchanged + 1));
            } else {
                current.updateDetails(row.details(current), now);
                current.linkPhoto(row.digest());
                updated++;
            }
            if (ended.contains(key)) existing.get(key).endCustody();
        }
        items.flush();
        existing.values().forEach(em::detach);
        return new ImportResult(inserted, updated, unchanged);
    }

    private static IllegalArgumentException invalidRow(int number) {
        return new IllegalArgumentException("Invalid police item at row " + number);
    }
}
