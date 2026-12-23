package com.ade.storage

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer

// 작업이 들어 있는 V1 table에 V2를 적용한다. 다른 테스트가 쓰는 DB는 이미 V2라서 MySQL을 따로 띄운다.
@Tag("db")
class TaskScopeMigrationTest {
    @Test
    @DisplayName("V1에 있던 작업은 이슈 전체를 맡긴 작업으로 남는다")
    fun keepsExistingTasksAsWholeIssue() {
        MySQLContainer("mysql:8.4").use { mysql ->
            mysql.start()
            val dataSource = DriverManagerDataSource(mysql.jdbcUrl, mysql.username, mysql.password)
            val jdbcClient: JdbcClient = JdbcClient.create(dataSource)
            Flyway.configure().dataSource(dataSource).target("1").load().migrate()
            for ((id: String, status: String) in listOf("tsk_1" to "QUEUED", "tsk_2" to "FAILED", "tsk_3" to "PR_OPENED")) {
                jdbcClient.sql(
                    "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) " +
                        "values (?, 'octo/sample', 1, 'develop', ?, utc_timestamp(6), utc_timestamp(6))",
                ).params(id, status).update()
            }

            Flyway.configure().dataSource(dataSource).target("2").load().migrate()

            val rows: List<String?> = jdbcClient
                .sql("select concat_ws('|', id, status, concat('[', scope, ']'), ifnull(instruction, 'null')) from task order by id")
                .query(String::class.java).list()
            assertEquals(listOf("tsk_1|QUEUED|[]|null", "tsk_2|FAILED|[]|null", "tsk_3|PR_OPENED|[]|null"), rows)
        }
    }
}
