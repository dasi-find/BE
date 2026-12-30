package com.dasifind.backend.domain.policeitem.importer;

import com.dasifind.backend.domain.policeitem.importer.PoliceItemImporter.ImportResult;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:refind_import;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE")
@ActiveProfiles("test")
class PoliceItemImporterIntegrationTest {
    private static final String ROW = """
            {"source":"POLICE","source_id":"00abc-01","atc_id":"00abc","found_sequence":"01",
             "item_name":"  카드지갑  ","category":"지갑 > 기타지갑","color":"  ","found_date":"2026-08-18",
             "title":"제목","image_url":"https://example.com/unreviewed","has_real_image":true,
             "storage_place":"테스트 보관기관"}
            """;

    @TempDir Path folder;
    @Autowired PoliceItemImporter importer;
    @Autowired CandidateSelection candidates;
    @Autowired PoliceItemImportRunner runner;
    @Autowired PoliceItemRepository items;

    @AfterEach
    void clearTestItems() {
        items.deleteAllInBatch();
    }

    @Test
    void importsOnlyFromAnExplicitFileAndKeepsListingFieldsSeparate() throws IOException {
        Path file = write("[" + ROW + "]");
        runner.run(new DefaultApplicationArguments());
        assertThat(items.count()).isZero();
        runner.run(new DefaultApplicationArguments("--refind.police-items-file=" + file));
        var item = items.findBySourceAndManagementNoAndItemSequence(PoliceItemSource.POLICE, "00abc", 1).orElseThrow();
        assertThat(item.getItemName()).isEqualTo("카드지갑");
        assertThat(item.getCategory()).isEqualTo("지갑 > 기타지갑");
        assertThat(item.getColor()).isNull();
        assertThat(item.getFoundDate()).isEqualTo(LocalDate.of(2026, 8, 18));
        assertThat(item.getStoragePlace()).isEqualTo("테스트 보관기관");
        assertThat(item.getFoundPlace()).isNull();
        assertThat(item.getImageUrl()).isNull();
        assertThat(item.getOriginalUrl()).isNull();
        assertThat(item.getDescription()).isNull();
    }

