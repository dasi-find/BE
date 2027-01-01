package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import com.dasifind.backend.domain.searchcard.image.model.SearchCardImageType;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.image.service.ImageFormatDetector;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorage;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.dasifind.backend.domain.searchcard.image.model.SearchCardImageType.ACTUAL;
import static com.dasifind.backend.domain.searchcard.image.model.SearchCardImageType.REFERENCE;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RankingPhotosTest {
    private final SearchCardImageRepository images = mock();
    private final ImageStorage storage = mock();
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final byte[] jpeg = {(byte) 255, (byte) 216, (byte) 255, 1};
    @TempDir Path folder;

    @Test
    void onlyTheOwnersActualImageAndVerifiedJpegAreSentAsFlatFields() throws Exception {
        var photos = photos();
        SearchCard card = mock();
        when(card.getId()).thenReturn(7L);
        when(card.getUserId()).thenReturn(4L);
        when(card.getAnalysisId()).thenReturn(1L);
        when(card.isPhotoAnalysisConsent()).thenReturn(true);
        when(images.canComparePhoto(eq(4L), eq(1L), any())).thenReturn(true);
        var attached = List.of(
                image(1, 9, 7, ACTUAL), image(2, 4, 3, ACTUAL), image(3, 4, 7, REFERENCE),
                image(4, 4, 7, ACTUAL), image(5, 4, 7, ACTUAL));
        when(images.findAllBySearchCardIdOrderByIdAsc(7L)).thenReturn(attached);
        PoliceItem item = mock();
        when(item.getId()).thenReturn(10L);
        String hash = hash(jpeg);
        when(item.getImageSha256()).thenReturn(hash);
        Files.write(folder.resolve(hash + ".jpg"), jpeg);
        when(storage.read("private/4", 10485760)).thenReturn(jpeg);
        var sources = photos.snapshot(card, List.of(item));
        verifyNoInteractions(storage);
        var payload = photos.load(request(sources));
        verify(storage).read("private/4", 10485760);
        verifyNoMoreInteractions(storage);
        String json = mapper.writeValueAsString(payload);
        assertThat(json).doesNotContain("private", hash, "fields", "sources", folder.toString());
        var root = mapper.readTree(json);
        var search = root.required("search");
        var found = root.required("candidates").required(0);
        assertThat(search.required("searchId").asString()).isEqualTo("7-1");
        assertThat(found.required("itemId").asString()).isEqualTo("10");
        for (var row : List.of(search, found)) {
            assertThat(row.required("imageBase64").asString()).isEqualTo(Base64.getEncoder().encodeToString(jpeg));
            assertThat(row.required("visualText").asString()).contains("지갑");
        }
        var response = response(BigDecimal.ONE, BigDecimal.ONE);
        payload.validate(response);
        assertThat(Assessment.of(response.topCandidates().getFirst()).policy()).isEqualTo("ranking-photo-v1");
    }

    @Test
    void nonConsentingCardKeepsPublicPhotoComparisonWithoutAccessingPrivatePhotos() throws Exception {
        var photos = photos();
        SearchCard card = mock();
        PoliceItem found = mock();
        String hash = hash(jpeg);
        when(found.getId()).thenReturn(10L);
        when(found.getImageSha256()).thenReturn(hash);
        Files.write(folder.resolve(hash + ".jpg"), jpeg);
        var payload = photos.load(request(photos.snapshot(card, List.of(found))));
        verifyNoInteractions(images, storage);
        assertThat(payload.search().imageBase64()).isNull();
        assertThat(payload.candidates().getFirst().imageBase64()).containsExactly(jpeg);
        assertThat(payload.search().visualText()).isNotBlank();
        assertThatThrownBy(() -> payload.validate(response(BigDecimal.ONE, null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void revokedOrReplacedCardPhotoCannotLeaveDuringRanking() {
        var photos = photos();
        when(images.canComparePhoto(eq(4L), eq(1L), any())).thenReturn(false, true, false);
        var request = request(sources("missing"));
        assertThat(photos.load(request).search().imageBase64()).isNull();
        verifyNoInteractions(storage);
        when(storage.read("private", 10485760)).thenReturn(jpeg);
        assertThat(photos.load(request).search().imageBase64()).isNull();
        verify(storage).read("private", 10485760);
    }

    @Test
    void disabledByDefaultAndRejectsUnexpectedImageScores() {
        var photos = new RankingPhotos(images, storage, new ImageFormatDetector(), " ");
        var payload = photos.load(request(photos.snapshot(mock(), List.of(mock(PoliceItem.class)))));
        verifyNoInteractions(images, storage);
        assertThat(mapper.writeValueAsString(payload)).doesNotContain("imageBase64", "visualText");
        payload.validate(response(null, null));
        assertThatThrownBy(() -> payload.validate(response(BigDecimal.ONE, null))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payload.validate(response(null, BigDecimal.ONE))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unreadableCardFallsBackToPhotoAgainstDescriptionOnly() throws Exception {
        var hash = hash(jpeg);
        Files.write(folder.resolve(hash + ".jpg"), jpeg);
        when(images.canComparePhoto(eq(4L), eq(1L), any())).thenReturn(true);
        when(storage.read(anyString(), anyInt())).thenThrow(new ImageStorageException("unavailable", null));
        var payload = photos().load(request(sources(hash)));
        assertThat(payload.search().imageBase64()).isNull();
        assertThat(payload.search().visualText()).isNotBlank();
        assertThat(payload.candidates().getFirst().imageBase64()).containsExactly(jpeg);
        payload.validate(response(null, BigDecimal.ONE));
        assertThatThrownBy(() -> payload.validate(response(BigDecimal.ONE, null))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ignoresChangedMissingOversizedAndLinkedFilesAndTruncatedUpload() throws Exception {
        when(images.canComparePhoto(eq(4L), eq(1L), any())).thenReturn(true);
        when(storage.read(anyString(), anyInt())).thenReturn(new byte[]{1});
        var hash = hash(jpeg);
        var file = folder.resolve(hash + ".jpg");
        assertTextOnly(hash);
        Files.write(file, new byte[]{(byte) 255, (byte) 216, (byte) 255, 2});
        assertTextOnly(hash);
        Files.delete(file);
        Files.createSymbolicLink(file, Files.write(folder.resolve("other.jpg"), jpeg));
        assertTextOnly(hash);
        byte[] large = java.util.Arrays.copyOf(jpeg, 262145);
        Files.write(folder.resolve(hash(large) + ".jpg"), large);
        assertTextOnly(hash(large));
        assertTextOnly("../other");
    }

    private void assertTextOnly(String hash) {
        var payload = photos().load(request(sources(hash)));
        assertThat(mapper.writeValueAsString(payload)).doesNotContain("imageBase64", "visualText");
    }

    private RankingPhotos photos() {
        return new RankingPhotos(images, storage, new ImageFormatDetector(), folder.toString());
    }

    private RankingPhotos.Sources sources(String hash) {
        return new RankingPhotos.Sources(new RankingPhotos.CardPhoto(4L, 1L, "private", jpeg.length, "image/jpeg"),
                Map.of("10", hash));
    }

    private RankingClient.Request request(RankingPhotos.Sources sources) {
        var search = new RankingClient.Search("7-1", "지갑", null, "지갑", Map.of("color", List.of("남색")), null);
        var found = new RankingClient.Found("10", "남색 지갑", null, "지갑", Map.of(), null);
        return new RankingClient.Request(search, List.of(found), 1, 1, sources);
    }

    private RankingClient.Response response(BigDecimal image, BigDecimal cross) {
        var scores = new RankingClient.Scores(image, BigDecimal.ONE, cross, null, null, null);
        return new RankingClient.Response("7-1", "test", List.of(new RankingClient.Ranked("10", BigDecimal.ONE, scores)));
    }

    private SearchCardImage image(long id, long owner, long card, SearchCardImageType type) {
        SearchCardImage image = mock();
        when(image.getId()).thenReturn(id);
        when(image.getSearchCardId()).thenReturn(card);
        when(image.getUserId()).thenReturn(owner);
        when(image.getImageType()).thenReturn(type);
        when(image.getStorageKey()).thenReturn("private/" + id);
        when(image.getContentType()).thenReturn("image/jpeg");
        when(image.getFileSize()).thenReturn((long) jpeg.length);
        return image;
    }

    private String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
