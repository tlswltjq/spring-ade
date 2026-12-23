package com.ade.storage

import com.ade.MySqlTestConfiguration
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 행이 있는 table에 다음 migration이 적용되는지 본다. DB를 비우고 다시 만들며, 끝나면 최신 상태로 돌려놓는다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest
class TaskMigrationTest(
    @param:Autowired private val dataSource: DataSource,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @Test
    @DisplayName("V1에 있던 작업은 V2 뒤에 이슈 전체(scope 빈 문자열)를 맡긴 작업이 된다")
    fun keepsV1Tasks() {
        flyway("latest").clean()
        try {
            flyway("1").migrate()
            jdbcClient.sql(
                """
                insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values
                    ('tsk_1', 'octo/sample', 1, 'develop', 'FAILED', utc_timestamp(6), utc_timestamp(6)),
                    ('tsk_2', 'octo/sample', 1, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))
                """,
            ).update()

            flyway("2").migrate()

            val rows: List<String> = jdbcClient
                .sql("select concat_ws('|', id, status, scope, ifnull(instruction, 'null'), ifnull(active, 'null')) from task order by id")
                .query(String::class.java).list().filterNotNull()
            assertEquals(listOf("tsk_1|FAILED||null|null", "tsk_2|QUEUED||null|1"), rows)
        } finally {
            flyway("latest").clean()
            flyway("latest").migrate()
        }
    }

    private fun flyway(target: String): Flyway =
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).target(target).load()
}
