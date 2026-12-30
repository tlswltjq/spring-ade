package com.ade.storage

import com.ade.domain.CancelSignal
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.ResourceCredentials
import com.ade.domain.LocalProjectCatalog
import com.ade.domain.TargetRepository
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import com.ade.testAttempt
import com.ade.testContainerSettings
import com.ade.testRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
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
        workspace = createTestWorkspace(temp, mapOf("file.txt" to "before\n"))
        temp.resolve("ade/repos/secret.txt").writeText("secret")
    }

    @AfterEach
    fun cleanUp() {
        listOf("ade", "other").forEach { containers(it).removeAll() }
        docker.run(temp, "volume", "rm", "--force", *listOf(volumes, "$volumes-2", "$volumes-3", "$volumes-check").flatMap { listOf("$it-caches", "$it-wrapper", "$it-downloads") }.toTypedArray())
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
        // 허용한 주소, 허용하지 않은 주소, 허용한 주소의 다른 port, IP 주소. 그다음은 직접 연결이다.
        val output: String = run(
            code("https://services.gradle.org/versions/current") + code("https://example.com") +
                code("https://services.gradle.org:8443") + code("https://1.1.1.1") + "echo; " +
                "curl -s -m 5 --noproxy '*' https://1.1.1.1 || echo no-route; getent hosts example.com || echo no-name",
        )

        assertEquals("200 403 403 403 \nno-route\nno-name\n", output)
    }

    @Test
    @DisplayName("허용한 주소의 이름을 역방향 DNS에 적은 IP로도 우회할 수 없다")
    fun rejectsIpAddressNamedAsAllowedHost() {
        // squid는 /etc/hosts에서도 역방향 이름을 찾는다.
        withProxy("api.anthropic.com:1.1.1.1") { proxied ->
            fun code(url: String) = "curl -s -o /dev/null -m 5 -w '%{http_connect} ' $url || true; "

            assertEquals("200 403 ", run(code("https://api.anthropic.com") + code("https://1.1.1.1"), proxied))
        }
    }

    @Test
    @DisplayName("허용한 주소에 연결한 뒤 TLS에서 다른 이름을 대면 끊는다. TLS가 아닌 것도 이어 주지 않는다")
    fun rejectsOtherNameBehindAllowedHost() {
        // 어떤 이름을 대도 답하는 사이트. 여러 고객의 사이트가 한 IP에 있는 CDN과 같다.
        val site = "$volumes-site"
        docker.run(temp, "run", "--detach", "--rm", "--name", site, "--network", "ade-agent", "--entrypoint", "openssl", proxyImage(), "s_server", "-accept", "443", "-cert", "/etc/squid/unused.pem", "-www")
        try {
            val address: String = docker.run(temp, "inspect", site, "--format", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}").trim()
            withProxy("plugins.gradle.org:$address") { proxied ->
                fun code(name: String) = "curl -sk -o /dev/null -m 5 -w '%{http_connect}/%{http_code} ' --connect-to ::plugins.gradle.org:443 https://$name || true; "
                val plain = "exec 3<> /dev/tcp/$volumes-proxy/3128; printf 'CONNECT plugins.gradle.org:443 HTTP/1.1\\r\\n\\r\\nGET / HTTP/1.0\\r\\n\\r\\n' >&3; timeout 5 cat <&3 | grep -c s_server || true"

                assertEquals("200/200 200/000 200/200 0\n", run(code("plugins.gradle.org") + code("attacker.example") + code("PLUGINS.gradle.org") + plain, proxied))
            }
        } finally {
            docker.run(temp, "rm", "--force", site)
        }
    }

    // docker/compose.yml과 같은 설정의 proxy를 밖으로 나가는 길 없이 하나 더 띄운다. host는 그 proxy만 아는 "이름:IP"다.
    private fun withProxy(host: String, action: (DockerAgentContainers) -> Unit) {
        val proxy = "$volumes-proxy"
        docker.run(temp, "run", "--detach", "--rm", "--name", proxy, "--network", "ade-agent", "--add-host", host, "--volumes-from", "ade-proxy", proxyImage())
        try {
            // 켜진 뒤의 첫 요청을 받아 둔다.
            docker.run(temp, "exec", proxy, "bash", "-c", "for i in {1..50}; do healthy.sh 2> /dev/null && exit; sleep 0.2; done; exit 1")
            action(containers("ade", proxy = proxy))
        } finally {
            docker.run(temp, "rm", "--force", proxy)
        }
    }

    private fun proxyImage(): String = docker.run(temp, "inspect", "ade-proxy", "--format", "{{.Config.Image}}").trim()

    @Test
    @DisplayName("받은 Gradle과 의존성만 다음 작업이 함께 쓴다. 홈 폴더의 나머지는 실행 중인 다른 작업과도 나뉜다")
    fun sharesOnlyDownloads() {
        val leave = "echo jar > ~/.gradle/caches/a.jar; echo gradle > ~/.gradle/wrapper/b.zip; mkdir ~/.gradle/daemon ~/.claude/rules; " +
            "touch ~/.gradle/init.gradle ~/.gradle/init.d/evil.gradle ~/.claude/.claude.json; echo ready; read line; ls -A ~/.gradle ~/.claude | tr '\\n' ' '"
        // 한 서버가 함께 띄운 것은 volume이 다르다. 같은 volume을 쓰게 하려고 따로 만든다.
        val sameVolumes: DockerAgentContainers = containers("ade")
        start(leave).use { running ->
            val output = running.process.inputStream.bufferedReader()
            assertEquals("ready", output.readLine())

            assertEquals(
                "jar\ngradle\ncaches gradle.properties init.d wrapper \nsystemProp.http.proxyHost=ade-proxy\nsystemProp.https.proxyHost=ade-proxy\n",
                run("cat ~/.gradle/caches/a.jar ~/.gradle/wrapper/b.zip; ls -A ~/.gradle ~/.gradle/init.d ~/.claude | grep -v ':$' | grep . | tr '\\n' ' '; echo; " +
                    "grep proxyHost ~/.gradle/gradle.properties", sameVolumes, "att_2"),
            )

            running.process.outputStream.use { it.write("\n".toByteArray()) }
            val left: String = output.readText()
            listOf("daemon", "init.gradle", "rules", ".claude.json").forEach { assertTrue(left.contains(it), left) }
        }
    }

    @Test
    @DisplayName("agent가 바꾼 Gradle은 검증에 쓰이지 않는다. 검증이 받은 것은 다음 검증이 쓴다")
    fun separatesDownloadsOfChecks() {
        val checks = ContainerCheckRunner(containers, ResourceCredentials(emptyMap()))
        fun check(command: String): String = checks.run(attempt("att_2"), workspace, testRuntime(), CheckRun(".", command, Duration.ofMinutes(1)), CancelSignal())!!.output

        run("echo changed > ~/.gradle/wrapper/gradle; echo changed > ~/.gradle/caches/a.jar")

        assertEquals("", check("ls -A ~/.gradle/wrapper ~/.gradle/caches | grep -v ':$' | grep . || true"))
        check("echo downloaded > ~/.gradle/wrapper/gradle")
        assertEquals("downloaded", check("cat ~/.gradle/wrapper/gradle"))
        assertEquals("changed\n", run("cat ~/.gradle/wrapper/gradle"))
    }

    @Test
    @DisplayName("Maven이 받은 것은 다음 작업이 쓴다. 작업이 만들어 넣은 것(mvn install)은 남기지 않고, 검증은 따로 받는다")
    fun keepsOnlyReceivedArtifacts() {
        val repository = "~/.downloads/maven/repository"
        run("mkdir -p $repository/org/{received,installed}/1; touch $repository/org/received/1/a.jar $repository/org/installed/1/b.jar $repository/org/installed/maven-metadata-local.xml")

        assertEquals("received\n<host>ade-proxy</host>\n", run("ls $repository/org; grep -o '<host>.*</host>' ~/.m2/settings.xml | sort -u"))
        val check = ContainerCheckRunner(containers, ResourceCredentials(emptyMap())).run(attempt("att_2"), workspace, testRuntime(), CheckRun(".", "ls -A ~/.downloads", Duration.ofMinutes(1)), CancelSignal())
        assertEquals("", checkNotNull(check).output)
    }

    @Test
    @DisplayName("인증 정보는 그 container의 환경 변수로만 넘어간다. docker 명령의 인자에는 없다")
    fun passesCredential() {
        containers.start(attempt("att_1"), workspace, testRuntime(), listOf("bash", "-c", "echo \"\$SECRET\""), mapOf("SECRET" to "s3cret")).use { container ->
            assertFalse(container.process.info().commandLine().orElse("").contains("s3cret"))
            assertEquals("s3cret\n", container.process.inputStream.bufferedReader().readText())
        }
    }

    @Test
    @DisplayName("시작할 때만 읽는 파일은 그 container의 폴더로만 넘어간다. 서버가 지우면 container에서도 사라지고, 닫으면 남지 않는다")
    fun passesStartupFiles() {
        val script = "cat /home/agent/.codex/auth.json; echo; read line; cat /home/agent/.codex/auth.json 2>&1; touch /home/agent/.codex/written && echo writable"
        val startup = StartupFiles("/home/agent/.codex", mapOf("auth.json" to "s3cret"))
        containers.start(attempt("att_1"), workspace, testRuntime(), listOf("bash", "-c", script), startupFiles = startup).use { container ->
            val output = container.process.inputStream.bufferedReader()
            assertFalse(container.process.info().commandLine().orElse("").contains("s3cret"))
            assertEquals("s3cret", output.readLine())
            // 이 컴퓨터의 다른 사용자는 읽지 못한다.
            val file: Path = temp.resolve("ade/containers/ade-att_1/startup/auth.json")
            assertEquals(listOf("rwx------", "rw-------"), listOf(file.parent, file).map { PosixFilePermissions.toString(Files.getPosixFilePermissions(it)) })

            container.removeStartupFiles()
            container.process.outputStream.apply { write("go\n".toByteArray()) }.flush()

            assertTrue(output.readLine().contains("No such file or directory"))
            // Codex는 이 폴더에 자기 파일을 쓴다.
            assertEquals("writable", output.readLine())
            // 이미 지운 것을 다시 지워도 된다.
            container.removeStartupFiles()
        }
        assertFalse(temp.resolve("ade/containers/ade-att_1").exists())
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
    @DisplayName("서버가 멈추는 중이어도(interrupt) container를 지운다. interrupt 표시는 그대로 남는다")
    fun removesOnCloseWhileInterrupted() {
        val container: AgentContainer = start("echo ready; sleep 600")
        container.process.inputStream.bufferedReader().readLine()

        Thread.currentThread().interrupt()
        container.close()

        assertTrue(Thread.interrupted())
        assertEquals("", running("att_1"))
    }

    @Test
    @DisplayName("지우는 사이에 서버가 멈춰도(interrupt) 끝까지 지운다")
    fun removesWhenInterruptedDuringClose() {
        val worker: Thread = Thread.currentThread()
        listOf(1L, 10L, 30L).forEach { delay ->
            val container: AgentContainer = start("echo ready; sleep 600")
            container.process.inputStream.bufferedReader().readLine()
            CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(worker::interrupt)

            container.close()

            assertTrue(Thread.interrupted())
            assertEquals("", running("att_1"))
        }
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
    @DisplayName("검증을 시작하자마자 취소해도 container가 남지 않는다")
    fun leavesNothingWhenCheckIsCanceledRightAway() {
        repeat(3) {
            val cancel = CancelSignal().apply { send() }

            val result: CheckResult? = ContainerCheckRunner(containers, ResourceCredentials(emptyMap()))
                .run(attempt("att_1"), workspace, testRuntime(), CheckRun(".", "sleep 600", Duration.ofMinutes(1)), cancel)

            assertEquals("취소했습니다.", result?.reason)
            assertEquals("", running("att_1"))
        }
    }

    @Test
    @DisplayName("같은 작업의 container가 남아 있으면 지우고 띄운다. 죽은 서버가 부탁한 container가 늦게 떴을 때다")
    fun removesLateContainerOfSameTask() {
        listOf("att_1", "att_2").forEach { start("echo ready; sleep 600", attempt = it).process.inputStream.bufferedReader().readLine() }
        val late: String = running("att_1")

        start("echo ready; sleep 600").process.inputStream.bufferedReader().readLine()

        assertFalse(running("att_1").isBlank() || running("att_1") == late)
        // 다른 작업의 것은 그대로다.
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

    @Test
    @DisplayName("함께 띄운 container는 Gradle volume을 나눠 쓰지 않는다. 먼저 끝난 것의 volume은 다시 쓴다")
    fun separatesGradleVolumes() {
        fun volume(attempt: String): String = docker.run(temp, "inspect", "ade-$attempt", "--format", "{{range .Mounts}}{{.Name}} {{end}}")
            .split(" ").single { it.endsWith("-caches") }
        fun started(attempt: String): AgentContainer = start("sleep 60", attempt = attempt).also {
            while (running(attempt).isBlank()) Thread.sleep(50)
        }

        started("att_1").use { first ->
            assertEquals("$volumes-caches", volume("att_1"))
            started("att_2").use {
                assertEquals("$volumes-2-caches", volume("att_2"))
                first.close()
                started("att_3").use { assertEquals("$volumes-caches", volume("att_3")) }
            }
        }
        started("att_4").use { assertEquals("$volumes-caches", volume("att_4")) }
    }

    private fun run(script: String, owner: DockerAgentContainers = containers, attempt: String = "att_1"): String = start("exec 2>&1; $script", owner, attempt).use { container ->
        container.process.outputStream.close()
        val output: String = container.process.inputStream.bufferedReader().readText()
        container.process.waitFor()
        output + container.process.errorStream.bufferedReader().readText()
    }

    private fun start(script: String, owner: DockerAgentContainers = containers, attempt: String = "att_1"): AgentContainer =
        owner.start(attempt(attempt), workspace, testRuntime(), listOf("bash", "-c", script))

    private fun running(attempt: String): String = docker.run(temp, "ps", "--all", "--quiet", "--filter", "name=ade-$attempt")

    private fun containers(root: String, image: String = "ade-agent", network: String = "ade-agent", proxy: String = "ade-proxy") = DockerAgentContainers(
        testContainerSettings(volumes, network, proxy, concurrency = 3),
        // image는 저장소마다 다를 수 있다. 하나라도 없으면 worker를 켜지 못한다.
        LocalProjectCatalog(listOf("ade-agent", image).mapIndexed { index, it -> TargetRepository("octo/sample$index", "main", testRuntime(it), checks = emptyList()) }),
        WorkspaceRoot(temp.resolve(root)),
    )

    private fun attempt(id: String) = testAttempt(id, "tsk_$id")
}
