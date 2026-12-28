package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.Check
import com.ade.domain.CheckProgressRecorder
import com.ade.domain.ClaimedVerification
import com.ade.domain.GitHubRepository
import com.ade.domain.LocalProjectCatalog
import com.ade.domain.Project
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectState
import com.ade.domain.ResourceCredentials
import com.ade.domain.RevisionId
import com.ade.domain.VerificationId
import com.ade.domain.VerificationResult
import com.ade.domain.VerificationRunner
import com.ade.domain.WorkspaceId
import com.ade.domain.WorkspaceRoot
import com.ade.testContainerSettings
import com.ade.testRuntime
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource

// 프로젝트의 설정을 실제 container에서 확인한다. GitHub 대신 임시 폴더의 git 저장소를 쓴다.
@Tag("container")
class VerificationContainerTest(
    @param:TempDir private val temp: Path,
) {
    init {
        createTestWorkspace(temp, mapOf("src/a.txt" to "first\n"))
    }

    private val docker = CommandLine("docker", Duration.ofMinutes(1))
    private val volumes: String = "ade-test-${UUID.randomUUID()}"
    private val root = WorkspaceRoot(temp.resolve("ade"))
    private val runtime: AgentRuntime = testRuntime()
    private val containers = DockerAgentContainers(testContainerSettings(volumes), LocalProjectCatalog(emptyList()), root)
    private val runner = VerificationRunner(
        GitVerificationWorkspaces(testClones(temp.resolve("remote").toUri().toString().trimEnd('/'), root, token = "github-secret"), root),
        containers,
        ContainerCheckRunner(containers, ResourceCredentials(mapOf("a" to "agent-secret"))),
        // DB가 없다. 어디까지 갔는지 적지 못해도 검증은 그대로 한다.
        CheckProgressRecorder(CheckProgressRepository(JdbcClient.create(DriverManagerDataSource("jdbc:none"))), Clock.systemUTC()),
    )

    @AfterEach
    fun cleanUp() {
        containers.removeAll()
        docker.run(temp, "volume", "ls", "--quiet", "--filter", "name=$volumes").lines().filter { it.isNotBlank() }.forEach { docker.run(temp, "volume", "rm", "--force", it) }
    }

    @Test
    @DisplayName("기준 branch의 commit에서 모든 폴더의 검증을 실행하고, 인증 정보를 넣지 않는다. 쓴 image를 남기고 작업 공간과 container를 지운다")
    fun succeeds() {
        val commands: List<Check> = listOf(
            check("test \"$(cat src/a.txt)\" = first && echo changed > src/a.txt"),
            check("test \"$(cat a.txt)\" = changed && ! env | grep -E 'secret|ANTHROPIC|OPENAI'", "src"),
        )

        val result: VerificationResult = checkNotNull(run(commands))

        assertNull(result.reason)
        assertTrue(result.passed)
        assertEquals(CommandLine("git", Duration.ofMinutes(1)).run(temp.resolve("remote/octo/sample.git"), "rev-parse", "main").trim(), result.baseCommit)
        assertEquals(docker.run(temp, "image", "inspect", runtime.image, "--format", "{{.Id}}").trim(), result.imageDigest)
        assertEverythingRemoved()
    }

    @Test
    @DisplayName("실패하면 가린 출력의 끝을 남기고, 시간 상한을 넘기면 끝낸다")
    fun fails() {
        val failed: VerificationResult = checkNotNull(run(listOf(check("echo LoginTest agent-secret; exit 3"))))
        assertEquals("false 검증에 실패했습니다. .에서 echo LoginTest agent-secret; exit 3: exit 3\nLoginTest ***", "${failed.passed} ${failed.reason}")

        val slow: VerificationResult = checkNotNull(run(listOf(Check(listOf("."), "sleep 60", Duration.ofSeconds(2)))))
        assertTrue("제한 시간(2초)" in slow.reason.orEmpty(), slow.reason)
        assertEverythingRemoved()
    }

    @Test
    @DisplayName("취소하면 기다리지 않고 container를 지운다. 결과는 없다")
    fun cancels() {
        val cancel = CancelSignal()
        CompletableFuture.delayedExecutor(3, TimeUnit.SECONDS).execute(cancel::send)

        assertNull(run(listOf(check("sleep 50")), cancel))
        assertEverythingRemoved()
    }

    private fun assertEverythingRemoved() {
        val serverId: String = temp.resolve("ade/server-id").toFile().readText()
        assertEquals("", docker.run(temp, "ps", "--all", "--quiet", "--filter", "label=ade.server=$serverId").trim())
        val left: Path = temp.resolve("ade/verifications")
        assertFalse(left.exists() && left.listDirectoryEntries().isNotEmpty())
    }

    private fun check(command: String, path: String = ".") = Check(listOf(path), command, Duration.ofMinutes(1))

    private fun run(checks: List<Check>, cancel: CancelSignal = CancelSignal()): VerificationResult? {
        val repository = GitHubRepository(1, 1, SAMPLE.name, "main", isPrivate = true)
        val project = Project(ProjectId("prj_1"), WorkspaceId("wsp_1"), repository, ProjectState.VERIFYING, null, null, version = 1, blockedReason = null, createdAt = Instant.EPOCH)
        val settings = ProjectSettings("main", agent = null, analyst = null, setupProfile = null, checks)
        return runner.run(ClaimedVerification(VerificationId("ver_1"), project, ProjectRevision(RevisionId("rev_1"), project.id, 1, settings, runtime, null, Instant.EPOCH), cancel))
    }
}