    @Test
    void tracksPhotoVersionsWithoutAcceptingPathsOrPublishingTheImage() throws IOException {
        String hash = "ab".repeat(32);
        String withPhoto = ROW.replace("\"image_url\"", "\"image_sha256\":\"" + hash + "\",\"image_url\"");
        importer.importFile(write("[" + withPhoto + "]"));
        var item = items.findAll().getFirst();
        assertThat(item.getImageSha256()).isEqualTo(hash);
        assertThat(item.getImageUrl()).isNull();
        assertThat(importer.importFile(write("[" + ROW + "]"))).isEqualTo(new ImportResult(0, 0, 1));
        assertThat(importer.importFile(write("[" + withPhoto + "]"))).isEqualTo(new ImportResult(0, 0, 1));
        assertThat(items.findById(item.getId()).orElseThrow().getImageSha256()).isEqualTo(hash);
        for (String invalid : java.util.List.of("../outside.jpg", hash.toUpperCase(), " ", "0".repeat(63))) {
            assertThatThrownBy(() -> importer.importFile(write("[" + withPhoto.replace(hash, invalid) + "]")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("outside.jpg");
        }
        var other = withPhoto.replace(hash, "0".repeat(64));
        assertThatThrownBy(() -> importer.importFile(write("[" + withPhoto + "," + other + "]")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(importer.importFile(write("[" + other + "]"))).isEqualTo(new ImportResult(0, 1, 0));
        assertThat(importer.importFile(write("[" + withPhoto.replace("\"" + hash + "\"", "null") + "]")))
                .isEqualTo(new ImportResult(0, 1, 0));
        var updated = items.findById(item.getId()).orElseThrow();
        assertThat(updated.getImageSha256()).isNull();
        assertThat(updated.getVersion()).isEqualTo(item.getVersion() + 2);
    }

    @Test
    void idempotentRefreshPreservesIdentityAndOnlyVersionsRealChanges() throws IOException {
        String portal = ROW.replace("POLICE", "PORTAL_INSTITUTION");
        String other = ROW.replace("\"01\"", "\"02\"");
        Path data = write("[" + String.join(",", ROW, portal, other, ROW) + "]");
        assertThat(importer.importFile(data)).isEqualTo(new ImportResult(3, 0, 1));
        var before = items.findBySourceAndManagementNoAndItemSequence(PoliceItemSource.POLICE, "00abc", 1).orElseThrow();
        assertThat(items.findBySourceAndManagementNoAndItemSequence(PoliceItemSource.PORTAL, "00abc", 1)).isPresent();
        var diagnosticChange = ROW.replace("제목", "다른 제목").replace("unreviewed", "ignored");
        assertThat(importer.importFile(write("[" + diagnosticChange + "]"))).isEqualTo(new ImportResult(0, 0, 1));
        var unchanged = items.findById(before.getId()).orElseThrow();
        assertThat(unchanged.getUpdatedAt()).isEqualTo(before.getUpdatedAt());
        assertThat(unchanged.getVersion()).isEqualTo(before.getVersion());
        String corrected = ROW.replace("카드지갑", "수정한 지갑");
        assertThat(importer.importFile(write("[" + corrected + "]"))).isEqualTo(new ImportResult(0, 1, 0));
        var changed = items.findById(before.getId()).orElseThrow();
        assertThat(changed.getVersion()).isEqualTo(before.getVersion() + 1);
        assertThat(changed.getItemName()).isEqualTo("수정한 지갑");
        assertThat(items.count()).isEqualTo(3);
    }

    @Test
    void conflictingDuplicateAfterAFlushedBatchRollsBackInsertsAndUpdates() throws IOException {
        importer.importFile(write("[" + ROW + "]"));
        String rows = IntStream.range(1, 251)
                .mapToObj(i -> ROW.replace("00abc", "fixture" + i)).collect(Collectors.joining(","));
        Path data = write("[" + ROW.replace("카드지갑", "변경") + "," + rows + "," + ROW + "]");
        assertThatThrownBy(() -> importer.importFile(data)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("row 252");
        assertThat(items.findAll()).singleElement().satisfies(item -> {
            assertThat(item.getItemName()).isEqualTo("카드지갑");
            assertThat(item.getVersion()).isZero();
        });
    }

    @Test
    void invalidKeysValuesAndMalformedFilesNeverLeakRawRecords() throws IOException {
        for (String bad : new String[]{
                ROW.replace("POLICE", "UNKNOWN"), ROW.replace("00abc", ""),
                ROW.replace("00abc", "00 abc"),
                ROW.replace("\"01\"", "\"0\""), ROW.replace("\"01\"", "1"),
                ROW.replace("\"01\"", "\"1a\""), ROW.replace("\"01\"", "\"2147483648\""),
                ROW.replace("카드지갑", ""), ROW.replace("카드지갑", "x".repeat(201)),
                ROW.replace("2026-08-18", "2026-02-30"), "null", "{", "bad_json"
        }) {
            Path file = write("[" + ROW + "," + bad + "]");
            assertThatThrownBy(() -> importer.importFile(file)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("00abc").hasMessageNotContaining("카드지갑").hasNoCause();
        }
        Path trailing = write("[" + ROW + "] []");
        assertThatThrownBy(() -> importer.importFile(trailing)).isInstanceOf(IllegalArgumentException.class);
        assertThat(items.count()).isZero();
    }

    @Test
    void masksPhoneAndLongNumbersOnDisplayNamesButNotOnManagementKeys() throws IOException {
        String row = ROW.replace("00abc", "0012345678").replace("카드지갑", "지갑 010-0000-0000 123456");
        importer.importFile(write("[" + row + "]"));
        assertThat(items.findAll()).singleElement().satisfies(item -> {
            assertThat(item.getItemName()).isEqualTo("지갑 [PHONE] [NUMBER]");
            assertThat(item.getManagementNo()).isEqualTo("0012345678");
        });
    }

    @Test
    void watchingRequiresAFileOptionButAllowsTheFirstSnapshotToArriveLater() throws IOException {
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments("--refind.watch-police-items")))
                .isInstanceOf(IllegalArgumentException.class);
        var absent = folder.resolve("pending.json");
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments("--refind.police-items-file=" + absent)))
                .isInstanceOf(IllegalArgumentException.class);
        var active = new PoliceItemImportRunner(importer, candidates);
        try {
            active.run(new DefaultApplicationArguments("--refind.police-items-file=" + absent,
                    "--refind.watch-police-items"));
            assertThat(items.count()).isZero();
        } finally {
            active.close();
        }
    }

    @Test
    void appliesOnlyConfirmedEndsToExactKeysAndNeverReopensFromListings() throws IOException {
        var input = write("[" + ROW + "," + ROW.replace("POLICE", "PORTAL_INSTITUTION") + ","
                + ROW.replace("\"01\"", "\"2\"") + "]");
        var ended = folder.resolve("ended.json");
        var active = new PoliceItemImportRunner(importer, candidates);
        var key = "{\"source\":\"POLICE\",\"atc_id\":\"00abc\",\"found_sequence\":\"1\"}";
        try {
            active.run(new DefaultApplicationArguments("--refind.police-items-file=" + input,
                    "--refind.watch-police-items", "--refind.custody-ended-file=" + ended));
            var original = items.findBySourceAndManagementNoAndItemSequence(PoliceItemSource.POLICE,
                    "00abc", 1).orElseThrow();
            Files.delete(input);
            for (String invalid : new String[]{"[" + key + "]", "{\"custody_ended\":[" + key + ",{}]}",
                    "{\"custody_ended\":[" + key + "]} []", "{\"custody_ended\":[" + key + "," + key + "]}",
                    "{\"custody_ended\":[" + key.replace("00abc", " 00abc ") + "]}"}) {
                Files.writeString(ended, invalid);
                active.refresh();
                assertThat(items.findAll()).noneMatch(i -> i.isCustodyEnded());
            }
            var confirmation = "{\"custody_ended\":[" + key + "]}";
            Files.writeString(ended, confirmation);
            active.refresh();
            var closed = items.findById(original.getId()).orElseThrow();
            assertThat(closed.isCustodyEnded()).isTrue();
            assertThat(items.findAll()).filteredOn(i -> i.isCustodyEnded()).hasSize(1);
            assertThat(closed.getVersion()).isEqualTo(original.getVersion() + 1);
            Files.writeString(ended, confirmation + "\n");
            active.refresh();
            assertThat(items.findById(original.getId()).orElseThrow().getVersion()).isEqualTo(closed.getVersion());
            Files.writeString(ended, "{\"custody_ended\":[]}");
            Files.writeString(input, "[" + ROW.replace("카드지갑", "다시 등록된 지갑") + "]");
            active.refresh();
            assertThat(items.findById(original.getId()).orElseThrow().isCustodyEnded()).isTrue();
        } finally {
            active.close();
        }
    }

    @Test
    void appliesEndOnFirstImportWhenTheConfirmationArrivesBeforeTheItem() throws IOException {
        var ended = folder.resolve("ended.json");
        Files.writeString(ended, """
                {"custody_ended":[{"source":"POLICE","atc_id":"00abc","found_sequence":"1"}]}
                """);
        var input = folder.resolve("pending.json");
        var active = new PoliceItemImportRunner(importer, candidates);
        try {
            active.run(new DefaultApplicationArguments("--refind.police-items-file=" + input,
                    "--refind.watch-police-items", "--refind.custody-ended-file=" + ended));
            assertThat(items.count()).isZero();
            Files.writeString(input, "[" + ROW + "]");
            active.refresh();
            assertThat(items.findAll()).singleElement().satisfies(item -> assertThat(item.isCustodyEnded()).isTrue());
        } finally {
            active.close();
        }
    }

    @Test
    void retainsPreviouslyConfirmedKeysAcrossEmptyFilesAndConcurrentListingImports() throws IOException {
        var ended = folder.resolve("ended.json");
        Files.writeString(ended, """
                {"custody_ended":[{"source":"POLICE","atc_id":"00abc","found_sequence":"1"}]}
                """);
        var active = new PoliceItemImportRunner(importer, candidates);
        var input = folder.resolve("pending.json");
        try {
            active.run(new DefaultApplicationArguments("--refind.police-items-file=" + input,
                    "--refind.watch-police-items", "--refind.custody-ended-file=" + ended));
            importer.importFile(write("[" + ROW + "]"));
            Files.writeString(ended, "{\"custody_ended\":[]}");
            Files.writeString(input, "[" + ROW.replace("카드지갑", "지갑 수정") + "]");
            active.refresh();
            assertThat(items.findAll()).singleElement().satisfies(item -> {
                assertThat(item.isCustodyEnded()).isTrue();
                assertThat(item.getItemName()).isEqualTo("지갑 수정");
            });
        } finally {
            active.close();
        }
    }

    @Test
    void watchesOnlyAtomicReplacementsAndRecoversFromInvalidSnapshots() throws IOException {
        var active = new PoliceItemImportRunner(importer, candidates);
        try {
            var path = folder.resolve("published.json");
            active.run(new DefaultApplicationArguments("--refind.police-items-file=" + path,
                    "--refind.watch-police-items"));
            Files.move(write("[" + ROW + "]"), path, StandardCopyOption.ATOMIC_MOVE);
            active.refresh();
            var item = items.findAll().getFirst();
            assertThat(item.getItemName()).isEqualTo("카드지갑");
            Files.move(write("[" + ROW.replace("카드지갑", "실패") + ",{}]"), path, StandardCopyOption.ATOMIC_MOVE);
            active.refresh();
            assertThat(items.findAll().getFirst().getVersion()).isZero();
            Files.move(write("[" + ROW.replace("카드지갑", "동전지갑") + "]"), path, StandardCopyOption.ATOMIC_MOVE);
            active.refresh();
            active.refresh();
            assertThat(items.findAll()).singleElement().satisfies(updated -> {
                assertThat(updated.getId()).isEqualTo(item.getId());
                assertThat(updated.getItemName()).isEqualTo("동전지갑");
                assertThat(updated.getVersion()).isOne();
            });
        } finally {
            active.close();
        }
    }

    private Path write(String value) throws IOException {
        return Files.writeString(folder.resolve("items.json"), value);
    }
}
