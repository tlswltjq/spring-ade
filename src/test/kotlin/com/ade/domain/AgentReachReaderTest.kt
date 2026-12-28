package com.ade.domain

import com.ade.AppModeTest
import com.ade.application.GetAgentReaches
import com.ade.application.RegisterAgent
import com.ade.storage.AutoMergeRepository
import com.ade.testAgent
import com.ade.testAnalyst
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

// 에이전트를 어디에서 쓰는지. 로그인이 있는 서버(ade.mode=app)에서 본다.
class AgentReachReaderTest(
    @param:Autowired private val getAgentReaches: GetAgentReaches,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val autoMergeRepository: AutoMergeRepository,
    @param:Autowired private val jdbcClient: JdbcClient,
) : AppModeTest() {
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("project_auto_merge", "task_attempt", "auto_merge", "pull_request", "task_fix", "task_prior", "task", "analysis", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("프로젝트마다 맡는 일을 모은다. 프로젝트에 적지 않았으면 서버의 기본 에이전트가 맡고, 보관한 프로젝트와 꺼 둔 자동 병합은 세지 않는다")
    fun collectsDuties() {
        val viewer: Viewer = testProjects.viewer()
        registerAll()
        val shop: Project = testProjects.create(viewer, name = "octo/shop")
        activate(shop, "special")
        turnOn(shop, "reviewer", enabled = true)
        val web: Project = testProjects.create(viewer, name = "octo/web")
        turnOn(web, "reviewer", enabled = false)
        val old: Project = testProjects.create(viewer, name = "octo/old")
        activate(old, "special")
        jdbcClient.sql("update project set state = 'ARCHIVED' where id = ?").param(old.id.value).update()

        val reaches: Map<String, AgentReach> = getAgentReaches.execute(viewer)

        assertEquals("octo/web TASK", describe(reaches, "kotlin-backend"))
        assertEquals("octo/shop TASK", describe(reaches, "special"))
        assertEquals("octo/shop MERGE_REVIEW", describe(reaches, "reviewer"))
        assertEquals("octo/shop ANALYSIS, octo/web ANALYSIS", describe(reaches, "analyst"))
        assertEquals(listOf("special"), reaches.getValue("kotlin-backend").fallbackOf)
        assertEquals(listOf(GoalPlannerRegistrar.PLANNER), reaches.filterValues { it.plansGoals }.keys.toList())
        assertEquals(listOf("spare"), reaches.filterValues { !it.isUsed }.keys.toList())
    }

    @Test
    @DisplayName("다른 작업 공간의 프로젝트와 기다리는 작업은 이름도 수도 보이지 않는다. 로그인하지 않았으면 아무것도 보여 주지 않는다")
    fun hidesOtherWorkspaces() {
        registerAll()
        val stranger: Viewer = testProjects.viewer()
        val secret: Project = testProjects.create(stranger, name = "octo/secret")
        activate(secret, "special")
        testProjects.insertTask(checkNotNull(projectRepository.find(secret.id)), "QUEUED")
        insertAnalysis(secret, "QUEUED")

        val reaches: Map<String, AgentReach> = getAgentReaches.execute(testProjects.viewer())

        assertEquals(emptyList<String>(), reaches.values.flatMap { reach -> reach.repositories.map { it.repository.name } })
        assertEquals(0, reaches.values.sumOf { it.queuedTasks + it.queuedAnalyses })
        assertEquals("1 1", getAgentReaches.execute(stranger).let { "${it.getValue("special").queuedTasks} ${it.getValue("analyst").queuedAnalyses}" })
        assertThrows(LoginExpiredException::class.java) { getAgentReaches.execute(null) }
    }

    @Test
    @DisplayName("기다리는 것만 센다. 병합 전 리뷰를 기다리면 리뷰하는 에이전트의 것이고, agent가 이미 끝나 검증부터 이어 갈 작업은 세지 않는다")
    fun countsQueued() {
        val viewer: Viewer = testProjects.viewer()
        registerAll()
        val shop: Project = testProjects.create(viewer)
        testProjects.insertTask(shop, "QUEUED", issue = 1)
        testProjects.insertTask(shop, "RUNNING", issue = 2)
        testProjects.insertTask(shop, "FAILED", issue = 3)
        val reviewing: String = testProjects.insertTask(shop, "QUEUED", issue = 4)
        jdbcClient.sql("update task set fix_number = 1 where id = ?").param(reviewing).update()
        jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, reviewer, head_commit, created_at) values (?, 1, 'MERGE_REVIEW', 'reviewer', 'abc', now(6))").param(reviewing).update()
        val finished: String = testProjects.insertTask(shop, "QUEUED", issue = 5)
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at) " +
                "values ('att_reach', ?, 1, 'SUCCEEDED', 'kotlin-backend', 'CLAUDE_CLI', 'm', 'claude-main', 'SUBSCRIPTION', now(6), now(6))",
        ).param(finished).update()
        insertAnalysis(shop, "QUEUED")

        val reaches: Map<String, AgentReach> = getAgentReaches.execute(viewer)

        assertEquals(mapOf("kotlin-backend" to 1, "reviewer" to 1), reaches.mapValues { it.value.queuedTasks }.filterValues { it > 0 })
        assertEquals(mapOf("analyst" to 1), reaches.mapValues { it.value.queuedAnalyses }.filterValues { it > 0 })
    }

    private fun registerAll() {
        listOf("kotlin-backend", "reviewer", "spare", GoalPlannerRegistrar.PLANNER).forEach { registerAgent.execute(testAgent(name = it, resource = "claude-main")) }
        registerAgent.execute(testAgent(name = "special", resource = "claude-main", fallback = "kotlin-backend"))
        registerAgent.execute(testAnalyst())
    }

    private fun activate(project: Project, agent: String) = projectRepository.setActiveRevision(project.id, testProjects.addRevision(project, agent).id)

    private fun turnOn(project: Project, reviewer: String, enabled: Boolean) =
        autoMergeRepository.savePolicy(project.id, AutoMergePolicy.DEFAULT.copy(enabled = enabled, reviewer = reviewer, version = 1), Instant.EPOCH)

    private fun insertAnalysis(project: Project, status: String) {
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at) values (?, ?, ?, 1, 'analyst', ?, now(6))")
            .params("ana_${project.id.value.takeLast(20)}", project.repository.name, project.id.value, status).update()
    }

    private fun describe(reaches: Map<String, AgentReach>, name: String): String =
        reaches.getValue(name).repositories.sortedBy { it.repository.name }.joinToString { "${it.repository.name} ${it.duties.joinToString("+")}" }
}
