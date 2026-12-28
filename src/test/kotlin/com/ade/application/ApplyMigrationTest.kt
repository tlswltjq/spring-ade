package com.ade.application

import com.ade.MySqlTestConfiguration
import com.ade.TestProjects
import com.ade.domain.AnalysisStatus
import com.ade.domain.MappingPreview
import com.ade.domain.MigrationConflictException
import com.ade.domain.MigrationMapping
import com.ade.domain.MigrationNotice
import com.ade.domain.MigrationPreview
import com.ade.domain.MigrationProblem
import com.ade.domain.MigrationRunningException
import com.ade.domain.Project
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.ProjectState
import com.ade.domain.TaskStatus
import com.ade.domain.Viewer
import com.ade.testAnalyst
import com.ade.storage.IssueRequestRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 설정 파일로 쓰던 때의 기록을 프로젝트로 옮긴다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7"])
class ApplyMigrationTest(
    @param:Autowired private val previewMigration: PreviewMigration,
    @param:Autowired private val applyMigration: ApplyMigration,
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val issueRequestRepository: IssueRequestRepository,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()

    @BeforeEach
    fun insertOldRecords() {
        listOf("issue_request", "issue_watch", "reply", "pull_request", "task_prior", "task", "analysis").forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAnalyst())
        task("tsk_queued", "octo/old", 1, "QUEUED")
        task("tsk_opened", "octo/old", 2, "PR_OPENED")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, conflicted, person_commits, opened_at) values ('tsk_opened', 9, 'OPEN', false, 0, now(6))").update()
        task("tsk_failed", "octo/old", 3, "FAILED")
        task("tsk_other", "octo/other", 1, "QUEUED")
        analysis("ana_queued", "octo/old", 1, "QUEUED")
        analysis("ana_done", "octo/old", 2, "SUCCEEDED")
        jdbcClient.sql("insert into reply (id, repo, issue_number, body, created_at) values ('cmt_1', 'octo/old', 1, '답', now(6)), ('cmt_2', 'octo/other', 1, '답', now(6))").update()
        jdbcClient.sql(
            "insert into issue_request (comment_url, task_id, created_at) values ('https://github.com/octo/old/issues/1#issuecomment-1', 'tsk_queued', now(6)), " +
                "('https://github.com/octo/old/issues/4#issuecomment-2', null, now(6)), ('https://github.com/octo/other/issues/1#issuecomment-3', null, now(6))",
        ).update()
        jdbcClient.sql("insert into issue_watch (repo, started_at, read_until) values ('octo/old', '2026-01-01 00:00:00', '2026-01-02 00:00:00'), ('octo/other', '2026-01-01 00:00:00', '2026-01-03 00:00:00')").update()
    }

    @Test
    @DisplayName("미리 보기는 이름마다 기록의 수와 알릴 것, 연결하지 않은 이름을 보여 주고 아무것도 바꾸지 않는다")
    fun previews() {
        val project: Project = testProjects.create(viewer, name = "octo/new")
        val before: List<String> = snapshot()

        val preview: MigrationPreview = previewMigration.execute(viewer, listOf(MigrationMapping("octo/old", project.id)))

        assertTrue(preview.canApply)
        val old: MappingPreview = preview.mappings.single()
        assertEquals(mapOf(TaskStatus.QUEUED to 1, TaskStatus.PR_OPENED to 1, TaskStatus.FAILED to 1), old.records.tasks)
        assertEquals(mapOf(AnalysisStatus.QUEUED to 1, AnalysisStatus.SUCCEEDED to 1), old.records.analyses)
        assertEquals(listOf(1, 2), listOf(old.records.openPullRequests, old.records.unfinished))
        assertTrue(old.records.watched)
        assertEquals(setOf(MigrationNotice.RENAMED), old.notices)
        assertEquals(listOf("octo/other"), preview.unmapped.map { it.name })
        assertEquals(before, snapshot())
    }

    @Test
    @DisplayName("적은 이름의 기록만 옮긴다. 끝나지 않은 것에는 지금의 설정을 적고 댓글을 읽던 곳을 이어받는다. 두 번 옮겨도 같다")
    fun appliesTwice() {
        val project: Project = testProjects.create(viewer, name = "octo/old")
        val mappings: List<MigrationMapping> = listOf(MigrationMapping("octo/old", project.id))
        val updatedAt: List<String> = rows("select concat(id, updated_at) from task order by id")

        assertEquals(listOf(3 to 2), applyMigration.execute(viewer, mappings).map { it.tasks to it.analyses })

        val pinned: String = checkNotNull(project.activeRevisionId).value
        assertEquals(
            listOf("tsk_failed ${project.id.value} -", "tsk_opened ${project.id.value} $pinned", "tsk_other - -", "tsk_queued ${project.id.value} $pinned"),
            rows("select concat_ws(' ', id, ifnull(project_id, '-'), ifnull(revision_id, '-')) from task order by id"),
        )
        assertEquals(
            listOf("ana_done ${project.id.value} -", "ana_queued ${project.id.value} $pinned"),
            rows("select concat_ws(' ', id, ifnull(project_id, '-'), ifnull(revision_id, '-')) from analysis order by id"),
        )
        assertEquals(listOf("cmt_1"), rows("select id from reply where project_id = '${project.id.value}'"))
        assertEquals(listOf("issues/1#issuecomment-1", "issues/4#issuecomment-2"), rows("select comment_key from issue_request where project_id = '${project.id.value}' order by comment_key"))
        assertEquals(listOf("2026-01-01 2026-01-02"), watch(project))
        assertEquals(updatedAt, rows("select concat(id, updated_at) from task order by id"))

        // 옮긴 뒤에 더 읽은 곳을 되돌리지 않는다.
        jdbcClient.sql("update project set read_until = '2026-01-05 00:00:00' where id = ?").param(project.id.value).update()
        val before: List<String> = snapshot()
        assertEquals(listOf(0 to 0), applyMigration.execute(viewer, mappings).map { it.tasks to it.analyses })
        assertEquals(before, snapshot())
        assertEquals(listOf("2026-01-01 2026-01-05"), watch(project))
        assertEquals(listOf("MIGRATE"), rows("select action from project_audit where project_id = '${project.id.value}'"))
    }

    @Test
    @DisplayName("이름이 바뀐 저장소의 기록을 하나씩 옮기는 사이에도, 아직 옮기지 않은 이름으로 이미 한 댓글을 알아본다")
    fun recognizesHandledBetweenMoves() {
        val project: Project = testProjects.create(viewer, name = "octo/new")
        jdbcClient.sql("insert into issue_request (comment_url, created_at) values ('https://github.com/octo/other/issues/9#issuecomment-99', now(6))").update()

        applyMigration.execute(viewer, listOf(MigrationMapping("octo/old", project.id)))

        assertTrue(issueRequestRepository.exists(project.ref, "https://github.com/octo/new/issues/9#issuecomment-99"))
        assertFalse(issueRequestRepository.exists(project.ref, "https://github.com/octo/new/issues/9#issuecomment-98"))
    }

    @Test
    @DisplayName("실행 중인 일이 있거나, 이름을 두 번 적었거나, 프로젝트가 활성화되지 않았거나, 진행 중인 일이 겹치면 하나도 옮기지 않는다")
    fun refuses() {
        val project: Project = testProjects.create(viewer)
        val second: Project = testProjects.create(viewer)
        val old = MigrationMapping("octo/old", project.id)
        val before: List<String> = snapshot()

        assertRefused(MigrationProblem.DUPLICATE_NAME, old, MigrationMapping("octo/old", second.id))
        assertRefused(MigrationProblem.PROJECT_NOT_ACTIVE, MigrationMapping("octo/old", testProjects.create(viewer, ProjectState.DRAFT).id))
        // 두 이름의 이슈 1이 모두 끝나지 않았다.
        assertRefused(MigrationProblem.ACTIVE_OVERLAP, old, MigrationMapping("octo/other", project.id))
        assertThrows(ProjectNotFoundException::class.java) { applyMigration.execute(testProjects.viewer(), listOf(old)) }
        assertThrows(ProjectNotFoundException::class.java) { previewMigration.execute(testProjects.viewer(), listOf(old)) }
        assertEquals(before, snapshot())

        testProjects.insertTask(second, "QUEUED", issue = 1)
        assertRefused(MigrationProblem.ACTIVE_OVERLAP, MigrationMapping("octo/old", second.id))
        jdbcClient.sql("update task set status = 'RUNNING' where id = 'tsk_queued'").update()
        assertThrows(MigrationRunningException::class.java) { applyMigration.execute(viewer, listOf(old)) }
        assertFalse(previewMigration.execute(viewer, listOf(old)).canApply)
        assertEquals(listOf("0"), rows("select count(*) from task where project_id = '${project.id.value}'"))
    }

    @Test
    @DisplayName("이미 멈춘 적이 있는 프로젝트면 댓글을 읽던 곳은 옮기지 않는다. 멈춘 사이에 쓴 댓글을 하지 않는다")
    fun keepsWatchOfPaused() {
        val project: Project = testProjects.create(viewer, ProjectState.PAUSED)
        jdbcClient.sql("insert into project_audit (project_id, action, detail, created_at) values (?, 'PAUSE', '멈췄다', now(6))").param(project.id.value).update()
        val before: List<String> = watch(project)
        val mappings: List<MigrationMapping> = listOf(MigrationMapping("octo/old", project.id))

        assertTrue(MigrationNotice.WATCH_KEPT in previewMigration.execute(viewer, mappings).mappings.single().notices)
        applyMigration.execute(viewer, mappings)

        assertEquals(before, watch(project))
    }

    private fun assertRefused(problem: MigrationProblem, vararg mappings: MigrationMapping) {
        val preview: MigrationPreview = previewMigration.execute(viewer, mappings.toList())
        assertTrue(preview.mappings.any { problem in it.problems }, preview.mappings.map { it.problems }.toString())
        assertThrows(MigrationConflictException::class.java) { applyMigration.execute(viewer, mappings.toList()) }
    }

    private fun task(id: String, repo: String, issue: Int, status: String) {
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, ?, ?, 'main', ?, '2026-01-01', '2026-01-01')").params(id, repo, issue, status).update()
    }

    private fun analysis(id: String, repo: String, issue: Int, status: String) {
        jdbcClient.sql("insert into analysis (id, repo, issue_number, agent_name, status, created_at) values (?, ?, ?, 'analyst', ?, '2026-01-01')").params(id, repo, issue, status).update()
    }

    private fun watch(project: Project): List<String> = rows("select concat(date(watch_from), ' ', date(read_until)) from project where id = '${project.id.value}'")

    // 옮기면 바뀌는 것 모두.
    private fun snapshot(): List<String> = listOf("task", "analysis", "reply").flatMap { rows("select concat_ws(' ', id, repo, project_id) from $it order by id") } +
        rows("select concat_ws(' ', comment_url, project_id) from issue_request order by comment_url") + rows("select concat_ws(' ', repo, read_until, project_id) from issue_watch order by repo")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()
}
