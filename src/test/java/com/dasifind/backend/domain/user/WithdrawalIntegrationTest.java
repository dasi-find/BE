package com.dasifind.backend.domain.user;

import com.dasifind.backend.domain.auth.repository.LoginAttemptRepository;
import com.dasifind.backend.domain.auth.service.AccountAuthCleanup;
import com.dasifind.backend.domain.candidate.entity.Candidate;
import com.dasifind.backend.domain.candidate.entity.CandidateEvidence;
import com.dasifind.backend.domain.candidate.entity.CandidateScores;
import com.dasifind.backend.domain.candidate.model.EvidenceType;
import com.dasifind.backend.domain.candidate.model.ScoreElement;
import com.dasifind.backend.domain.candidate.repository.CandidateRepository;
import com.dasifind.backend.domain.notification.entity.Notification;
import com.dasifind.backend.domain.notification.repository.NotificationRepository;
import com.dasifind.backend.domain.policeitem.entity.PoliceItem;
import com.dasifind.backend.domain.policeitem.model.PoliceItemDetails;
import com.dasifind.backend.domain.policeitem.model.PoliceItemSource;
import com.dasifind.backend.domain.policeitem.repository.PoliceItemRepository;
import com.dasifind.backend.domain.searchcard.analysis.client.AiAnalysisClientResDTO;
import com.dasifind.backend.domain.searchcard.analysis.entity.SearchCardAnalysis;
import com.dasifind.backend.domain.searchcard.analysis.repository.SearchCardAnalysisRepository;
import com.dasifind.backend.domain.searchcard.entity.LostLocation;
import com.dasifind.backend.domain.searchcard.entity.SearchCard;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImage;
import com.dasifind.backend.domain.searchcard.image.entity.SearchCardImageDeletionTask;
import com.dasifind.backend.domain.searchcard.image.model.SearchCardImageType;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageDeletionTaskRepository;
import com.dasifind.backend.domain.searchcard.image.repository.SearchCardImageRepository;
import com.dasifind.backend.domain.searchcard.image.service.SearchCardImageDeletionTaskService;
import com.dasifind.backend.domain.searchcard.image.storage.ImageStorage;
import com.dasifind.backend.domain.searchcard.model.SearchCardCloseReason;
import com.dasifind.backend.domain.searchcard.model.SearchCardStatus;
import com.dasifind.backend.domain.searchcard.repository.LostLocationRepository;
import com.dasifind.backend.domain.searchcard.repository.SearchCardRepository;
import com.dasifind.backend.domain.user.entity.User;
import com.dasifind.backend.domain.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:withdrawal;MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE",
        "app.search-card-image.deletion-cleanup-initial-delay=1h"
})
@AutoConfigureMockMvc
class WithdrawalIntegrationTest {
    private static final String PATH = "/api/v1/users/me/withdrawal";
    private static final String VALID = """
            {"password":"My Password!","confirmed":true}
            """;
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired SearchCardImageRepository images;
    @Autowired SearchCardAnalysisRepository analyses;
    @Autowired SearchCardRepository cards;
    @Autowired LostLocationRepository locations;
    @Autowired CandidateRepository candidates;
    @Autowired NotificationRepository notices;
    @Autowired PoliceItemRepository items;
    @Autowired SearchCardImageDeletionTaskRepository tasks;
    @Autowired SearchCardImageDeletionTaskService cleanup;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean AccountAuthCleanup auth;
    @MockitoBean LoginAttemptRepository attempts;
    @MockitoBean ImageStorage storage;

    @Test
    void requiresAuthenticationPasswordAndExplicitConsent() throws Exception {
        var owner = user();
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isUnauthorized());
        for (String invalid : List.of("{}", "{\"confirmed\":true}", VALID.replace("true","false"),
                VALID.replace("true","1"), VALID.replace("true","\"true\""), VALID.replace("My Password!", " "))) {
            submit(owner, invalid).andExpect(status().isBadRequest());
        }
        submit(owner, VALID.replace("My Password!", "Wrong Password!"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("USER4001"))
                .andExpect(header().doesNotExist("Set-Cookie"));
        verify(attempts).incrementAttempts(anyString(), any());
        when(attempts.getAttempts(anyString())).thenReturn(5L);
        submit(owner, VALID).andExpect(status().isTooManyRequests());
        assertThat(users.existsById(owner.getId())).isTrue();
        verifyNoInteractions(auth, storage);
    }

    @Test
    void failedSessionCleanupRollsBackAccountCardsAndPhotoQueue() throws Exception {
        var owner = user();
        var card = card(owner);
        var image = image(owner, card);
        doThrow(new IllegalStateException("unavailable")).when(auth).clear(owner.getId(), owner.getEmail());
        submit(owner, VALID).andExpect(status().is5xxServerError()).andExpect(header().doesNotExist("Set-Cookie"));
        assertThat(users.existsById(owner.getId())).isTrue();
        assertThat(cards.existsById(card.getId())).isTrue();
        assertThat(images.existsById(image.getId())).isTrue();
        assertThat(tasks.findAll()).extracting(SearchCardImageDeletionTask::getStorageKey)
                .doesNotContain(image.getStorageKey());
        verifyNoInteractions(storage);
    }

