package com.ade

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.GitHubInstallation
import com.ade.domain.GitHubRepository
import com.ade.domain.InstallationStatus
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectState
import com.ade.domain.RevisionId
import com.ade.domain.UserId
import com.ade.domain.Viewer
import com.ade.domain.WorkspaceId
import com.ade.storage.InstallationRepository
import com.ade.storage.ProjectRepository
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.jdbc.core.simple.JdbcClient

// 테스트에서 프로젝트와 그 주인을 만든다. 같은 DB를 쓰는 테스트끼리 겹치지 않게 id를 새로 만든다. @Import로 넣는다.
@TestConfiguration
class TestProjects(
    private val jdbcClient: JdbcClient,
    private val installationRepository: InstallationRepository,
    private val projectRepository: ProjectRepository,
) {
    // 새 사람과 그 workspace, 그 사람이 연결한 설치 하나.
    fun viewer(): Viewer {
        val number: Long = NEXT.incrementAndGet()
        val viewer = Viewer(UserId("usr_$number"), WorkspaceId("wsp_$number"), number, "user-$number")
        val now: String = "now(6)"
        jdbcClient.sql("insert into ade_user (id, github_user_id, login, created_at) values (?, ?, ?, $now)").params(viewer.userId.value, number, viewer.login).update()
        jdbcClient.sql("insert into workspace (id, name, created_at) values (?, ?, $now)").params(viewer.workspaceId.value, viewer.login).update()
        jdbcClient.sql("insert into workspace_member (workspace_id, user_id, role) values (?, ?, 'OWNER')").params(viewer.workspaceId.value, viewer.userId.value).update()
        installationRepository.save(GitHubInstallation(number, number, viewer.login, InstallationStatus.ACTIVE, mapOf("contents" to "write")), Instant.EPOCH)
        installationRepository.assign(number, viewer.workspaceId)
        return viewer
    }

    // viewer의 설치에 저장소를 더하고 프로젝트로 등록한다. READY나 PAUSED면 활성화한 설정도 하나 있다.
    fun create(viewer: Viewer, state: ProjectState = ProjectState.READY, name: String = "octo/repo-${NEXT.incrementAndGet()}", id: ProjectId = ProjectId("prj_" + UUID.randomUUID().toString().replace("-", ""))): Project {
        // 설치의 id는 viewer를 만들 때 GitHub 사용자의 id와 같게 두었다.
        val repository = GitHubRepository(NEXT.incrementAndGet(), viewer.gitHubUserId, name, "main", isPrivate = true)
        installationRepository.save(repository, Instant.EPOCH)
        val project = Project(id, viewer.workspaceId, repository, state, null, null, version = 0, blockedReason = null, createdAt = Instant.EPOCH)
        check(projectRepository.append(project))
        if (state == ProjectState.READY || state == ProjectState.PAUSED) {
            projectRepository.setActiveRevision(id, addRevision(project).id)
            projectRepository.startWatch(id, Instant.EPOCH)
        }
        return checkNotNull(projectRepository.find(id))
    }

    // command가 없으면 검증을 정하지 않은 설정이다.
    fun addRevision(project: Project, agent: String? = null, baseBranch: String = "main", command: String? = "./gradlew test"): ProjectRevision {
        val number: Int = (projectRepository.findLatestRevision(project.id)?.number ?: 0) + 1
        val settings = ProjectSettings(baseBranch, agent, analyst = null, setupProfile = null, listOfNotNull(command?.let { Check(listOf("."), it, Duration.ofMinutes(5)) }))
        val revision = ProjectRevision(
            RevisionId("rev_" + UUID.randomUUID().toString().replace("-", "")), project.id, number, settings, AgentRuntime("ade-agent"), createdBy = null, Instant.EPOCH,
        )
        projectRepository.append(revision)
        projectRepository.touch(project.id)
        return revision
    }

    // 지금의 설정으로 접수한 작업 하나를 넣고 그 id를 돌려준다.
    fun insertTask(project: Project, status: String, issue: Int = 1): String {
        val id = "tsk_" + UUID.randomUUID().toString().replace("-", "")
        jdbcClient.sql(
            "insert into task (id, repo, project_id, revision_id, issue_number, base_branch, status, created_at, updated_at) values (:id, :repo, :project, :revision, :issue, 'main', :status, now(6), now(6))",
        ).param("id", id).param("repo", project.repository.name).param("project", project.id.value).param("revision", project.activeRevisionId?.value)
            .param("issue", issue).param("status", status).update()
        return id
    }

    companion object {
        private val NEXT = AtomicLong(1000)
    }
}
