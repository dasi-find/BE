package com.dasifind.backend.domain.policeitem.importer;

import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.model.PoliceItemDetails;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.regex.Pattern;

/** Only fields owned by DATA's list collector. A listing title is not a detailed description. */
record FoundItemRow(Key key, String name, String category, String color, LocalDate date, String storage,
                    boolean ownsPhoto, String digest) {
    record Key(PoliceItemSource source, String number, int sequence) {
        String dataSource() {
            return switch (source) {
                case POLICE -> "POLICE";
                case PORTAL -> "PORTAL_INSTITUTION";
            };
        }
    }

    // Same display masking as DATA/collectors/police_api.py.
    private static final Pattern PHONE = Pattern.compile("01[016789][- ]?[0-9]{3,4}[- ]?[0-9]{4}");
    private static final Pattern LONG_NUMBER = Pattern.compile("[0-9]{6,}");

    static Key parseKey(JsonNode row) {
        PoliceItemSource source = switch (required(row, "source", 32)) {
            case "POLICE" -> PoliceItemSource.POLICE;
            case "PORTAL_INSTITUTION" -> PoliceItemSource.PORTAL;
            default -> throw new IllegalArgumentException("source");
        };
        String number = required(row, "atc_id", 100);
        if (number.chars().anyMatch(Character::isWhitespace)) throw new IllegalArgumentException("atc_id");
        String rawSequence = required(row, "found_sequence", 10);
        if (!rawSequence.matches("[0-9]+")) throw new IllegalArgumentException("found_sequence");
        int sequence = Integer.parseInt(rawSequence);
        if (sequence < 1) throw new IllegalArgumentException("found_sequence");
        return new Key(source, number, sequence);
    }

    static FoundItemRow parse(JsonNode row) {
        var key = parseKey(row);
        String name = required(row, "item_name", 200);
        name = LONG_NUMBER.matcher(PHONE.matcher(name).replaceAll("[PHONE]")).replaceAll("[NUMBER]");
        if (name.length() > 200) throw new IllegalArgumentException("item_name");
        String rawDate = optional(row, "found_date", 10);
        LocalDate date = rawDate == null ? null : LocalDate.parse(rawDate);
        if (date != null && date.getYear() < 1000) throw new IllegalArgumentException("found_date");
        JsonNode photo = row.get("image_sha256");
        String digest = null;
        if (photo != null && !photo.isNull()) {
            if (!photo.isString() || !photo.stringValue().matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("image_sha256");
            }
            digest = photo.stringValue();
        }
        return new FoundItemRow(key, name,
                optional(row, "category", 100), optional(row, "color", 100),
                date, optional(row, "storage_place", 200), photo != null, digest);
    }

    static FoundItemRow from(PoliceItem item) {
        return new FoundItemRow(new Key(item.getSource(), item.getManagementNo(), item.getItemSequence()),
                item.getItemName(), item.getCategory(), item.getColor(), item.getFoundDate(), item.getStoragePlace(),
                true, item.getImageSha256());
    }

    // Legacy snapshots have no authority over a separately imported photo.
    FoundItemRow resolvePhoto(PoliceItem current) {
        return ownsPhoto ? this : new FoundItemRow(key, name, category, color, date, storage, true,
                current == null ? null : current.getImageSha256());
    }

    PoliceItemDetails details(PoliceItem current) {
        // Do not import unreviewed URLs, infer a found location, or erase separately verified details.
        return new PoliceItemDetails(name, category, color, current == null ? null : current.getDescription(),
                date, current == null ? null : current.getFoundPlace(), storage,
                current == null ? null : current.getImageUrl(), current == null ? null : current.getOriginalUrl());
    }

    private static String required(JsonNode row, String field, int limit) {
        String value = optional(row, field, limit);
        if (value == null) throw new IllegalArgumentException(field);
        return value;
    }

    private static String optional(JsonNode row, String field, int limit) {
        JsonNode node = row.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isString()) throw new IllegalArgumentException(field);
        String value = node.stringValue().strip().replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        if (value.isEmpty()) return null;
        if (value.length() > limit || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field);
        }
        return value;
    }
}
