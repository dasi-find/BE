package com.dasifind.backend.domain.notification;

import com.dasifind.backend.domain.notification.entity.Notification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.SQLException;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "DASI_MYSQL_TEST_URL", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.url=${DASI_MYSQL_TEST_URL}",
        "spring.datasource.username=candidate_test",
        "spring.datasource.password=candidate_test_only",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class NotificationApiMySqlIntegrationTest extends NotificationApiIntegrationTest {
    @Autowired JdbcTemplate jdbc;

    @Test
    void 카드를_삭제하면_메일_대기_작업과_참조도_정리된다() {
        var candidate = candidate();
        var card = candidate.getSearchCard();
        var notification = notifications.saveAndFlush(Notification.forCandidate(owner, candidate, "후보", "알림", NOW));
        jdbc.update("""
                insert into candidate_mail_task (search_card_id, analysis_id, status, updated_at)
                values (?, ?, 'PENDING', ?)
                """, card.getId(), card.getAnalysisId(), NOW);
        var taskId = jdbc.queryForObject("select id from candidate_mail_task where search_card_id=?",
                Long.class, card.getId());
        jdbc.update("""
                insert into candidate_mail_entry (task_id, notification_id, candidate_id, police_item_version)
                values (?, ?, ?, ?)
                """, taskId, notification.getId(), candidate.getId(), candidate.getAssessedPoliceItemVersion());
        deleteService.delete(owner.getId(), card.getId());
        assertThat(jdbc.queryForObject("select count(*) from candidate_mail_task where id=?",
                Integer.class, taskId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from candidate_mail_entry where task_id=?",
                Integer.class, taskId)).isZero();
    }

    @Test
    void 마이그레이션과_유형_참조제약을_검증한다() {
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history where success=true", Integer.class)).isEqualTo(14);
        var system = system(owner, NOW);
        for (String assignment : java.util.List.of("type='UNKNOWN'", "type='NEW_CANDIDATE'")) {
            assertThatThrownBy(() -> jdbc.update("update notification set " + assignment + " where id=?", system.getId()))
                    .rootCause().isInstanceOfSatisfying(SQLException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo(3819));
        }
    }
}
