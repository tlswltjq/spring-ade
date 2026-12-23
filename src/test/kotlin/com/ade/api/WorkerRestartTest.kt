package com.ade.api

import com.ade.AdeApplication
import com.ade.FakeWorkerConfiguration
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer

// 서버를 끄고 다시 켠다. 같은 DB에 서버를 두 번 띄워야 해서 MySQL과 서버를 직접 띄운다.
@Tag("db")
class WorkerRestartTest {
    @Test
    @DisplayName("RUNNING으로 남은 작업은 다시 켤 때 FAILED가 되고, 기다리던 작업은 worker가 꺼내 실행한다")
    fun finishesInterruptedTaskAndRunsQueued() {
        MySQLContainer("mysql:8.4").use { mysql ->
            mysql.start()
            val jdbcClient: JdbcClient = JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, mysql.username, mysql.password))
            // worker를 끈 서버가 table을 만들고 꺼진다. 실행하다 멈춘 흔적은 직접 넣는다.
            start(mysql).close()
            jdbcClient.sql(
                """
                insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values
                    ('tsk_1', 'octo/sample', 1, 'develop', 'RUNNING', utc_timestamp(6), utc_timestamp(6)),
                    ('tsk_2', 'octo/sample', 2, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))
                """,
            ).update()
            jdbcClient.sql(
                "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, " +
                    "billing, started_at) values ('att_1', 'tsk_1', 1, 'RUNNING', 'a', 'CLAUDE_CLI', 'm', 'r', 'API_KEY', utc_timestamp(6))",
            ).update()

            start(mysql, "ade.worker.enabled=true", "ade.worker.interval=50ms").use {
                val deadline: Instant = Instant.now().plus(Duration.ofSeconds(20))
                while (status("task", "tsk_2", jdbcClient) != "PR_OPENED") {
                    assertTrue(Instant.now().isBefore(deadline), "worker가 기다리던 작업을 끝내지 않았다")
                    Thread.sleep(50)
                }
            }

            assertEquals("FAILED", status("task", "tsk_1", jdbcClient))
            assertEquals("INTERRUPTED", status("task_attempt", "att_1", jdbcClient))
        }
    }

    private fun start(mysql: MySQLContainer, vararg properties: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(AdeApplication::class.java, FakeWorkerConfiguration::class.java).properties(
            "server.port=0",
            "spring.datasource.url=${mysql.jdbcUrl}",
            "spring.datasource.username=${mysql.username}",
            "spring.datasource.password=${mysql.password}",
            *properties,
        ).run("--server.port=0")

    private fun status(table: String, id: String, jdbcClient: JdbcClient): String =
        jdbcClient.sql("select status from $table where id = ?").param(id).query(String::class.java).single()
}
