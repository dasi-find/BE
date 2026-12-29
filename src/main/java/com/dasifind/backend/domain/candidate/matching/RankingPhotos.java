package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import com.dasifind.backend.domain.searchcard.image.model.SearchCardImageType;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.image.service.ImageFormatDetector;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorage;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorageException;
import com.dasifind.backend.global.error.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

@Component
class RankingPhotos {
    private static final int CARD_LIMIT = 10 * 1024 * 1024;
    private static final int FOUND_LIMIT = 256 * 1024;
    private final SearchCardImageRepository images;
    private final ImageStorage storage;
    private final ImageFormatDetector formats;
    private final Path directory;

    RankingPhotos(SearchCardImageRepository images, ImageStorage storage, ImageFormatDetector formats,
                  @Value("${app.matching.photo-directory:}") String folder) {
        this.images = images;
        this.storage = storage;
        this.formats = formats;
        this.directory = folder.isBlank() ? null : Path.of(folder).toAbsolutePath().normalize();
    }

    record CardPhoto(String key, long size, String type) {
        @Override public String toString() { return "CardPhoto[redacted]"; }
    }
    record Sources(CardPhoto card, Map<String, String> hashes) {
        static final Sources NONE = new Sources(null, Map.of());
        @Override public String toString() { return "Sources[redacted]"; }
    }

    // Capture identifiers in the same transaction as the card and police record versions.
    Sources snapshot(SearchCard card, List<PoliceItem> items) {
        if (directory == null) return Sources.NONE;
        var photo = images.findAllBySearchCardIdOrderByIdAsc(card.getId()).stream()
                .filter(i -> card.getUserId().equals(i.getUserId()) && card.getId().equals(i.getSearchCardId()))
                .filter(i -> i.getFileSize() > 0 && i.getFileSize() <= CARD_LIMIT)
                .min(Comparator.comparing((SearchCardImage i) -> i.getImageType() != SearchCardImageType.ACTUAL)
                        .thenComparing(SearchCardImage::getId))
                .map(i -> new CardPhoto(i.getStorageKey(), i.getFileSize(), i.getContentType())).orElse(null);
        var hashes = new HashMap<String, String>();
        for (var item : items) {
            if (item.getImageSha256() != null) hashes.put(item.getId().toString(), item.getImageSha256());
        }
        return new Sources(photo, Map.copyOf(hashes));
    }

    // The HTTP client calls this only after the read transaction has ended.
    RankingClient.PhotoRequest load(RankingClient.Request request) {
        var sources = request.sources();
        var search = request.search();
        byte[] query = readCard(sources.card());
        var rows = request.candidates().stream().map(found -> {
            var bytes = readFound(sources.hashes().get(found.itemId()));
            String text = query == null ? null : visualText(found.attributes(), found.title(), found.description());
            return new RankingClient.PhotoItem<>(found, text, bytes);
        }).toList();
        String text = rows.stream().noneMatch(r -> r.imageBase64() != null)
                ? null : visualText(search.attributes(), search.title(), search.description());
        return new RankingClient.PhotoRequest(new RankingClient.PhotoItem<>(search, text, query),
                rows, request.topK(), request.responseLimit());
    }

    private String visualText(Map<String, Object> attributes, String title, String description) {
        var color = attributes.get("color");
        if (color instanceof List<?> colors) color = String.join(", ", colors.stream().map(Object::toString).toList());
        return Stream.of(color, title, attributes.get("material"), attributes.get("brand"), description)
                .filter(Objects::nonNull).map(Object::toString).map(String::strip).filter(s -> !s.isEmpty())
                .distinct().collect(java.util.stream.Collectors.joining(", "));
    }

    private byte[] readCard(CardPhoto photo) {
        if (photo == null || directory == null) return null;
        try {
            byte[] content = storage.read(photo.key(), CARD_LIMIT);
            if (content != null && content.length == photo.size()
                    && formats.detect(content).contentType().equals(photo.type())) return content;
        } catch (ImageStorageException | BusinessException unavailable) {
            // Never log private keys, photos or storage exceptions with object URLs.
        }
        return null;
    }

    private byte[] readFound(String hash) {
        if (directory == null || hash == null || !hash.matches("[0-9a-f]{64}")) return null;
        var path = directory.resolve(hash + ".jpg");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(FOUND_LIMIT + 1);
            if (bytes.length <= FOUND_LIMIT && "image/jpeg".equals(formats.detect(bytes).contentType())
                    && HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(hash)) {
                return bytes;
            }
        } catch (IOException | BusinessException unreadable) {
            // Keep the listing eligible for comparison when the optional file cannot be used.
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        return null;
    }
}
