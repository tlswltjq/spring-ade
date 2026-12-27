package com.ade.application

import com.ade.FakePullRequestComments
import com.ade.ProjectAppTest
import com.ade.domain.GitHubRepository
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.InstallationStatus
import com.ade.domain.Project
import com.ade.domain.ProjectBusyException
import com.ade.domain.ProjectChangedException
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectState
import com.ade.domain.ProjectStateException
import com.ade.domain.RecheckId
import com.ade.domain.RecheckResult
import com.ade.domain.RepositoryAccessLostException
import com.ade.domain.RevisionNotVerifiedException
import com.ade.domain.VerificationStatus
import com.ade.domain.Viewer
import com.ade.storage.InstallationRepository
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

// 활성화, 멈춤과 다시 시작, 보관과 되살리기, 막힌 것을 다시 확인하기.
class ActivateProjectTest(
    @param:Autowired private val activateProject: ActivateProject,
    @param:Autowired private val pauseProject: PauseProject,
    @param:Autowired private val resumeProject: ResumeProject,
    @param:Autowired private val archiveProject: ArchiveProject,
    @param:Autowired private val restoreProject: RestoreProject,
    @param:Autowired private val recheckProject: RecheckProject,
    @param:Autowired private val getRecheckResult: GetRecheckResult,
    @param:Autowired private val getProjectOverview: GetProjectOverview,
    @param:Autowired private val runNextVerification: RunNextVerification,
    @param:Autowired private val installationRepository: InstallationRepository,
) : ProjectAppTest() {
    @Test
    @DisplayName("확인에 성공한 마지막 설정으로만 활성화하고, GitHub의 시각부터 댓글을 본다")
    fun activates() {
        val project: Project = createProject()
        val unverified: ProjectRevision = testProjects.addRevision(project)
        assertThrows(RevisionNotVerifiedException::class.java) { activate(project, unverified) }
        val verified: ProjectRevision = verify(project)

        assertThrows(ProjectChangedException::class.java) { activateProject.execute(viewer, project.id, verified.id, get(project).version - 1) }
        activate(project, verified)

        assertEquals("READY ${verified.id} ${FakePullRequestComments.CURRENT_TIME}", get(project).let { "${it.state} ${it.activeRevisionId} ${it.watchFrom}" })
        // 다시 확인했는데 실패했으면 전에 성공한 것으로 활성화하지 않는다.
        submit(project, verified)
        workspaces.onPrepare = { error("실패") }
        runNextVerification.execute()
        assertThrows(RevisionNotVerifiedException::class.java) { activate(project, verified) }
        assertEquals(verified.id, get(project).activeRevisionId)
    }

    @Test
    @DisplayName("GitHub의 시각을 읽지 못하면 활성화하지 않고, 다시 시작하지도 않는다")
    fun needsGitHubTime() {
        val project: Project = createProject()
        val verified: ProjectRevision = verify(project)
        comments.onCurrentTime = { throw GitHubUnavailableException("닿지 않는다") }
        assertThrows(GitHubUnavailableException::class.java) { activate(project, verified) }
        comments.onCurrentTime = { throw IllegalStateException("404") }
        assertThrows(RepositoryAccessLostException::class.java) { activate(project, verified) }
        assertEquals("DRAFT null null", get(project).let { "${it.state} ${it.activeRevisionId} ${it.watchFrom}" })

        val paused: Project = createProject(ProjectState.PAUSED)
        assertThrows(RepositoryAccessLostException::class.java) { resumeProject.execute(viewer, paused.id, paused.version) }
        assertEquals(ProjectState.PAUSED, get(paused).state)
    }

    @Test
    @DisplayName("시각을 묻는 사이에 새 설정을 저장했으면 활성화하지 않는다")
    fun rejectsChangedMeanwhile() {
        val project: Project = createProject()
        val verified: ProjectRevision = verify(project)
        comments.onCurrentTime = { testProjects.addRevision(project) }

        assertThrows(RevisionNotVerifiedException::class.java) { activate(project, verified) }
        assertEquals(ProjectState.DRAFT, get(project).state)
    }

    @Test
    @DisplayName("멈추고 다시 시작하면 GitHub의 지금 시각부터 댓글을 본다. 저장소를 볼 수 없으면 다시 시작하지 않는다")
    fun pausesAndResumes() {
        val project: Project = createProject(ProjectState.READY)
        pauseProject.execute(viewer, project.id, project.version)
        assertEquals(ProjectState.PAUSED, get(project).state)
        assertThrows(ProjectChangedException::class.java) { resumeProject.execute(viewer, project.id, project.version) }

        installationRepository.markInaccessible(project.repository.id, Instant.EPOCH)
        assertThrows(RepositoryAccessLostException::class.java) { resumeProject.execute(viewer, project.id, get(project).version) }
        installationRepository.save(project.repository, Instant.EPOCH)
        resumeProject.execute(viewer, project.id, get(project).version)

        assertEquals("READY ${FakePullRequestComments.CURRENT_TIME}", get(project).let { "${it.state} ${it.watchFrom}" })
    }

    @Test
    @DisplayName("다시 시작하는 화면을 연 뒤에 새 설정을 적용했거나 저장했으면 거절한다. 화면에 적힌 것과 다른 설정으로 시작하지 않는다")
    fun resumesOnlyShownSettings() {
        val shown: Project = createProject(ProjectState.PAUSED)
        val verified: ProjectRevision = verify(shown)
        assertThrows(ProjectChangedException::class.java) { resumeProject.execute(viewer, shown.id, shown.version) }

        activate(shown, verified)
        pauseProject.execute(viewer, shown.id, get(shown).version)
        assertThrows(ProjectChangedException::class.java) { resumeProject.execute(viewer, shown.id, shown.version) }
        assertEquals("PAUSED ${verified.id}", get(shown).let { "${it.state} ${it.activeRevisionId}" })

        // 멈춘 동안에는 적용하지 않은 새 설정이 확인을 통과했어도 쓰던 설정으로 시작한다.
        verify(shown)
        resumeProject.execute(viewer, shown.id, get(shown).version)
        assertEquals("READY ${verified.id}", get(shown).let { "${it.state} ${it.activeRevisionId}" })
    }

    @Test
    @DisplayName("진행 중인 작업이 있으면 보관하지 않는다. 보관하면 확인도 그만두고, 되살리면 다시 활성화해야 일을 맡는다")
    fun archivesAndRestores() {
        val busy: Project = createProject(ProjectState.READY)
        testProjects.insertTask(busy, "QUEUED")
        assertThrows(ProjectBusyException::class.java) { archiveProject.execute(viewer, busy.id, busy.version) }

        val project: Project = createProject(ProjectState.READY)
        val candidate: ProjectRevision = testProjects.addRevision(project)
        submit(project, candidate)
        archiveProject.execute(viewer, project.id, get(project).version)
        assertEquals("ARCHIVED CANCELED", "${get(project).state} ${latestVerification(candidate)?.status}")
        assertThrows(ProjectStateException::class.java) { submit(project, candidate) }
        assertThrows(ProjectStateException::class.java) { recheckProject.execute(viewer, project.id) }

        restoreProject.execute(viewer, project.id)
        assertEquals(ProjectState.DRAFT, get(project).state)
        assertThrows(ProjectStateException::class.java) { resumeProject.execute(viewer, project.id, get(project).version) }
        val verified: ProjectRevision = verify(project)
        activate(project, verified)
        assertEquals(ProjectState.READY, get(project).state)

        // 보관하기 전에 한 확인으로는 활성화하지 못한다.
        archiveProject.execute(viewer, project.id, get(project).version)
        restoreProject.execute(viewer, project.id)
        assertThrows(RevisionNotVerifiedException::class.java) { activate(project, verified) }
        val copied: ProjectRevision = checkNotNull(projectRepository.findLatestRevision(project.id))
        assertEquals("${verified.number + 1} ${verified.settings.baseBranch} null", "${copied.number} ${copied.settings.baseBranch} ${latestVerification(copied)?.status}")
    }

    @Test
    @DisplayName("한 프로젝트를 다시 확인했는데 설치가 지워졌으면, 같은 설치의 다른 프로젝트도 막고 실행 중인 작업을 취소한다")
    fun recheckBlocksSiblings() {
        val project: Project = createProject(ProjectState.READY)
        val sibling: Project = createProject(ProjectState.READY)
        testProjects.insertTask(sibling, "RUNNING")
        gitHub.uninstall(viewer.gitHubUserId)

        recheck(project)

        assertEquals("BLOCKED BLOCKED", "${get(project).state} ${get(sibling).state}")
        assertEquals("REQUESTED", jdbcClient.sql("select cancel_state from task where project_id = ?").param(sibling.id.value).query(String::class.java).single())
    }

    @Test
    @DisplayName("다시 확인해 볼 수 있으면 막힌 것을 풀되 저절로 일을 맡지 않는다. 볼 수 없으면 이유와 함께 막힌 채로 둔다")
    fun rechecks() {
        val project: Project = createProject(ProjectState.READY)
        val neverActive: Project = createProject()
        val repository: GitHubRepository = project.repository

        gitHub.remove(repository.id)
        assertEquals("BLOCKED GitHub App이 저장소를 볼 수 없게 되었습니다. 설치의 저장소 목록에서 빠졌거나, 저장소가 옮겨졌거나 지워졌습니다.", recheck(project))
        assertFalse(installationRepository.isAccessible(repository.id, viewer.workspaceId))
        gitHub.install(viewer, InstallationStatus.SUSPENDED)
        assertTrue(recheck(project).startsWith("BLOCKED"))
        assertEquals("BLOCKED GitHub App의 설치가 멈춰 있습니다.", recheck(neverActive))
        gitHub.uninstall(viewer.gitHubUserId)
        recheck(project)
        assertEquals(InstallationStatus.REMOVED, installationRepository.find(viewer.gitHubUserId)?.status)

        gitHub.install(viewer)
        gitHub.add(GitHubRepository(repository.id, repository.installationId, "octo/renamed", "develop", isPrivate = false))
        assertEquals("PAUSED null", recheck(project))
        assertEquals("DRAFT null", recheck(neverActive))
        assertEquals("octo/renamed", get(project).repository.name)
        assertTrue(installationRepository.isAccessible(repository.id, viewer.workspaceId))
    }

    @Test
    @DisplayName("다시 확인할 때 GitHub에 닿지 않으면 아무것도 바꾸지 않는다. 저장소가 연결하지 않은 설치로 옮겨 갔으면 막는다")
    fun keepsWhenUnknown() {
        val project: Project = createProject(ProjectState.READY)
        gitHub.onAsk = { throw GitHubUnavailableException("닿지 않는다") }
        assertThrows(GitHubUnavailableException::class.java) { recheckProject.execute(viewer, project.id) }
        assertEquals("READY ${project.version}", get(project).let { "${it.state} ${it.version}" })

        gitHub.onAsk = {}
        val other: Viewer = testProjects.viewer().also { gitHub.install(it) }
        val moved = GitHubRepository(project.repository.id, other.gitHubUserId, project.repository.name, "main", isPrivate = true)
        gitHub.add(moved)
        installationRepository.save(moved, Instant.EPOCH)
        assertEquals("BLOCKED 저장소가 속한 GitHub App의 설치가 이 workspace에 연결되어 있지 않습니다.", recheck(project))
    }

    @Test
    @DisplayName("다른 workspace의 프로젝트는 아무것도 바꿀 수 없다")
    fun hidesOthers() {
        val project: Project = createProject(ProjectState.READY)
        val stranger: Viewer = testProjects.viewer()
        val attempts: List<() -> Unit> = listOf(
            { pauseProject.execute(stranger, project.id, project.version) },
            { resumeProject.execute(stranger, project.id, project.version) },
            { archiveProject.execute(stranger, project.id, project.version) },
            { restoreProject.execute(stranger, project.id) },
            { recheckProject.execute(stranger, project.id) },
            { activateProject.execute(stranger, project.id, checkNotNull(project.activeRevisionId), project.version) },
        )

        attempts.forEach { attempt -> assertThrows(ProjectNotFoundException::class.java) { attempt() } }
        assertEquals("READY ${project.version}", get(project).let { "${it.state} ${it.version}" })
    }

    @Test
    @DisplayName("다시 확인하면 같은 설치에서 풀린 것, 새로 막힌 것, 볼 수 있지만 막힌 채인 것을 나누어 알려 준다. 다른 설치와 다른 workspace의 것은 넣지 않는다")
    fun reportsRecheck() {
        val project: Project = createProject(ProjectState.READY)
        val lost: Project = createProject(ProjectState.READY)
        val waiting: Project = createProject(ProjectState.READY)
        val kept: Project = createProject(ProjectState.READY)
        createProject(ProjectState.ARCHIVED)
        // 같은 workspace의 다른 설치와, 같은 설치에 있는 다른 workspace의 프로젝트.
        val second: Viewer = testProjects.viewer().also { gitHub.install(it) }
        val elsewhere: Project = createProject(ProjectState.READY, second)
        jdbcClient.sql("update project set workspace_id = ? where id = ?").params(viewer.workspaceId.value, elsewhere.id.value).update()
        val foreign: Project = createProject(ProjectState.READY)
        jdbcClient.sql("update project set workspace_id = ? where id = ?").params(testProjects.viewer().workspaceId.value, foreign.id.value).update()
        listOf(project, waiting).forEach { gitHub.remove(it.repository.id) }
        recheck(project)
        listOf(project, waiting).forEach { gitHub.add(it.repository) }
        listOf(lost, foreign, elsewhere).forEach { gitHub.remove(it.repository.id) }

        val scope = checkNotNull(getProjectOverview.execute(viewer, project.id).recheckScope)
        assertEquals("${viewer.login} ${setOf(lost.id, waiting.id, kept.id)}", "${scope.account} ${scope.others.map { it.id }.toSet()}")
        val id: RecheckId = recheckProject.execute(viewer, project.id)

        fun describe(result: RecheckResult) = with(result) { "${result.project.state} $unblocked ${blocked.map { it.project.id to it.reason.substringBefore('.') }} ${reachable.map { it.id }}" }
        val expected = "PAUSED true ${listOf(lost.id to "GitHub App이 저장소를 볼 수 없게 되었습니다")} ${listOf(waiting.id)}"
        assertEquals(expected, describe(getRecheckResult.execute(viewer, project.id, id)))
        assertEquals(ProjectState.BLOCKED, get(foreign).state)
        assertNull(getProjectOverview.execute(viewer, project.id).recheckScope)
        // 그 뒤에 바뀐 것은 이 확인의 결과가 아니다.
        gitHub.remove(kept.repository.id)
        recheck(lost)
        assertEquals(expected, describe(getRecheckResult.execute(viewer, project.id, id)))
        assertThrows(ProjectNotFoundException::class.java) { getRecheckResult.execute(second, project.id, id) }
    }

    @Test
    @DisplayName("저장소가 다른 설치로 옮겨 갔으면 옮긴 설치를 확인한 결과를 보여 준다")
    fun reportsMoved() {
        val project: Project = createProject(ProjectState.READY)
        val target: Viewer = testProjects.viewer().also { gitHub.install(it) }
        jdbcClient.sql("update github_installation set workspace_id = ? where id = ?").params(viewer.workspaceId.value, target.gitHubUserId).update()
        val moved = GitHubRepository(project.repository.id, target.gitHubUserId, project.repository.name, "main", isPrivate = true)
        val sibling: Project = createProject(ProjectState.READY)
        gitHub.add(moved)

        // 옛 설치를 확인한다. 저장소가 거기에 없어 막힌다.
        val first: RecheckId = recheckProject.execute(viewer, project.id)
        assertEquals("BLOCKED ${viewer.gitHubUserId}", "${get(project).state} ${first.installationId}")
        installationRepository.save(moved, Instant.EPOCH)
        assertEquals("${target.login} []", checkNotNull(getProjectOverview.execute(viewer, project.id).recheckScope).let { "${it.account} ${it.others}" })
        val result: RecheckResult = getRecheckResult.execute(viewer, project.id, recheckProject.execute(viewer, project.id))

        assertEquals("PAUSED true 0 0", with(result) { "${result.project.state} $unblocked ${blocked.size} ${reachable.size}" })
        assertEquals(ProjectState.READY, get(sibling).state)
    }

    private fun recheck(project: Project): String {
        recheckProject.execute(viewer, project.id)
        return get(project).let { "${it.state} ${it.blockedReason}" }
    }

    private fun activate(project: Project, revision: ProjectRevision) = activateProject.execute(viewer, project.id, revision.id, get(project).version)

    // 새 설정을 저장하고 확인에 성공한다.
    private fun verify(project: Project): ProjectRevision {
        val revision: ProjectRevision = testProjects.addRevision(project)
        submit(project, revision)
        runNextVerification.execute()
        assertEquals(VerificationStatus.SUCCEEDED, latestVerification(revision)?.status)
        return revision
    }
}
