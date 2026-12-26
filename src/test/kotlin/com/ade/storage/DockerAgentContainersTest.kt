package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.ResourceCredentials
import com.ade.domain.RuntimeType
import com.ade.domain.TargetRepositories
import com.ade.domain.TargetRepository
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceRoot
import com.ade.javaRuntime
import com.ade.testAttempt
import com.ade.testContainerSettings
import java.nio.file.Files
import java.nio.file.Path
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
    @DisplayName("실행 환경마다 자기 라이브러리 저장소에만 닿는다. 모델 API는 모두 닿고, 다른 실행 환경의 proxy는 보이지 않는다")
    fun restrictsNetworkOfEachRuntime() {
        val hosts = listOf("api.anthropic.com", "repo.maven.apache.org", "github.com", "registry.npmjs.org", "pypi.org", "files.pythonhosted.org")
        val script: String = hosts.joinToString("") { "curl -s -o /dev/null -m 20 -w '%{http_connect} ' https://$it || true; " } +
            "echo; for p in ade-proxy ade-proxy-node ade-proxy-python; do getent hosts \$p > /dev/null && echo \$p; done; curl -s -m 5 --noproxy '*' https://1.1.1.1 || echo no-route"

        assertEquals("200 200 200 403 403 403 \nade-proxy\nno-route\n", run(script))
        assertEquals("200 403 403 200 403 403 \nade-proxy-node\nno-route\n", run(script, runtime = NODE))
        assertEquals("200 403 403 403 200 200 \nade-proxy-python\nno-route\n", run(script, runtime = PYTHON))
    }

    @Test
    @DisplayName("Node와 Python에서 라이브러리를 받는다. 받은 것은 다음 작업이 다시 쓰고, 검증은 따로 받는다")
    fun downloadsLibraries() {
        workspace.directory.resolve("package.json").writeText("""{"name":"a","version":"1.0.0","packageManager":"pnpm@10.20.0","dependencies":{"is-number":"7.0.0"}}""")
        val installs: Map<AgentRuntime, List<String>> = mapOf(
            NODE to listOf("npm install --no-package-lock && node -e 'console.log(\"loaded\", require(\"is-number\")(1))'", "rm -rf node_modules && pnpm install && ls node_modules"),
            PYTHON to listOf("pip install iniconfig==2.3.0 && python -c 'import iniconfig; print(\"loaded True\")'", "uv venv && uv pip install iniconfig==2.3.0 && ls .venv/lib/*/site-packages"),
        )
        val checks = ContainerCheckRunner(containers, ResourceCredentials(emptyMap()))

        installs.forEach { (runtime, commands) ->
            val outputs: List<String> = commands.map { run("$it; echo exit=$?", runtime = runtime) }

            assertTrue(outputs.first().contains("loaded True") || outputs.first().contains("loaded true"), outputs.first())
            outputs.forEach { assertTrue(it.endsWith("exit=0\n"), it) }
            // 받은 것이 volume에 있다.
            assertTrue(run("ls ~/.downloads", runtime = runtime).lines().count { it.isNotBlank() } >= 2)
            assertEquals("", checks.run(attempt("att_1"), workspace, runtime, CheckRun(".", "ls ~/.downloads", Duration.ofMinutes(1)), CancelSignal())!!.output)
            // 두 언어가 volume의 이름을 함께 쓰는 것은 이 테스트뿐이다.
            docker.run(temp, "volume", "rm", "--force", "$volumes-downloads", "$volumes-check-downloads")
        }
        // 작업 공간에는 저장소가 부탁하지 않은 것이 남지 않는다.
        assertFalse(workspace.directory.resolve(".pnpm-store").exists())
    }

    @Test
    @DisplayName("저장소의 테스트가 띄운 서버에는 proxy를 거치지 않고 닿는다")
    fun reachesServerInSameContainer() {
        val node = """require("http").createServer((_, r) => r.end("reached")).listen(8099, "0.0.0.0", async () => { for (const h of ["localhost", "127.0.0.1", "0.0.0.0"]) console.log(await (await fetch("http://" + h + ":8099")).text()); process.exit() })"""
        val python = """import urllib.request as u; [print(u.urlopen("http://%s:8099" % h).status) for h in ("localhost", "127.0.0.1", "0.0.0.0")]"""

        assertEquals("reached\n".repeat(3), run("node -e '$node'", runtime = NODE))
        assertEquals("200\n".repeat(3), run("python -m http.server 8099 --bind 0.0.0.0 >/dev/null 2>&1 & sleep 2; python -c '$python'", runtime = PYTHON))
    }

    @Test
    @DisplayName("쓰는 실행 환경만 준비되어 있으면 된다")
    fun verifiesUsedRuntimes() {
        fun containers(runtime: AgentRuntime) = DockerAgentContainers(
            testContainerSettings(volumes, proxy = "ade-no-such-proxy"),
            TargetRepositories(listOf(TargetRepository("octo/sample", "main", runtime, checks = emptyList()))), WorkspaceRoot(temp.resolve("ade")),
        )

        assertEquals(listOf("ade-no-such-proxy-node가 network ade-agent-node에서 돌고 있지 않다"), containers(NODE).environmentProblems())
        assertEquals(listOf("ade-no-such-proxy가 network ade-agent에서 돌고 있지 않다"), containers(javaRuntime()).environmentProblems())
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
        fun check(command: String): String = checks.run(attempt("att_2"), workspace, javaRuntime(), CheckRun(".", command, Duration.ofMinutes(1)), CancelSignal())!!.output

        run("echo changed > ~/.gradle/wrapper/gradle; echo changed > ~/.gradle/caches/a.jar")

        assertEquals("", check("ls -A ~/.gradle/wrapper ~/.gradle/caches | grep -v ':$' | grep . || true"))
        check("echo downloaded > ~/.gradle/wrapper/gradle")
        assertEquals("downloaded", check("cat ~/.gradle/wrapper/gradle"))
        assertEquals("changed\n", run("cat ~/.gradle/wrapper/gradle"))
    }

    @Test
    @DisplayName("인증 정보는 그 container의 환경 변수로만 넘어간다. docker 명령의 인자에는 없다")
    fun passesCredential() {
        containers.start(attempt("att_1"), workspace, javaRuntime(), listOf("bash", "-c", "echo \"\$SECRET\""), mapOf("SECRET" to "s3cret")).use { container ->
            assertFalse(container.process.info().commandLine().orElse("").contains("s3cret"))
            assertEquals("s3cret\n", container.process.inputStream.bufferedReader().readText())
        }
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
                .run(attempt("att_1"), workspace, javaRuntime(), CheckRun(".", "sleep 600", Duration.ofMinutes(1)), cancel)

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

    private fun run(script: String, owner: DockerAgentContainers = containers, attempt: String = "att_1", runtime: AgentRuntime = javaRuntime()): String = start("exec 2>&1; $script", owner, attempt, runtime).use { container ->
        container.process.outputStream.close()
        val output: String = container.process.inputStream.bufferedReader().readText()
        container.process.waitFor()
        output + container.process.errorStream.bufferedReader().readText()
    }

    private fun start(script: String, owner: DockerAgentContainers = containers, attempt: String = "att_1", runtime: AgentRuntime = javaRuntime()): AgentContainer =
        owner.start(attempt(attempt), workspace, runtime, listOf("bash", "-c", script))

    private fun running(attempt: String): String = docker.run(temp, "ps", "--all", "--quiet", "--filter", "name=ade-$attempt")

    private fun containers(root: String, image: String = "ade-agent", network: String = "ade-agent", proxy: String = "ade-proxy") = DockerAgentContainers(
        testContainerSettings(volumes, network, proxy, concurrency = 3),
        // image는 저장소마다 다를 수 있다. 하나라도 없으면 worker를 켜지 못한다.
        TargetRepositories(listOf("ade-agent", image).mapIndexed { index, it -> TargetRepository("octo/sample$index", "main", javaRuntime(it), checks = emptyList()) }),
        WorkspaceRoot(temp.resolve(root)),
    )

    private fun attempt(id: String) = testAttempt(id, "tsk_$id")

    companion object {
        private val NODE = AgentRuntime(RuntimeType.NODE, "ade-agent-node")
        private val PYTHON = AgentRuntime(RuntimeType.PYTHON, "ade-agent-python")
    }
}
