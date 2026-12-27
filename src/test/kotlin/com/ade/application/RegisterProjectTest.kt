package com.ade.application

import com.ade.ProjectAppTest
import com.ade.domain.GitHubRepository
import com.ade.domain.InstallationNotFoundException
import com.ade.domain.InstallationStatus
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.ProjectRegistration
import com.ade.domain.ProjectState
import com.ade.domain.RepositoryCandidates
import com.ade.domain.RepositoryNotRegistrableException
import com.ade.domain.RepositoryTakenException
import com.ade.domain.Viewer
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

class RegisterProjectTest(
    @param:Autowired private val getInstallations: GetInstallations,
    @param:Autowired private val getRepositoryCandidates: GetRepositoryCandidates,
    @param:Autowired private val registerProject: RegisterProject,
    @param:Autowired private val archiveProject: ArchiveProject,
    @param:Autowired private val projectAccess: ProjectAccess,
    @param:Autowired private val runNextVerification: RunNextVerification,
) : ProjectAppTest() {
    @Test
    @DisplayName("설치에서 볼 수 있는 저장소 둘 가운데 등록한 것만 프로젝트가 된다. 서버를 다시 켜지 않고 하나 더 등록해도 앞의 것은 그대로다")
    fun registersOnlyChosen() {
        val (a: GitHubRepository, b: GitHubRepository) = listOf(addRepository(), addRepository())

        val registered: Project = register(a).project

        assertEquals(listOf(a.id), projectAccess.findAll(viewer).map { it.repository.id })
        assertNull(projectRepository.findByRepository(b.id))
        assertEquals(mapOf(a.id to registered.id, b.id to null), candidates().items.associate { it.repository.id to it.projectId })
        register(b)
        assertEquals(2, projectAccess.findAll(viewer).size)
        assertEquals("DRAFT 0", get(registered).let { "${it.state} ${it.version}" })
    }

    @Test
    @DisplayName("두 번 눌러도, 한꺼번에 눌러도 프로젝트는 하나다. 확인을 맡기기 전에는 저장소의 명령을 실행하지 않는다")
    fun registersOnce() {
        val repository: GitHubRepository = addRepository()
        viewer
        val barrier = CyclicBarrier(8)
        val results: List<ProjectRegistration> = Executors.newFixedThreadPool(8).use { pool ->
            val futures: List<Future<ProjectRegistration>> = (1..8).map { pool.submit(Callable { barrier.await(); register(repository) }) }
            futures.map { it.get() }
        }
        val again: ProjectRegistration = register(repository)

        assertEquals(1, results.count { it.created })
        assertEquals(setOf(again.project.id), results.map { it.project.id }.toSet())
        assertEquals(false, again.created)
        assertEquals(listOf("REGISTER"), audits(again.project))
        runNextVerification.execute()
        assertEquals(emptyList<String>(), workspaces.prepared + checkRunner.ran)
    }

    @Test
    @DisplayName("보관한 저장소를 다시 등록하면 전의 프로젝트를 초안으로 되살린다")
    fun restoresArchived() {
        val repository: GitHubRepository = addRepository()
        val project: Project = register(repository).project
        archiveProject.execute(viewer, project.id, project.version)

        val again: ProjectRegistration = register(repository)

        assertEquals("${project.id} DRAFT false", "${again.project.id} ${again.project.state} ${again.created}")
    }

    @Test
    @DisplayName("다른 설치로 옮겨 간 저장소를 다시 등록하면, 일을 맡던 프로젝트를 막고 사람이 다시 확인하게 한다")
    fun blocksMoved() {
        val project: Project = createProject(ProjectState.READY)
        val other: Long = viewer.gitHubUserId + 8_000_000
        gitHub.install(other, "octo-org")
        getInstallations.execute(viewer, token)
        gitHub.add(GitHubRepository(project.repository.id, other, project.repository.name, "main", isPrivate = true))

        val again: ProjectRegistration = registerProject.execute(viewer, token, other, project.repository.id)

        assertEquals("${project.id} BLOCKED $other false", again.let { "${it.project.id} ${it.project.state} ${it.project.repository.installationId} ${it.created}" })
    }

    @Test
    @DisplayName("등록하기 바로 전에 GitHub에 다시 묻는다. 관리자가 아니거나, 볼 수 없게 되었거나, 설치가 멈췄으면 등록하지 않는다")
    fun checksPermissionAgain() {
        val notAdmin: GitHubRepository = addRepository(isAdmin = false)
        val gone: GitHubRepository = addRepository()
        val suspended: GitHubRepository = addRepository()
        // 화면은 목록을 이미 읽었다.
        assertEquals(3, candidates().items.size)
        gitHub.remove(gone.id)

        assertThrows(RepositoryNotRegistrableException::class.java) { register(notAdmin) }
        assertThrows(RepositoryNotRegistrableException::class.java) { register(gone) }
        gitHub.install(viewer, InstallationStatus.SUSPENDED)
        getInstallations.execute(viewer, token)
        assertThrows(RepositoryNotRegistrableException::class.java) { register(suspended) }
        assertEquals(emptyList<Project>(), projectAccess.findAll(viewer))
    }

    @Test
    @DisplayName("다른 workspace의 설치와 저장소, 프로젝트는 없는 것과 같다. 다른 곳에서 등록한 저장소는 옮기지 않는다")
    fun hidesOthers() {
        val other: Viewer = testProjects.viewer().also { gitHub.install(it) }
        val theirs: GitHubRepository = addRepository(other)
        val project: Project = registerProject.execute(other, token, other.gitHubUserId, theirs.id).project

        // 두 사람이 GitHub에서 같은 설치를 볼 수 있어도 먼저 연결한 쪽의 것이다.
        viewer
        assertEquals(listOf(viewer.gitHubUserId), getInstallations.execute(viewer, token).map { it.id })
        assertThrows(InstallationNotFoundException::class.java) { getRepositoryCandidates.execute(viewer, token, other.gitHubUserId, null, 1) }
        assertThrows(InstallationNotFoundException::class.java) { registerProject.execute(viewer, token, other.gitHubUserId, theirs.id) }
        assertThrows(ProjectNotFoundException::class.java) { projectAccess.get(viewer, project.id) }
        assertThrows(ProjectNotFoundException::class.java) { archiveProject.execute(viewer, ProjectId("prj_없음"), 0) }

        // 저장소가 이 사람의 설치로 옮겨 왔어도 다른 곳의 프로젝트다.
        val moved = GitHubRepository(theirs.id, viewer.gitHubUserId, theirs.name, "main", isPrivate = true)
        gitHub.add(moved)
        assertEquals("true null", candidates().items.single().let { "${it.isTaken} ${it.projectId}" })
        assertThrows(RepositoryTakenException::class.java) { register(moved) }
        assertEquals(other.workspaceId, get(project).workspaceId)
        assertEquals(other.gitHubUserId, get(project).repository.installationId)
    }

    @Test
    @DisplayName("아직 어디에도 연결하지 않은 설치는 볼 수 있는 사람의 workspace에 연결하고, 볼 수 없게 된 설치의 저장소는 보여 주지 않는다")
    fun linksInstallation() {
        val id: Long = viewer.gitHubUserId + 9_000_000
        gitHub.install(id, "octo-org")

        assertEquals(setOf(viewer.gitHubUserId, id), getInstallations.execute(viewer, token).map { it.id }.toSet())
        assertEquals(emptyList<Any>(), getRepositoryCandidates.execute(viewer, token, id, null, 1).items)
        gitHub.uninstall(id)
        assertThrows(InstallationNotFoundException::class.java) { getRepositoryCandidates.execute(viewer, token, id, null, 1) }
    }

    @Test
    @DisplayName("저장소의 목록을 이름으로 찾고 서른 개씩 나눈다")
    fun searches() {
        (1..31).forEach { addRepository(name = "octo/Page-%02d".format(it)) }
        addRepository(name = "octo/else")

        assertEquals("30 true octo/Page-01", candidates("page").let { "${it.items.size} ${it.hasNext} ${it.items.first().repository.name}" })
        assertEquals("[octo/Page-31] false", candidates("page", 2).let { found -> "${found.items.map { it.repository.name }} ${found.hasNext}" })
        assertEquals("[] false", candidates("page", 9).let { "${it.items} ${it.hasNext}" })
        assertEquals(1, candidates("ELSE", 0).items.size)
    }

    private fun register(repository: GitHubRepository): ProjectRegistration = registerProject.execute(viewer, token, viewer.gitHubUserId, repository.id)

    private fun candidates(query: String? = null, page: Int = 1): RepositoryCandidates = getRepositoryCandidates.execute(viewer, token, viewer.gitHubUserId, query, page)
}
