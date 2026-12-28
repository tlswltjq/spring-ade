package com.ade.api

import com.ade.AdeApplication
import com.ade.FakeAgentRunner
import com.ade.FakeWorkerConfiguration
import com.ade.application.RegisterAgent
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.testAgent
import com.ade.testCodex
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.mysql.MySQLContainer

// 함께 실행하는 수를 3으로 켠 서버. 테스트 설정의 자원은 claude-main이 1, anthropic-key가 5다.
@Tag("db")
class ConcurrentWorkerTest {
    @Test
    @DisplayName("worker와 자원의 동시 실행 수를 넘기지 않고 함께 실행하며, 서버를 끄면 실행 중인 것을 모두 멈춘다")
    fun runsTasksTogether() {
        MySQLContainer("mysql:8.4").use { mysql ->
            mysql.start()
            val context: ConfigurableApplicationContext = SpringApplicationBuilder(AdeApplication::class.java, FakeWorkerConfiguration::class.java).run(
                "--server.port=0", "--spring.datasource.url=${mysql.jdbcUrl}", "--spring.datasource.username=${mysql.username}",
                "--spring.datasource.password=${mysql.password}", "--ade.worker.enabled=true", "--ade.worker.interval=10ms", "--ade.worker.concurrency=3",
                "--ade.resources[0].name=claude-main", "--ade.resources[0].type=claude-subscription", "--ade.resources[0].credential=unused-token",
                "--ade.resources[1].name=openai-key", "--ade.resources[1].type=openai-api-key", "--ade.resources[1].credential=unused-key",
                "--ade.resources[1].concurrency=5", "--ade.resources[1].budget-usd=100",
            )
            val interrupted = AtomicInteger()
            context.use {
                val jdbcClient: JdbcClient = it.getBean(JdbcClient::class.java)
                val agentRunner: FakeAgentRunner = it.getBean(FakeAgentRunner::class.java)
                it.getBean(RegisterAgent::class.java).apply {
                    execute(testAgent(name = "subscription"))
                    execute(testCodex(name = "api"))
                }

                // 함께 실행된 수의 최댓값.
                val running = Peaks()
                // 느린 컴퓨터에서도 겹치도록, 처음 셋은 함께 실행될 때까지 기다린다.
                val together = CountDownLatch(3)
                agentRunner.behavior = { job ->
                    val resource: String = job.assignment.reservation.resource.name
                    running.during("all", resource) {
                        together.countDown()
                        together.await(10, TimeUnit.SECONDS)
                        Thread.sleep(20)
                    }
                    // 쓴 양을 모르면 예약한 금액이 빠져, 작업을 다 하기 전에 예산이 떨어진다.
                    AgentResult(AgentOutcome.SUCCEEDED, usage = AgentUsage(emptyList(), complete = true))
                }
                insertTasks(jdbcClient, "subscription", 1..10)
                insertTasks(jdbcClient, "api", 11..30)
                waitUntil { count(jdbcClient, "PR_OPENED") == 30 }
                assertEquals(3, running.peak("all"))
                assertEquals(1, running.peak("claude-main"))
                assertTrue(running.peak("openai-key") >= 2)
                assertEquals(30, agentRunner.ran.distinct().size)
                assertEquals(30, agentRunner.ran.size)

                val started = AtomicInteger()
                agentRunner.behavior = {
                    started.incrementAndGet()
                    try {
                        Thread.sleep(60_000)
                    } catch (e: InterruptedException) {
                        interrupted.incrementAndGet()
                        throw e
                    }
                    AgentResult(AgentOutcome.SUCCEEDED)
                }
                insertTasks(jdbcClient, "api", 31..34)
                waitUntil { started.get() == 3 }
            }
            assertEquals(3, interrupted.get())
        }
    }

    private class Peaks {
        private val running = ConcurrentHashMap<String, AtomicInteger>()
        private val peaks = ConcurrentHashMap<String, Int>()

        fun during(vararg names: String, action: () -> Unit) {
            names.forEach { name -> peaks.merge(name, running.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet(), ::maxOf) }
            action()
            names.forEach { running.getValue(it).decrementAndGet() }
        }

        fun peak(name: String): Int = peaks.getValue(name)
    }

    private fun insertTasks(jdbcClient: JdbcClient, agent: String, issues: IntRange) = issues.forEach {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, agent_name, status, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', ?, 'QUEUED', utc_timestamp(6), utc_timestamp(6))",
        ).params("tsk_$it", it, agent).update()
    }

    private fun count(jdbcClient: JdbcClient, status: String): Int =
        jdbcClient.sql("select count(*) from task where status = ?").param(status).query(Int::class.java).single()

    private fun waitUntil(condition: () -> Boolean) {
        val deadline: Instant = Instant.now().plus(Duration.ofSeconds(30))
        while (!condition()) {
            assertTrue(Instant.now().isBefore(deadline), "기다린 상태가 되지 않았다")
            Thread.sleep(20)
        }
    }
}
