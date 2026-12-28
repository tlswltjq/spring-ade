package com.ade.application

import com.ade.FakeVerificationWorkspaces
import com.ade.ProjectAppTest
import com.ade.domain.Check
import com.ade.domain.CheckResult
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Project
import com.ade.domain.ProjectBlocker
import com.ade.domain.ProjectChangedException
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectState
import com.ade.domain.ProjectStateException
import com.ade.domain.ProjectVerification
import com.ade.domain.RevisionNotFoundException
import com.ade.domain.RevisionNotVerifiedException
import com.ade.domain.TaskPreparationException
import com.ade.domain.VerificationNotFoundException
import com.ade.domain.VerificationStatus
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class VerifyProjectTest(
    @param:Autowired private val saveProjectSettings: SaveProjectSettings,
    @param:Autowired private val startVerification: StartVerification,
    @param:Autowired private val runNextVerification: RunNextVerification,
    @param:Autowired private val cancelVerification: CancelVerification,
    @param:Autowired private val finishInterruptedVerifications: FinishInterruptedVerifications,
    @param:Autowired private val activateProject: ActivateProject,
    @param:Autowired private val pauseProject: PauseProject,
    @param:Autowired private val projectBlocker: ProjectBlocker,
) : ProjectAppTest() {
    @Test
    @DisplayName("설정의 검증을 모든 폴더에서 실행하고, 통과하면 확인한 commit과 image를 적는다. 첫 확인이 끝나면 초안으로 돌아온다")
    fun succeeds() {
        val project: Project = createProject()
        val checks: List<Check> = listOf(Check(listOf("auth", "order"), "./gradlew test", Duration.ofMinutes(5)), Check(listOf("web"), "npm test", Duration.ofMinutes(5)))
        val revision: ProjectRevision = saveProjectSettings.execute(viewer, project.id, settings("develop", setupProfile = "other-image", checks = checks), project.version)
        checkRunner.behavior = { CheckResult(passed = true, image = "other-image@sha256:abc") }

        startVerification.execute(viewer, project.id, revision.id, activate = false)
        assertEquals("VERIFYING QUEUED", describe(project, revision))
        runNextVerification.execute()

        assertEquals("DRAFT SUCCEEDED", describe(project, revision))
        assertEquals(listOf("${project.repository.name} develop"), workspaces.prepared)
        assertEquals(listOf("other-image auth: ./gradlew test", "other-image order: ./gradlew test", "other-image web: npm test"), checkRunner.ran)
        val verification: ProjectVerification = checkNotNull(latestVerification(revision))
        assertEquals("${FakeVerificationWorkspaces.COMMIT} sha256:abc null", "${verification.baseCommit} ${verification.imageDigest} ${verification.reason}")
        assertEquals(listOf(verification.id), workspaces.removed)
        assertTrue("VERIFY_REQUEST" in audits(project))
        assertEquals(emptyList<String>(), comments.written)
    }

    @Test
    @DisplayName("실행하는 동안 모든 폴더 가운데 몇 번째인지 보이고, 끝나거나 실패하면 없다")
    fun showsProgress() {
        val project: Project = createProject()
        val checks: List<Check> = listOf(Check(listOf("auth", "order"), "make test", Duration.ofMinutes(5)), Check(listOf("web"), "npm test", Duration.ofMinutes(5)))
        val revision: ProjectRevision = saveProjectSettings.execute(viewer, project.id, settings(checks = checks), project.version)
        fun progress(): String? = latestVerification(revision)?.progress?.let { "${it.number}/${it.total} ${it.directory}" }
        val seen: MutableList<String?> = mutableListOf()
        fun run(passed: (Int) -> Boolean) {
            seen.clear()
            startVerification.execute(viewer, project.id, revision.id, activate = false)
            seen += progress()
            checkRunner.behavior = {
                seen += progress()
                CheckResult(passed = passed(seen.size), reason = "exit 1")
            }
            runNextVerification.execute()
            seen += progress()
        }

        run { true }
        assertEquals(listOf(null, "1/3 auth", "2/3 order", "3/3 web", null), seen)
        run { it < 3 }
        assertEquals(listOf(null, "1/3 auth", "2/3 order", null), seen)
        assertEquals(0, jdbcClient.sql("select count(*) from check_progress").query(Int::class.java).single())
    }

    @Test
    @DisplayName("검증이 실패하면 남은 것을 실행하지 않고 폴더와 이유, 출력의 끝을 적는다. 폴더가 없어도 실패다")
    fun fails() {
        val project: Project = createProject()
        val revision: ProjectRevision = saveProjectSettings.execute(viewer, project.id, settings(checks = listOf(Check(listOf("auth", "order"), "make test", Duration.ofMinutes(5)))), 0)
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 2", output = "LoginTest 실패") }

        startVerification.execute(viewer, project.id, revision.id, activate = false)
        runNextVerification.execute()

        assertEquals("DRAFT FAILED", describe(project, revision))
        assertEquals("검증에 실패했습니다. auth에서 make test: exit 2\nLoginTest 실패", latestVerification(revision)?.reason)
        assertEquals(1, checkRunner.ran.size)

        checkRunner.behavior = { null }
        startVerification.execute(viewer, project.id, revision.id, activate = false)
        runNextVerification.execute()
        assertEquals("기준 브랜치에 auth 폴더가 없거나 비어 있습니다.", latestVerification(revision)?.reason)
    }

    @Test
    @DisplayName("저장소를 받지 못했거나 환경을 준비하지 못하면 그 이유로 실패한다. 모르는 오류의 내용은 보이지 않는다")
    fun failsToPrepare() {
        val project: Project = createProject()
        val revision: ProjectRevision = testProjects.addRevision(project)
        fun run(): String? {
            submit(project, revision)
            runNextVerification.execute()
            return latestVerification(revision)?.takeIf { it.status == VerificationStatus.FAILED }?.reason
        }

        workspaces.onPrepare = { throw TaskPreparationException("저장소를 받지 못했습니다.", "secret") }
        assertEquals("저장소를 받지 못했습니다.", run())
        workspaces.onPrepare = { throw IllegalStateException("secret") }
        assertEquals("확인을 실행하지 못했습니다. 이유는 서버의 로그에 있습니다.", run())
        workspaces.onPrepare = {}
        agentContainers.onPrepare = { throw IllegalStateException("secret") }
        assertTrue(run().orEmpty().startsWith("실행 환경을 준비하지 못했습니다."))
        assertEquals(ProjectState.DRAFT, get(project).state)
    }

    @Test
    @DisplayName("같은 설정을 두 번 맡겨도 하나다. 다른 프로젝트의 설정이나 새 설정이 있는 전의 설정은 맡지 않는다")
    fun queuesOnce() {
        val project: Project = createProject()
        val old: ProjectRevision = testProjects.addRevision(project)
        val revision: ProjectRevision = testProjects.addRevision(project)

        assertEquals(submit(project, revision).id, submit(project, revision).id)
        assertThrows(ProjectChangedException::class.java) { submit(project, old) }
        assertThrows(RevisionNotFoundException::class.java) { submit(project, testProjects.addRevision(createProject())) }
        val blocked: Project = createProject(ProjectState.BLOCKED)
        assertThrows(ProjectStateException::class.java) { submit(blocked, testProjects.addRevision(blocked)) }
    }

    @Test
    @DisplayName("기다리는 확인을 취소하면 실행하지 않고, 도는 확인을 취소하면 늦게 나온 결과를 쓰지 않는다")
    fun cancels() {
        val project: Project = createProject()
        val revision: ProjectRevision = testProjects.addRevision(project)

        cancelVerification.execute(viewer, project.id, submit(project, revision).id)
        runNextVerification.execute()
        assertEquals("DRAFT CANCELED", describe(project, revision))
        assertEquals(emptyList<String>(), checkRunner.ran)

        val running: ProjectVerification = submit(project, revision)
        checkRunner.behavior = {
            assertEquals("VERIFYING RUNNING", describe(project, revision))
            cancelVerification.execute(viewer, project.id, running.id)
            CheckResult(passed = true)
        }
        runNextVerification.execute()
        assertEquals("DRAFT CANCELED", describe(project, revision))
        assertEquals("사람이 취소했습니다.", latestVerification(revision)?.reason)
        // 이미 끝났으면 그대로다.
        cancelVerification.execute(viewer, project.id, running.id)
        assertThrows(VerificationNotFoundException::class.java) { cancelVerification.execute(viewer, createProject().id, running.id) }
    }

    @Test
    @DisplayName("확인하는 중에 서버가 멈췄으면 끊긴 것으로 끝내고 초안으로 돌린다. 기다리던 것은 그대로 둔다")
    fun endsInterrupted() {
        val (stopped: Project, waiting: Project) = listOf(createProject(), createProject())
        val (first: ProjectRevision, second: ProjectRevision) = listOf(testProjects.addRevision(stopped), testProjects.addRevision(waiting))
        submit(stopped, first)
        submit(waiting, second)
        checkRunner.behavior = { throw InterruptedException() }
        assertThrows(InterruptedException::class.java) { runNextVerification.execute() }
        Thread.interrupted()
        assertEquals("VERIFYING RUNNING", describe(stopped, first))

        assertEquals(1, finishInterruptedVerifications.execute())

        assertEquals("DRAFT INTERRUPTED", describe(stopped, first))
        assertEquals("VERIFYING QUEUED", describe(waiting, second))
    }

    @Test
    @DisplayName("쓰던 프로젝트의 새 설정이 실패하고 그사이 더 새 설정을 맡겨도, 늦게 끝난 전의 확인으로 활성화되지 않는다")
    fun ignoresLateResult() {
        val project: Project = createProject(ProjectState.READY)
        val failed: ProjectRevision = saveProjectSettings.execute(viewer, project.id, settings("old"), project.version)
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        startVerification.execute(viewer, project.id, failed.id, activate = false)
        runNextVerification.execute()
        assertEquals("READY FAILED", describe(project, failed))
        assertThrows(RevisionNotVerifiedException::class.java) { activateProject.execute(viewer, project.id, failed.id, get(project).version) }

        val late: ProjectVerification = startVerification.execute(viewer, project.id, failed.id, activate = false)
        lateinit var newest: ProjectRevision
        checkRunner.behavior = {
            newest = saveProjectSettings.execute(viewer, project.id, settings("new"), get(project).version)
            startVerification.execute(viewer, project.id, newest.id, activate = false)
            CheckResult(passed = true)
        }
        runNextVerification.execute()

        assertEquals(VerificationStatus.CANCELED, verificationRepository.find(project.id, late.id)?.status)
        assertEquals("READY QUEUED", describe(project, newest))
        for (revision: ProjectRevision in listOf(failed, newest)) {
            assertThrows(RevisionNotVerifiedException::class.java) { activateProject.execute(viewer, project.id, revision.id, get(project).version) }
        }
        assertEquals(project.activeRevisionId, get(project).activeRevisionId)

        checkRunner.behavior = { CheckResult(passed = true) }
        runNextVerification.execute()
        activateProject.execute(viewer, project.id, newest.id, get(project).version)
        assertEquals(newest.id, get(project).activeRevisionId)
    }

    @Test
    @DisplayName("맡긴 뒤에 프로젝트가 막히면 저장소의 명령을 실행하지 않는다")
    fun skipsBlocked() {
        val project: Project = createProject()
        val revision: ProjectRevision = testProjects.addRevision(project)
        submit(project, revision)
        gitHub.remove(project.repository.id)
        jdbcClient.sql("update project set state = 'BLOCKED', blocked_reason = '이유' where id = ?").param(project.id.value).update()

        runNextVerification.execute()

        assertEquals("BLOCKED CANCELED", describe(project, revision))
        assertEquals(emptyList<String>(), workspaces.prepared)
        assertNull(latestVerification(revision)?.startedAt)
    }

    @Test
    @DisplayName("확인하는 중에 프로젝트가 막히면 그만두고, 늦게 나온 결과를 적지 않는다")
    fun stopsWhenBlocked() {
        val project: Project = createProject()
        val revision: ProjectRevision = testProjects.addRevision(project)
        submit(project, revision)
        workspaces.onPrepare = { projectBlocker.block(project.id, "이유") }

        runNextVerification.execute()

        assertEquals("BLOCKED CANCELED", describe(project, revision))
        assertEquals("저장소를 볼 권한을 잃어 그만두었습니다.", latestVerification(revision)?.reason)
        assertEquals(emptyList<String>(), checkRunner.ran)
    }

    @Test
    @DisplayName("GitHub에 닿지 않아 확인하지 못했으면 그렇게 적는다")
    fun tellsGitHubFailure() {
        val project: Project = createProject()
        val revision: ProjectRevision = testProjects.addRevision(project)
        submit(project, revision)
        workspaces.onPrepare = { throw GitHubUnavailableException("닿지 않는다") }

        runNextVerification.execute()

        assertEquals("GitHub에 닿지 않거나 호출 한도에 걸려 그만두었습니다. 다시 맡겨 주세요.", latestVerification(revision)?.reason)
    }

    @Test
    @DisplayName("통과하면 시작하라고 맡기면 통과한 뒤 바로 활성화한다. 확인만 맡긴 것에도 더할 수 있다. 통과하지 못하면 그대로 둔다")
    fun activatesWhenPassed() {
        val project: Project = createProject()
        val revision: ProjectRevision = testProjects.addRevision(project)
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        startVerification.execute(viewer, project.id, revision.id, activate = true)
        runNextVerification.execute()
        assertEquals("DRAFT FAILED", describe(project, revision))

        checkRunner.behavior = { CheckResult(passed = true) }
        val asked: ProjectVerification = startVerification.execute(viewer, project.id, revision.id, activate = false)
        val added: ProjectVerification = startVerification.execute(viewer, project.id, revision.id, activate = true)
        assertEquals("null ${asked.id} ${viewer.userId}", "${asked.activateBy} ${added.id} ${added.activateBy}")
        runNextVerification.execute()
        assertEquals("READY SUCCEEDED", describe(project, revision))
        assertEquals(revision.id, get(project).activeRevisionId)
        assertTrue("ACTIVATE" in audits(project), audits(project).toString())

        // 쓰던 프로젝트도 새 설정이 통과하면 바꾼다.
        val next: ProjectRevision = testProjects.addRevision(project)
        startVerification.execute(viewer, project.id, next.id, activate = true)
        assertEquals(revision.id, get(project).activeRevisionId)
        runNextVerification.execute()
        assertEquals(next.id, get(project).activeRevisionId)
    }

    @Test
    @DisplayName("확인하는 사이에 멈췄거나, 새 설정을 저장했거나, GitHub에 닿지 않으면 통과해도 활성화하지 않는다. 결과는 남아 사람이 시작할 수 있다")
    fun keepsWhenChanged() {
        fun run(state: ProjectState, change: (Project) -> Unit): String {
            val project: Project = createProject(state)
            val revision: ProjectRevision = testProjects.addRevision(project)
            startVerification.execute(viewer, project.id, revision.id, activate = true)
            checkRunner.behavior = {
                change(project)
                CheckResult(passed = true)
            }
            runNextVerification.execute()
            return "${describe(project, revision)} ${get(project).activeRevisionId == revision.id}"
        }

        assertEquals("PAUSED SUCCEEDED false", run(ProjectState.READY) { pauseProject.execute(viewer, it.id, get(it).version) })
        assertEquals("READY SUCCEEDED false", run(ProjectState.READY) { testProjects.addRevision(it) })
        comments.onCurrentTime = { throw GitHubUnavailableException("닿지 않는다") }
        assertEquals("DRAFT SUCCEEDED false", run(ProjectState.DRAFT) {})
    }

    private fun describe(project: Project, revision: ProjectRevision): String = "${get(project).state} ${latestVerification(revision)?.status}"
}
