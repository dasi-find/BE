package com.dasifind.backend.domain.candidate.matching;

import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.model.CandidateFeedback;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.candidate.service.CandidateInteractionService;
import com.dasifind.backend.domain.policeitem.importer.PoliceItemImporter;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "app.ai.analysis.base-url=http://127.0.0.1:18091",
        "spring.datasource.url=jdbc:h2:mem:police_rematching;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE"
})
@ActiveProfiles("test")
class PoliceRematchingIntegrationTest {
    @Autowired PoliceItemImporter importer;
    @Autowired MatchingStore store;
    @Autowired PoliceItemRepository items;
    @Autowired UserRepository users;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired SearchCardRepository cards;
    @Autowired CandidateRepository candidates;
    @Autowired CandidateInteractionService interaction;
    @Autowired TransactionTemplate tx;
    @MockitoBean RankingClient client;
    @TempDir Path folder;
    private long userId;

    @BeforeEach
    void setup() {
        userId = users.saveAndFlush(User.create(java.util.UUID.randomUUID() + "@example.org",
                "encoded", "테스트", false)).getId();
        when(client.rank(any())).thenAnswer(call -> reply(call.getArgument(0)));
    }

    @Test
    void importsInBatchesSkipsInactiveCardsAndKeepsFeedbackAcrossCorrections() throws IOException {
        var active = card("테스트만년필", 1);
        var closed = card("테스트만년필", 1);
        closed.close(SearchCardStatus.CLOSED, SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        cards.saveAndFlush(closed);
        var found = card("테스트만년필", 1);
        found.close(SearchCardStatus.FOUND, SearchCardCloseReason.FOUND_OTHER_WAY, LocalDateTime.now());
        cards.saveAndFlush(found);
        card("테스트만년필", 32);
        card("테스트노트", 1);
        String rows = IntStream.rangeClosed(1, 31).mapToObj(i -> row("P" + i, "테스트만년필"))
                .collect(Collectors.joining(","));
        Path file = snapshot(rows + "," + row("U", "무관한 우산"));
        importer.importFile(file);
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> assertThat(count(active)).isEqualTo(31));
        verify(client, times(2)).rank(argThat(r -> r.candidates().size() <= 30 &&
                r.candidates().stream().allMatch(x -> x.title().equals("테스트만년필"))));
        var first = visible(active).getFirst();
        interaction.feedback(userId, first.getId(), CandidateFeedback.NOT_MINE);
        String number = items.findById(first.getPoliceItem().getId()).orElseThrow().getManagementNo();
        importer.importFile(file);
        importer.importFile(snapshot(row(number, "테스트만년필 수정") + "," + row("P32", "테스트만년필")));
        await().atMost(6, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(count(active)).isEqualTo(31);
            var changed = candidates.findById(first.getId()).orElseThrow();
            assertThat(changed.getAssessedPoliceItemVersion()).isOne();
            assertThat(changed.isExcluded()).isTrue();
            assertThat(changed.isNotificationSuppressed()).isTrue();
        });
        verify(client, times(3)).rank(any());
        verify(client).rank(argThat(r -> r.candidates().size() == 2));
    }

    @Test
    void includesCardsCreatedWhileTheFirstPartOfALargeImportWasUncommitted() throws IOException {
        var file = snapshot(row("DURING", "동시등록수첩"));
        // The card's first ranking job could not see this uncommitted item.
        var active = tx.execute(status -> {
            importer.importFile(file);
            return card("동시등록수첩", 0);
        });
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(count(active)).isOne());
        // The initial job may still be queued behind the import. It should not rescore this pair.
        assertThat(store.prepare(new CardMatching.Requested(active.getId(), active.getAnalysisId()))).isNull();
        verify(client).rank(any());
    }

    @Test
    void rollsBackWithoutRankingAndRecoversAfterTemporaryFailure() throws IOException {
        var active = card("복구용헤드셋", 1);
        var file = snapshot(row("R", "복구용헤드셋"));
        tx.executeWithoutResult(status -> {
            importer.importFile(file);
            status.setRollbackOnly();
        });
        verifyNoInteractions(client);
        doThrow(new ResourceAccessException("timeout"))
                .doAnswer(call -> reply(call.getArgument(0))).when(client).rank(any());
        assertThat(importer.importFile(file).inserted()).isOne();
        await().atMost(8, TimeUnit.SECONDS).untilAsserted(() -> assertThat(count(active)).isOne());
        verify(client, times(2)).rank(any());
    }

    private SearchCard card(String title, int ageDays) {
        var input = new AiAnalysisClientResDTO("ETC", title, List.of(), null, List.of(), null,
                List.of("검정"), "test");
        var id = analyses.saveAndFlush(SearchCardAnalysis.create(userId, input)).getId();
        return cards.saveAndFlush(SearchCard.create(userId, id, "ETC", title, List.of("검정"), null,
                null, "작은 흠집", LocalDate.now().minusDays(ageDays), null, null, LocalDateTime.now().minusDays(ageDays)));
    }

    private String row(String number, String title) {
        return """
                {"source":"POLICE","atc_id":"%s","found_sequence":"1","item_name":"%s","category":"기타"}
                """.formatted(number, title);
    }

    private Path snapshot(String rows) throws IOException {
        return Files.writeString(folder.resolve("police_items.json"), "[" + rows + "]");
    }

    private List<Candidate> visible(SearchCard card) {
        return candidates.findVisiblePage(card.getId(), null, false, PageRequest.of(0, 50))
                .getContent();
    }

    private int count(SearchCard card) {
        return visible(card).size();
    }

    private RankingClient.Response reply(RankingClient.Request request) {
        var score = new BigDecimal("0.84");
        var scores = new RankingClient.Scores(null, score, null, null, null, null);
        var rows = request.candidates().stream().map(item -> new RankingClient.Ranked(item.itemId(), score, scores))
                .toList();
        return new RankingClient.Response(request.search().searchId(), "test", rows);
    }
}