    @Test
    @Transactional
    void deletesOnlyTheOwnerAndQueuesEveryPhotoIncludingUnattachedUploads() throws Exception {
        var owner = user();
        var other = user();
        var active = card(owner);
        var closed = card(owner);
        closed.close(SearchCardStatus.CLOSED, SearchCardCloseReason.SEARCH_STOPPED, LocalDateTime.now());
        cards.saveAndFlush(closed);
        var retained = card(other);
        var unused = analysis(owner);
        var attached = image(owner, active);
        var unattached = image(owner, null);
        var retainedPhoto = image(other, retained);
        var now = LocalDateTime.now();
        var item = items.saveAndFlush(PoliceItem.create(PoliceItemSource.POLICE, UUID.randomUUID().toString(), 1,
                new PoliceItemDetails("지갑", "지갑", "남색", null, now.toLocalDate(), null, null, null, null), now));
        var drop = candidate(active, item);
        var keep = candidate(retained, item);
        var notice = notices.saveAndFlush(Notification.forCandidate(owner, drop, "후보", "확인", now));
        notices.saveAndFlush(Notification.system(owner, "서비스", "안내", now));
        var otherNotice = notices.saveAndFlush(Notification.system(other, "서비스", "안내", now));
        jdbc.update("insert into matching_task(search_card_id, analysis_id) values (?, ?)",
                active.getId(), active.getAnalysisId());
        jdbc.update("insert into candidate_mail_task(search_card_id, analysis_id, status, updated_at) values (?, ?, 'PENDING', ?)",
                active.getId(), active.getAnalysisId(), now);
        jdbc.update("""
                insert into candidate_mail_entry(task_id, notification_id, candidate_id, police_item_version)
                select id, ?, ?, 0 from candidate_mail_task where search_card_id=?
                """, notice.getId(), drop.getId(), active.getId());

        submit(owner, VALID).andExpect(status().isOk()).andExpect(jsonPath("$.code").value("COMMON2001"))
                .andExpect(jsonPath("$.isSuccess").value(true))
                .andExpect(cookie().maxAge("__Host-refresh_token", 0));
        verify(auth).clear(owner.getId(), owner.getEmail());
        verifyNoInteractions(storage);
        assertThat(users.existsById(owner.getId())).isFalse();
        for (String table : List.of("search_card", "search_card_image", "search_card_analysis", "notification")) {
            assertThat(count(table, "user_id", owner.getId())).as(table).isZero();
        }
        for (String table : List.of("lost_location", "search_card_color", "matching_task", "candidate_mail_task", "candidate")) {
            assertThat(count(table, "search_card_id", active.getId())).as(table).isZero();
        }
        assertThat(count("candidate_mail_entry", "notification_id", notice.getId())).isZero();
        assertThat(count("candidate_evidence", "candidate_id", drop.getId())).isZero();
        for (String table : List.of("search_card_analysis_feature", "search_card_analysis_color",
                "search_card_analysis_material")) {
            assertThat(count(table, "analysis_id", unused.getId())).as(table).isZero();
        }
        assertThat(count("candidate", "id", keep.getId())).isOne();
        assertThat(count("police_item", "id", item.getId())).isOne();
        assertThat(count("search_card_image", "id", retainedPhoto.getId())).isOne();
        assertThat(count("notification", "id", otherNotice.getId())).isOne();
        assertThat(users.existsById(other.getId())).isTrue();
        assertThat(tasks.findAll()).extracting(SearchCardImageDeletionTask::getStorageKey)
                .containsExactlyInAnyOrder(attached.getStorageKey(), unattached.getStorageKey());
        doThrow(new IllegalStateException("unavailable")).doNothing().when(storage).delete(unattached.getStorageKey());
        cleanup.deletePendingImages();
        assertThat(tasks.findAll()).extracting(SearchCardImageDeletionTask::getStorageKey)
                .containsExactly(unattached.getStorageKey());
        cleanup.deletePendingImages();
        assertThat(tasks.count()).isZero();
        verify(storage, never()).delete(retainedPhoto.getStorageKey());
    }

    private int count(String table, String column, long id) {
        return jdbc.queryForObject("select count(*) from " + table + " where " + column + "=?", Integer.class, id);
    }

    private ResultActions submit(User user, String body) throws Exception {
        return mvc.perform(post(PATH).with(jwt().jwt(j -> j.subject(user.getId().toString())))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private User user() {
        return users.saveAndFlush(User.create(UUID.randomUUID() + "@example.org",
                passwords.encode("My Password!"), "테스트", true));
    }

    private SearchCardAnalysis analysis(User user) {
        return analyses.saveAndFlush(SearchCardAnalysis.create(user.getId(),
                new AiAnalysisClientResDTO("WALLET", "카드지갑", List.of("남색"), null,
                        List.of("가죽"), "인쇄 문자", List.of("로고"), "sample")));
    }

    private SearchCard card(User user) {
        var now = LocalDateTime.now();
        var card = cards.saveAndFlush(SearchCard.create(user.getId(), analysis(user).getId(), "WALLET",
                "카드지갑", List.of("남색"), null, "가죽", "로고", now.toLocalDate(), null, null, now));
        locations.saveAndFlush(LostLocation.create(card.getId(), "출발지", "주소",
                BigDecimal.ONE, BigDecimal.TEN, "세부 장소", now));
        return card;
    }

    private SearchCardImage image(User owner, SearchCard card) {
        var image = SearchCardImage.create(owner.getId(), UUID.randomUUID() + ".jpg",
                SearchCardImageType.ACTUAL, "image/jpeg", 500L);
        if (card != null) image.attachTo(card.getId());
        return images.saveAndFlush(image);
    }

    private Candidate candidate(SearchCard card, PoliceItem item) {
        return candidates.saveAndFlush(Candidate.create(card, item,
                CandidateScores.of(null, BigDecimal.ONE, null, null, null, null), BigDecimal.TEN,
                new BigDecimal("0.16"), "model", "sample", "policy",
                List.of(CandidateEvidence.of(EvidenceType.MATCH, ScoreElement.TEXT, "물품명 일치")),
                LocalDateTime.now()));
    }
}
