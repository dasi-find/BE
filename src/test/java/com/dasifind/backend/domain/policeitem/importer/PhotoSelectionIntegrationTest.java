package com.dasifind.backend.domain.policeitem.importer;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.entity.CandidateScores;
import com.dasifind.backend.domain.candidate.model.CandidateFeedback;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.model.SearchCardCloseReason;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "app.ai.analysis.base-url=http://127.0.0.1:18091", "app.matching.photo-directory=images",
        "spring.datasource.url=jdbc:h2:mem:photo_selection;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE"
})
@ActiveProfiles("test")
@Transactional
class PhotoSelectionIntegrationTest {
    @Autowired PoliceItemImportRunner runner;
    @Autowired CandidateRepository candidates;
    @Autowired PoliceItemRepository items;
    @Autowired SearchCardRepository cards;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired UserRepository users;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @TempDir Path dir;

    @AfterEach
    void stop() {
        runner.close();
    }

    @Test
    void publishesOnlyPhotoKeysForCurrentCardsEvenWhenOnlyTheCardChanges() throws IOException {
        start(row("POLICE", "01"), row("PORTAL_INSTITUTION", "1"), row("POLICE", "2"));
        assertThat(selected()).hasContent("[]");
        var first = card(1);
        var second = card(1);
        var police = scored(first, PoliceItemSource.POLICE, 1, 92);
        scored(first, PoliceItemSource.PORTAL, 1, 88);
        scored(second, PoliceItemSource.POLICE, 1, 79);
        scored(second, PoliceItemSource.POLICE, 2, 90);
        refresh();
        assertThat(mapper.readTree(selected())).isEqualTo(mapper.readTree("""
                [{"source":"POLICE","atc_id":"F-1","found_sequence":"1"},
                 {"source":"POLICE","atc_id":"F-1","found_sequence":"2"},
                 {"source":"PORTAL_INSTITUTION","atc_id":"F-1","found_sequence":"1"}]
                """));
        second.close(SearchCardStatus.CLOSED, SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        police.updateFeedback(CandidateFeedback.NOT_MINE);
        refresh();
        assertThat(mapper.readTree(selected())).hasSize(1);
        assertThat(Files.readString(selected())).contains("PORTAL_INSTITUTION");
        first.close(SearchCardStatus.FOUND, SearchCardCloseReason.FOUND_OTHER_WAY, LocalDateTime.now());
        refresh();
        assertThat(selected()).hasContent("[]");
    }

    @Test
    void skipsExpiredExcludedStaleAndPreLossRowsAndWaitsForTheLastRankingBatch() throws IOException {
        start(row("POLICE", "1"), row("POLICE", "2"), row("POLICE", "3"),
                row("POLICE", "4"), row("POLICE", "5"), row("POLICE", "6", "2000-01-01"));
        var active = card(1);
        scored(card(32), PoliceItemSource.POLICE, 1, 90);
        scored(active, PoliceItemSource.POLICE, 2, 90).updateFeedback(CandidateFeedback.NOT_MINE);
        var stale = scored(active, PoliceItemSource.POLICE, 3, 90);
        stale.getPoliceItem().linkPhoto("af".repeat(32));
        scored(card(1), PoliceItemSource.POLICE, 4, 0);
        var pending = scored(active, PoliceItemSource.POLICE, 5, 82);
        pending.deferNotice();
        scored(active, PoliceItemSource.POLICE, 6, 84);
        refresh();
        assertThat(selected()).hasContent("[]");
        candidates.clearPendingNotices(active.getId());
        refresh();
        assertThat(mapper.readTree(selected())).isEqualTo(mapper.readTree("""
                [{"source":"POLICE","atc_id":"F-1","found_sequence":"5"}]
                """));
    }

    @Test
    void waitsForCardRegistrationWithoutBlockingAlreadyRankedCards() throws IOException {
        start(row("POLICE", "1"), row("POLICE", "2"));
        var pending = card(1);
        scored(pending, PoliceItemSource.POLICE, 1, 99);
        scored(card(1), PoliceItemSource.POLICE, 2, 92);
        jdbc.update("insert into matching_task(search_card_id, analysis_id) values (?, ?)",
                pending.getId(), pending.getAnalysisId());
        refresh();
        var result = mapper.readTree(selected());
        assertThat(result).hasSize(1);
        assertThat(result.get(0).get("found_sequence").stringValue()).isEqualTo("2");
    }

    @Test
    void neverPromotesLowerRanksBeforeSnapshotRematchingFinishes() throws IOException {
        start(row("POLICE", "1"), row("POLICE", "2"));
        var first = card(1);
        var winner = scored(first, PoliceItemSource.POLICE, 1, 90);
        scored(first, PoliceItemSource.POLICE, 2, 81);
        winner.getPoliceItem().linkPhoto("af".repeat(32));
        jdbc.update("insert into matching_task(scan_since) values (?)", LocalDateTime.now());
        refresh();
        assertThat(selected()).hasContent("[]");
    }

    @Test
    void countsOnlyPhotoRowsTowardsFiveIncludingCachedPhotos() throws IOException {
        var rows = IntStream.rangeClosed(1, 8).mapToObj(i -> row("POLICE", "" + i)).toArray(String[]::new);
        rows[0] = rows[0].replace("true", "false");
        rows[1] = rows[1].replace("}", ",\"image_sha256\":\"" + "cd".repeat(32) + "\"}");
        start(rows);
        var card = card(1);
        for (int i = 1; i <= 8; i++) scored(card, PoliceItemSource.POLICE, i, 99 - i);
        refresh();
        var result = mapper.readTree(selected());
        assertThat(result).hasSize(5);
        assertThat(result.get(0).get("found_sequence").stringValue()).isEqualTo("2");
        assertThat(result.get(4).get("found_sequence").stringValue()).isEqualTo("6");
        Files.writeString(input(), "[]");
        refresh();
        assertThat(selected()).hasContent("[]");
    }

    @Test
    void renewsOnlyAfterSuccessfulImportsAndDropsSupersededAnalyses() throws IOException {
        start(row("POLICE", "1"), row("POLICE", "2").replace("https://example.org/test.jpg", " "));
        var active = card(1);
        scored(active, PoliceItemSource.POLICE, 1, 88);
        scored(active, PoliceItemSource.POLICE, 2, 99);
        refresh();
        assertThat(mapper.readTree(selected())).hasSize(1);
        var old = FileTime.fromMillis(1000);
        Files.setLastModifiedTime(selected(), old);
        refresh();
        assertThat(Files.getLastModifiedTime(selected())).isGreaterThan(old);
        var draft = new AiAnalysisClientResDTO("WALLET", "지갑", List.of(), null, List.of(), null, List.of(), "test");
        var newer = analyses.saveAndFlush(SearchCardAnalysis.create(active.getUserId(), draft));
        active.update(newer.getId(), "WALLET", "지갑", List.of("남색"), null, null,
                "수정", active.getLostDate(), null, null, LocalDateTime.now());
        refresh();
        assertThat(selected()).hasContent("[]");
        Files.setLastModifiedTime(selected(), old);
        Files.writeString(input(), "[invalid");
        refresh();
        assertThat(Files.getLastModifiedTime(selected())).isEqualTo(old);
        Files.delete(input());
        refresh();
        assertThat(Files.getLastModifiedTime(selected())).isEqualTo(old);
    }

    @Test
    void checksCustodyWithoutPhotosOrCurrentListingAndStopsExportingEndedKeys() throws IOException {
        Files.writeString(input(), "[" + row("POLICE", "1") + ","
                + row("POLICE", "2").replace("true", "false") + ","
                + row("PORTAL_INSTITUTION", "1") + "]");
        var checks = dir.resolve("checks.json");
        var ended = dir.resolve("ended.json");
        runner.run(new DefaultApplicationArguments("--refind.police-items-file=" + input(),
                "--refind.watch-police-items", "--refind.photo-selection-file=" + selected(),
                "--refind.custody-selection-file=" + checks, "--refind.custody-ended-file=" + ended));
        var active = card(1);
        var first = scored(active, PoliceItemSource.POLICE, 1, 92);
        scored(active, PoliceItemSource.POLICE, 2, 88);
        scored(active, PoliceItemSource.PORTAL, 1, 95).updateFeedback(CandidateFeedback.NOT_MINE);
        scored(card(1), PoliceItemSource.POLICE, 2, 83);
        scored(card(32), PoliceItemSource.PORTAL, 1, 96);
        refresh();
        var keys = mapper.readTree("""
                [{"source":"POLICE","atc_id":"F-1","found_sequence":"1"},
                 {"source":"POLICE","atc_id":"F-1","found_sequence":"2"}]
                """);
        assertThat(mapper.readTree(checks)).isEqualTo(keys);
        assertThat(mapper.readTree(selected())).hasSize(1);
        Files.writeString(ended, "{\"custody_ended\":[" + keys.get(0) + "]}");
        refresh();
        assertThat(first.getPoliceItem().isCustodyEnded()).isTrue();
        assertThat(active.getStatus()).isEqualTo(SearchCardStatus.ACTIVE);
        assertThat(selected()).hasContent("[]");
        Files.writeString(input(), "[]");
        refresh();
        assertThat(mapper.readTree(checks)).isEqualTo(mapper.readTree("[" + keys.get(1) + "]"));
    }

    @Test
    void rejectsUnsafeOutputAndStandaloneSelection() throws IOException {
        Files.writeString(input(), "[]");
        String source = "--refind.police-items-file=" + input();
        String selection = "--refind.photo-selection-file=";
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments(source, selection + selected())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments(source, "--refind.watch-police-items",
                selection + input()))).isInstanceOf(IllegalArgumentException.class);
        Files.writeString(selected(), "[" + row("POLICE", "1") + "]");
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments(source, "--refind.watch-police-items",
                selection + selected()))).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(selected())).contains("item_name");
        assertThat(input()).hasContent("[]");
        var check = "--refind.custody-selection-file=" + dir.resolve("same.json");
        var ended = "--refind.custody-ended-file=" + dir.resolve("same.json");
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments(source, "--refind.watch-police-items",
                check, ended))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments(source, "--refind.watch-police-items",
                check, selection + dir.resolve("same.json"), "--refind.custody-ended-file=" + dir.resolve("out.json"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private Path input() { return dir.resolve("police_items.json"); }
    private Path selected() { return dir.resolve("selected.json"); }

    private void refresh() {
        candidates.flush();
        runner.refresh();
    }

    private String row(String source, String sequence) {
        return row(source, sequence, "");
    }

    private String row(String source, String sequence, String date) {
        return """
                {"source":"%s","atc_id":"F-1","found_sequence":"%s","item_name":"카드지갑",
                 "found_date":"%s","has_real_image":true,"image_url":"https://example.org/test.jpg"}
                """.formatted(source, sequence, date);
    }

    private void start(String... rows) throws IOException {
        Files.writeString(input(), "[" + String.join(",", rows) + "]");
        runner.run(new DefaultApplicationArguments("--refind.police-items-file=" + input(),
                "--refind.watch-police-items", "--refind.photo-selection-file=" + selected()));
    }

    private SearchCard card(int age) {
        var user = users.saveAndFlush(User.create(java.util.UUID.randomUUID() + "@example.org",
                "encoded", "비공개", false));
        var draft = new AiAnalysisClientResDTO("WALLET", "지갑", List.of(), null, List.of(), null, List.of(), "test");
        var analysis = analyses.saveAndFlush(SearchCardAnalysis.create(user.getId(), draft));
        var now = LocalDateTime.now().minusDays(age);
        return cards.saveAndFlush(SearchCard.create(user.getId(), analysis.getId(), "WALLET",
                "카드지갑", List.of("검정"), null, null, "개인 설명", now.toLocalDate(), null, null, now));
    }

    private Candidate scored(SearchCard card, PoliceItemSource source, int sequence, int score) {
        var item = items.findBySourceAndManagementNoAndItemSequence(source, "F-1", sequence).orElseThrow();
        return candidates.saveAndFlush(Candidate.create(card, item,
                CandidateScores.of(null, BigDecimal.ONE, null, null, null, null),
                BigDecimal.valueOf(score), BigDecimal.ONE, "model", "pre", "policy", List.of(), LocalDateTime.now()));
    }
}
