package com.dasifind.backend.domain.policeitem.importer;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;

@EnabledIfEnvironmentVariable(named = "DASI_MYSQL_TEST_URL", matches = ".+")
@SpringBootTest(properties = {
        "app.ai.analysis.base-url=http://127.0.0.1:18091", "app.matching.photo-directory=images",
        "spring.datasource.url=${DASI_MYSQL_TEST_URL}",
        "spring.datasource.username=candidate_test",
        "spring.datasource.password=candidate_test_only",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class PhotoSelectionMySqlIntegrationTest extends PhotoSelectionIntegrationTest {}
