package com.ade.domain

import com.ade.MySqlTestConfiguration
import com.ade.TestProjects
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class)
@SpringBootTest
class ProjectMoverTest(
    @param:Autowired private val projectMover: ProjectMover,
    @param:Autowired private val projectAccess: ProjectAccess,
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()

    @Test
    @DisplayName("활성화, 멈춤, 다시 시작, 막힘을 옮기고, 멈춘 사이의 댓글을 보지 않게 볼 때를 다시 정한다")
    fun moves() {
        val project: Project = testProjects.create(viewer, state = ProjectState.DRAFT)
        val revision: ProjectRevision = testProjects.addRevision(project)

        projectMover.activate(project.id, revision.id, version(project), at(1), viewer.userId)
        assertEquals("READY 2026-01-01T00:01:00Z", describe(project))
        projectMover.pause(project.id, version(project), viewer.userId)
        projectMover.resume(project.id, version(project), at(5), viewer.userId)
        assertEquals("READY 2026-01-01T00:05:00Z", describe(project))
        // 일을 맡는 채로 설정만 바꾸면 그대로 이어서 읽는다.
        projectMover.activate(project.id, testProjects.addRevision(project).id, version(project), at(9), viewer.userId)
        assertEquals("READY 2026-01-01T00:05:00Z", describe(project))

        assertTrue(projectMover.block(project.id, "설치를 지웠다"))
        assertFalse(projectMover.block(project.id, "다시"))
        assertEquals("설치를 지웠다", get(project).blockedReason)
        projectMover.unblock(project.id, viewer.userId)
        assertEquals(ProjectState.PAUSED, get(project).state)
        assertNull(get(project).blockedReason)
        assertEquals(
            listOf("ACTIVATE", "PAUSE", "RESUME", "ACTIVATE", "BLOCK", "UNBLOCK"),
            jdbcClient.sql("select action from project_audit where project_id = ? order by id").param(project.id.value).query(String::class.java).list(),
        )
    }

    @Test
    @DisplayName("화면을 연 뒤에 바뀌었거나, 지금 상태에서 할 수 없으면 바꾸지 않는다")
    fun rejects() {
        val project: Project = testProjects.create(viewer, state = ProjectState.DRAFT)
        val old: Int = version(project)
        assertThrows(ProjectStateException::class.java) { projectMover.pause(project.id, old, viewer.userId) }
        assertThrows(ProjectStateException::class.java) { projectMover.restore(project.id, viewer.userId) }
        projectMover.startVerifying(project.id)
        assertThrows(ProjectChangedException::class.java) { projectMover.archive(project.id, old, viewer.userId) }

        projectMover.block(project.id, "멈춘 설치")
        // 막힌 뒤에 늦게 끝난 확인이 상태를 되돌리지 않는다.
        projectMover.finishVerifying(project.id)
        assertEquals(ProjectState.BLOCKED, get(project).state)
        projectMover.unblock(project.id, viewer.userId)
        assertEquals(ProjectState.DRAFT, get(project).state)
    }

    @Test
    @DisplayName("진행 중인 작업이 있으면 보관하지 않는다. 보관한 것은 막지 않고, 되살리면 초안이다")
    fun archives() {
        val project: Project = testProjects.create(viewer, state = ProjectState.READY)
        testProjects.insertTask(project, status = "QUEUED")
        assertThrows(ProjectBusyException::class.java) { projectMover.archive(project.id, version(project), viewer.userId) }
        jdbcClient.sql("update task set status = 'CANCELED' where project_id = ?").param(project.id.value).update()

        projectMover.archive(project.id, version(project), viewer.userId)
        assertFalse(projectMover.block(project.id, "설치를 지웠다"))
        projectMover.restore(project.id, viewer.userId)
        assertEquals(ProjectState.DRAFT, get(project).state)

        // 막혔다 풀려도 초안이다. 다시 확인하고 활성화해야 한다.
        projectMover.block(project.id, "설치를 멈췄다")
        projectMover.unblock(project.id, viewer.userId)
        assertEquals(ProjectState.DRAFT, get(project).state)
    }

    // 댓글로 온 답은 프로젝트를 잠근 뒤 작업을, 작업을 꺼내는 쪽은 작업을 잠근 뒤 프로젝트를 잠근다.
    @Test
    @DisplayName("작업과 프로젝트를 다른 차례로 잠그는 둘 사이에 멈추기가 끼어 MySQL이 끊어도 다시 해서 멈춘다")
    fun retriesOnDeadlock() {
        val project: Project = testProjects.create(viewer)
        val task: String = testProjects.insertTask(project, "QUEUED")
        fun lockTask() = jdbcClient.sql("update task set updated_at = updated_at + interval 1 second where id = ?").param(task).update()
        fun lockProject() = jdbcClient.sql("select id from project where id = ? for share").param(project.id.value).query(String::class.java).single()
        val held = CountDownLatch(2)
        val queued = CountDownLatch(1)
        fun hold(first: () -> Any, second: () -> Any): Callable<Unit> = Callable {
            transactionTemplate.executeWithoutResult {
                first()
                held.countDown()
                check(queued.await(30, TimeUnit.SECONDS))
                second()
            }
        }

        Executors.newFixedThreadPool(3).use { pool ->
            val others: List<Future<Unit>> = listOf(hold(::lockTask, ::lockProject), hold(::lockProject, ::lockTask)).map { pool.submit(it) }
            held.await()
            val pausing: Future<*> = pool.submit { projectMover.pause(project.id, version(project), viewer.userId) }
            // 프로젝트를 기다리는 줄에 선 뒤에 나머지 둘이 서로의 것을 잠근다. 줄에 섰는지는 테스트의 권한으로 볼 수 없어 잠시 기다린다.
            Thread.sleep(500)
            queued.countDown()
            (others + pausing).forEach { it.get(30, TimeUnit.SECONDS) }
        }

        assertEquals(ProjectState.PAUSED, get(project).state)
    }

    @Test
    @DisplayName("다른 사람의 프로젝트는 없는 것과 같다")
    fun hidesOthers() {
        val project: Project = testProjects.create(testProjects.viewer(), state = ProjectState.READY)

        assertThrows(ProjectNotFoundException::class.java) { projectAccess.get(viewer, project.id) }
        assertEquals(emptyList<ProjectId>(), projectAccess.findAll(viewer).map { it.id })
    }

    private fun get(project: Project): Project = projectAccess.get(viewer, project.id)

    private fun version(project: Project): Int = get(project).version

    private fun describe(project: Project): String = get(project).let { "${it.state} ${it.watchFrom}" }

    private fun at(minute: Long): Instant = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(minute * 60)
}
