package com.ade.api

import com.ade.FakeLoginServer
import com.ade.FakeUserGitHub
import com.ade.MySqlTestConfiguration
import com.ade.TestProjects
import com.ade.domain.*
import com.ade.storage.ReviewGateRepository
import java.time.Instant
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@Tag("db")
@Import(MySqlTestConfiguration::class, FakeUserGitHub::class, TestProjects::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "ade.mode=app", "ade.app.base-url=https://ade.example.com/", "ade.app.slug=my-ade",
        "ade.app.client-id=${FakeLoginServer.CLIENT_ID}", "ade.app.client-secret=${FakeLoginServer.CLIENT_SECRET}",
        "ade.app.id=42", "ade.app.operator-id=${FakeLoginServer.OPERATOR}",
        "ade.review-gates[0].project=prj_12345678901234567890123456789012", "ade.review-gates[0].mode=ENFORCE",
        "ade.review-gates[0].approver-id=${FakeLoginServer.OPERATOR}", "ade.review-gates[0].allow-owner-approval=true",
    ],
)
class GatePolicyHttpTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbc: JdbcClient,
    @param:Autowired private val gates: ReviewGateRepository,
    @param:Autowired private val projects: TestProjects,
) {
    @Test
    @DisplayName("정책 승인과 철회는 로그인, CSRF, 작업 접근 권한과 최신 판정을 모두 확인합니다")
    fun protectsPolicy() {
        val viewer = projects.viewer()
        val project = projects.create(viewer, id = ProjectId("prj_12345678901234567890123456789012"))
        val operator = FakeLoginServer.OPERATOR
        jdbc.sql("update ade_user set github_user_id = ? where id = ?").params(operator, viewer.userId.value).update()
        val id = TaskId(projects.insertTask(project, "PR_OPENED"))
        jdbc.sql("insert into pull_request(task_id, pr_number, state, head_commit, ci_status, person_commits, opened_at) values (?, 7, 'OPEN', 'abc', 'PASSED', 0, utc_timestamp(6))")
            .param(id.value).update()
        val settings = ReviewGate(project.id.value, GateMode.ENFORCE, approverId = operator, allowOwnerApproval = true)
        val context = GateContext(project.repository.id, 7, "abc", "main", "base", 0, settings, 42)
        val record = GateRecord(context, Instant.EPOCH, 0, ReviewDecision(GateStatus.SUCCESS, GateStatus.ACTION_REQUIRED, "승인 대기", true), owner = operator)
        val entry = gates.append(id, record, Instant.EPOCH)
        gates.mark(entry.id, null)
        val browser = RawBrowser(port, "ade.example.com")
        val path = "/ui/tasks/${id.value}"
        val approve = mapOf("token" to entry.id, "approve" to "true", "reason" to "검토 완료")
        assertEquals("/login", browser.post("$path/policy", approve).location)
        browser.logIn()
        assertEquals(403, browser.post("$path/policy", approve).status)
        val csrf = browser.csrf("/ui/tasks")
        val other = projects.insertTask(projects.create(projects.viewer()), "PR_OPENED")
        assertEquals(404, browser.post("/ui/tasks/$other/policy", csrf + approve).status)
        assertEquals(entry.id, gates.latest(id)?.id)
        assertTrue(browser.get(path).body.contains("이 커밋 병합 승인"))
        assertEquals(path, browser.post("$path/policy", csrf + approve).location)
        val approved = checkNotNull(gates.latest(id))
        assertEquals(operator, approved.record.decision?.actor)
        assertEquals(true, approved.record.decision?.approved)
        assertEquals("검토 완료", approved.record.decision?.reason)
        val withdraw = mapOf("token" to approved.id, "approve" to "false", "reason" to "추가 검토")
        assertEquals(403, browser.post("$path/policy", withdraw).status)
        assertEquals(approved.id, gates.latest(id)?.id)
        assertEquals(path, browser.post("$path/policy", csrf + withdraw).location)
        val withdrawn = checkNotNull(gates.latest(id))
        assertEquals(false, withdrawn.record.decision?.approved)
        assertEquals("추가 검토", withdrawn.record.decision?.reason)
        assertTrue(browser.post("$path/policy", csrf + approve).location.contains("error="))
        assertEquals(withdrawn.id, gates.latest(id)?.id)
    }

    companion object {
        private val github = FakeLoginServer()

        @JvmStatic
        @DynamicPropertySource
        fun settings(registry: DynamicPropertyRegistry) {
            registry.add("ade.app.web-url") { github.url }
            registry.add("ade.github.api-url") { github.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = github.close()
    }
}
