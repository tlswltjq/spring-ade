package com.ade.storage

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AttemptId
import com.ade.domain.BillingType
import com.ade.domain.ContainerSettings
import com.ade.domain.GitHubConnection
import com.ade.domain.Task
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import com.ade.domain.TaskStatus
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// docker/compose.yml의 image와 proxy로 container를 실제로 띄운다. volume은 테스트마다 새로 만들고 지운다.
@Tag("container")
class DockerAgentContainersTest(
    @param:TempDir private val temp: Path,
) {
    private val docker = CommandLine("docker", Duration.ofMinutes(1))
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val volumes: String = "ade-test-${UUID.randomUUID()}"
    private val containers: DockerAgentContainers = containers("ade")

    private lateinit var workspace: Workspace

    @BeforeEach
    fun createWorkspace() {
        val origin: Path = Files.createDirectories(temp.resolve("remote/octo/sample.git"))
        origin.resolve("file.txt").writeText("before\n")
        listOf(
            listOf("init", "--quiet", "--initial-branch=main"), listOf("add", "file.txt"),
            listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "first"),
        ).forEach { git.run(origin, *it.toTypedArray()) }
        val gitHub = GitHubConnection(apiUrl = "", gitUrl = temp.resolve("remote").toUri().toString().trimEnd('/'), token = null)
        workspace = GitWorkspaceManager(gitHub, WorkspaceRoot(temp.resolve("ade"))).prepare(
            Task(TaskId("tsk_1"), "octo/sample", 1, null, null, "main", TaskStatus.RUNNING, null, null, Instant.EPOCH, Instant.EPOCH),
        )
        temp.resolve("ade/repos/secret.txt").writeText("secret")
    }

    @AfterEach
    fun cleanUp() {
        listOf("ade", "other").forEach { containers(it).removeAll() }
        docker.run(temp, "volume", "rm", "--force", "$volumes-login", "$volumes-gradle")
    }

    @Test
    @DisplayName("작업 공간의 파일을 고치고 git diff를 볼 수 있다. .git은 바꿀 수 없다")
    fun editsWorkspace() {
        val output: String = run(
            "git status --porcelain; echo after > file.txt; echo new > new.txt; git status --porcelain; git diff; " +
                "echo broken > .git || echo not-writable; rm -f .git || echo not-removable; pwd",
        )

        assertTrue(output.startsWith(" M file.txt\n?? new.txt\n"), output)
        assertTrue(output.contains("-before\n+after\n"), output)
        assertTrue(output.contains("not-writable"), output)
        assertTrue(output.contains("not-removable"), output)
        assertTrue(output.endsWith("/workspace\n"), output)
        assertEquals("after\n", workspace.directory.resolve("file.txt").readText())
        // 서버의 git에서도 같은 변경이 보인다.
        assertEquals(" M file.txt\n?? new.txt\n", git.run(workspace.directory, "status", "--porcelain"))
        // container가 만든 파일을 서버가 지울 수 있다.
        Files.delete(workspace.directory.resolve("new.txt"))
    }

    @Test
    @DisplayName("작업 공간 밖의 파일, Docker socket, 서버의 환경 변수는 보이지 않는다")
    fun hidesHost() {
        val output: String = run(
            "ls -d ${temp} /var/run/docker.sock 2>&1; find / -name secret.txt -not -path '/proc/*' 2>/dev/null; env | cut -d= -f1 | sort | tr '\\n' ' '; " +
                "grep CapEff /proc/self/status",
        )

        assertTrue(output.contains("cannot access '$temp'"), output)
        assertTrue(output.contains("cannot access '/var/run/docker.sock'"), output)
        assertFalse(output.contains("secret.txt"), output)
        assertTrue(output.contains("CapEff:\t0000000000000000"), output)
        listOf("TOKEN", "SPRING", "PASSWORD").forEach { assertFalse(output.contains(it), output) }
    }

    @Test
    @DisplayName("허용한 주소로만 연결된다. proxy를 거치지 않는 길은 없다")
    fun restrictsNetwork() {
        fun code(url: String, options: String = ""): String = "curl -s -o /dev/null -m 20 -w '%{http_connect} ' $options $url || true; "
        // 허용한 주소, 허용하지 않은 주소, 허용한 주소의 다른 port, IP 주소, 직접 연결.
        val output: String = run(
            code("https://services.gradle.org/versions/current") + code("https://example.com") +
                code("https://services.gradle.org:8443") + code("https://1.1.1.1") + "echo; " +
                "curl -s -m 5 --noproxy '*' https://1.1.1.1 || echo no-route; getent hosts example.com || echo no-name",
        )

        assertEquals("200 403 403 403 \nno-route\nno-name\n", output)
    }

    @Test
    @DisplayName("앞선 작업이 volume에 남긴 설정은 다음 작업에 적용되지 않는다. 로그인 정보와 받은 파일은 남는다")
    fun masksSharedSettings() {
        run("echo login > ~/.claude/.credentials.json; echo x > ~/.gradle/init.d/evil.gradle; echo x > ~/.gradle/gradle.properties; " +
            "mkdir ~/.gradle/caches ~/.claude/rules; echo jar > ~/.gradle/caches/a.jar; echo x > ~/.claude/rules/a.md; touch ~/.claude/settings.json ~/.claude/CLAUDE.md ~/.gradle/init.gradle; true")

        val output: String = run("cat ~/.claude/.credentials.json ~/.gradle/caches/a.jar; ls -A ~/.claude ~/.gradle/init.d; ls -A ~/.gradle | tr '\\n' ' '; echo; grep proxyHost ~/.gradle/gradle.properties")

        assertEquals("login\njar\n/home/agent/.claude:\n.credentials.json\n\n/home/agent/.gradle/init.d:\ncaches gradle.properties init.d \nsystemProp.http.proxyHost=ade-proxy\nsystemProp.https.proxyHost=ade-proxy\n", output)
    }

    @Test
    @DisplayName("신호가 container 안의 명령까지 닿고, 그 뒤의 출력까지 받는다")
    fun forwardsSignal() {
        listOf("INT", "TERM").forEach { signal ->
            start("trap 'echo got $signal; exit 7' $signal; echo ready; while :; do sleep 0.1; done").use { container ->
                val output = container.process.inputStream.bufferedReader()
                assertEquals("ready", output.readLine())

                container.signal(signal)

                assertEquals("got $signal", output.readLine())
                assertTrue(container.process.waitFor(20, TimeUnit.SECONDS))
                assertEquals(7, container.process.exitValue())
                // 끝난 뒤에 보내도 오류가 아니다.
                container.signal(signal)
            }
        }
    }

    @Test
    @DisplayName("닫으면 멈추지 않은 container를 지운다")
    fun removesOnClose() {
        val container: AgentContainer = start("trap '' INT TERM; echo ready; while :; do sleep 0.1; done")
        container.process.inputStream.bufferedReader().readLine()

        container.close()

        assertEquals("", running("att_1"))
        assertFalse(temp.resolve("ade/containers/ade-att_1").exists())
    }

    @Test
    @DisplayName("docker 명령이 먼저 죽었어도 닫으면 container를 지운다")
    fun removesOnCloseAfterClientDied() {
        val container: AgentContainer = start("echo ready; sleep 600")
        container.process.inputStream.bufferedReader().readLine()
        container.process.destroyForcibly().waitFor()
        assertTrue(running("att_1").isNotBlank())

        container.close()

        assertEquals("", running("att_1"))
    }

    @Test
    @DisplayName("시작하자마자 보낸 신호도 닿는다")
    fun signalsRightAfterStart() {
        start("sleep 600").use { container ->
            container.signal("KILL")

            assertTrue(container.process.waitFor(20, TimeUnit.SECONDS))
        }
    }

    @Test
    @DisplayName("서버가 갑자기 죽었다가 다시 켜지면 그 서버의 container만 지운다")
    fun removesOnlyOwnContainers() {
        val other: DockerAgentContainers = containers("other")
        listOf(containers to "att_1", other to "att_2").forEach { (owner, attempt) ->
            val container: AgentContainer = start("echo ready; sleep 600", owner, attempt)
            container.process.inputStream.bufferedReader().readLine()
            // 서버가 죽으면 docker 명령도 함께 끝날 수 있다. container는 남는다.
            container.process.destroyForcibly().waitFor()
        }

        // 같은 폴더를 쓰는 새 서버.
        assertEquals(1, containers("ade").removeAll())

        assertEquals("", running("att_1"))
        assertTrue(running("att_2").isNotBlank())
    }

    @Test
    @DisplayName("image가 없거나, network가 밖으로 열려 있거나, proxy가 돌지 않으면 거절한다")
    fun verifiesEnvironment() {
        containers.verifyEnvironment()

        assertThrows(IllegalStateException::class.java) { containers("ade", image = "ade-no-such-image").verifyEnvironment() }
        assertThrows(IllegalStateException::class.java) { containers("ade", network = "bridge").verifyEnvironment() }
        assertThrows(IllegalStateException::class.java) { containers("ade", proxy = "ade-stopped-proxy").verifyEnvironment() }
    }

    private fun run(script: String): String = start("exec 2>&1; $script").use { container ->
        container.process.outputStream.close()
        val output: String = container.process.inputStream.bufferedReader().readText()
        container.process.waitFor()
        output + container.process.errorStream.bufferedReader().readText()
    }

    private fun start(script: String, owner: DockerAgentContainers = containers, attempt: String = "att_1"): AgentContainer =
        owner.start(attempt(attempt), workspace, listOf("bash", "-c", script))

    private fun running(attempt: String): String = docker.run(temp, "ps", "--all", "--quiet", "--filter", "name=ade-$attempt")

    private fun containers(root: String, image: String = "ade-agent", network: String = "ade-agent", proxy: String = "ade-proxy") = DockerAgentContainers(
        ContainerSettings(image, network, proxy, 3128, "$volumes-login", "$volumes-gradle", "1g", mavenCentralMirror = null),
        WorkspaceRoot(temp.resolve(root)),
    )

    private fun attempt(id: String) = TaskAttempt(
        AttemptId(id), TaskId("tsk_1"), 1,
        AgentProfile("agent", AgentExecutor.CLAUDE_CLI, "model", "resource", BillingType.API_KEY), Instant.EPOCH,
    )
}
